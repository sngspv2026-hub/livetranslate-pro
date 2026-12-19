package com.livetranslate.pro.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.livetranslate.pro.core.audio.AudioOutput
import com.livetranslate.pro.core.audio.AudioRouter
import com.livetranslate.pro.core.audio.EchoGuardController
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackComponentType
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class VoiceOption(
    val id: String,
    val displayName: String,
    val speakerId: Int,
    val language: String = "ru"
)

data class TtsSynthesisResult(
    val synthesisMs: Long,
    val engineName: String
)

interface Synthesizer {
    val availableVoices: List<VoiceOption>
    val activeEngineName: String
    suspend fun warmUp(numThreads: Int): Long
    suspend fun speak(
        text: String,
        language: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        volumeGain: Float,
        outputMode: AudioOutputMode
    ): TtsSynthesisResult
    fun stop()
    fun release()
}

/**
 * Production Offline TTS Synthesizer:
 * 1. Primary: **sherpa-onnx Piper/VITS** Russian voices (`OfflineTts`) generating raw PCM directly into
 *    `LowLatencyAudioTrackOutput` with independent translation volume gain and pitch/timbre control.
 * 2. Fallback: Android System Offline `TextToSpeech` (`KEY_FEATURE_NETWORK_SYNTHESIS = "false"`) with
 *    automatic `AudioRouter` and `EchoGuardController` synchronization.
 */
@Singleton
class SherpaPiperVitsSynthesizer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val packManager: LanguagePackManager,
    private val audioOutput: AudioOutput,
    private val audioRouter: AudioRouter,
    private val echoGuard: EchoGuardController,
    private val logger: AppLogger
) : Synthesizer {

    override val availableVoices: List<VoiceOption> = listOf(
        VoiceOption("ru_irina", "Ирина (Piper VITS — чёткий женский)", speakerId = 0),
        VoiceOption("ru_dmitri", "Дмитрий (Piper VITS — диктор мужской)", speakerId = 1),
        VoiceOption("ru_ruslan", "Руслан (Piper VITS — низкий техн.)", speakerId = 2)
    )

    private var piperTts: OfflineTts? = null
    private var loadedPackDir: String? = null
    private var systemTts: TextToSpeech? = null
    @Volatile
    private var systemTtsReady: Boolean = false
    private var activeThreads: Int = 2

    override val activeEngineName: String
        get() = if (piperTts != null) "sherpa-onnx Piper/VITS" else "Android System Offline TTS"

    override suspend fun warmUp(numThreads: Int): Long = withContext(Dispatchers.IO) {
        activeThreads = numThreads.coerceIn(1, 4)
        val t0 = System.nanoTime()
        ensurePiperLoaded("ru")
        ensureSystemTtsInitialized("ru")
        // One short silent-discard warm-up synthesis if Piper is loaded
        runCatching {
            piperTts?.generateWithConfig(
                text = "ок",
                config = GenerationConfig(speed = 1.0f, sid = 0)
            )
        }
        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        logger.i("SherpaTTS", "TTS warm-up completed in ${elapsed}ms ($activeEngineName)")
        elapsed
    }

    override suspend fun speak(
        text: String,
        language: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        volumeGain: Float,
        outputMode: AudioOutputMode
    ): TtsSynthesisResult = withContext(Dispatchers.IO) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return@withContext TtsSynthesisResult(0L, activeEngineName)

        val t0 = System.nanoTime()
        val voice = availableVoices.firstOrNull { it.id == voiceId } ?: availableVoices.first()
        val clampedSpeed = speed.coerceIn(0.6f, 1.8f)
        val clampedPitch = pitch.coerceIn(0.75f, 1.35f)

        val piper = ensurePiperLoaded(language)
        if (piper != null) {
            val generated = runCatching {
                val sid = voice.speakerId.coerceIn(0, (piper.numSpeakers() - 1).coerceAtLeast(0))
                piper.generateWithConfig(
                    text = cleaned,
                    config = GenerationConfig(speed = clampedSpeed, sid = sid)
                )
            }.getOrNull()

            if (generated != null && generated.samples.isNotEmpty()) {
                val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                // Lightweight timbre/pitch adjustment by shifting playback sample rate cleanly
                val pitchedSampleRate = (generated.sampleRate * clampedPitch).toInt().coerceIn(8000, 48000)
                audioOutput.playPcm(
                    samples = generated.samples,
                    sampleRate = pitchedSampleRate,
                    volumeGain = volumeGain,
                    outputMode = outputMode
                )
                return@withContext TtsSynthesisResult(synthMs, "sherpa-onnx Piper/VITS")
            }
        }

        // Fallback: Android System Offline TTS (enforcing offline-only synthesis + AudioRouter + EchoGuard)
        ensureSystemTtsInitialized(language)
        val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        speakViaSystemTts(cleaned, language, clampedSpeed, clampedPitch, volumeGain, outputMode)
        TtsSynthesisResult(synthMs, "Android System Offline TTS")
    }

    override fun stop() {
        audioOutput.stopPlayback()
        runCatching { systemTts?.stop() }
        echoGuard.onTtsPlaybackStateChanged(false)
    }

    override fun release() {
        stop()
        runCatching { piperTts?.release() }
        piperTts = null
        loadedPackDir = null
        runCatching { systemTts?.shutdown() }
        systemTts = null
        systemTtsReady = false
    }

    private fun ensurePiperLoaded(language: String): OfflineTts? {
        val dir = packManager.findInstalledPackDir(language, PackComponentType.TTS) ?: return null
        if (loadedPackDir == dir.absolutePath && piperTts != null) return piperTts
        val onnx = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return null
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() } ?: return null
        val lexicon = File(dir, "lexicon.txt").takeIf { it.exists() }?.absolutePath.orEmpty()

        return runCatching {
            piperTts?.release()
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = onnx.absolutePath,
                        lexicon = lexicon,
                        tokens = tokens.absolutePath
                    ),
                    numThreads = activeThreads,
                    debug = false,
                    provider = "cpu"
                ),
                maxNumSentences = 2
            )
            val created = OfflineTts(assetManager = null, config = cfg)
            piperTts = created
            loadedPackDir = dir.absolutePath
            logger.i("SherpaTTS", "Loaded Piper/VITS offline voice from ${dir.name} (sr=${created.sampleRate()}, speakers=${created.numSpeakers()})")
            created
        }.onFailure { err ->
            logger.e("SherpaTTS", "Failed to initialize Piper VITS", err)
        }.getOrNull()
    }

    private suspend fun ensureSystemTtsInitialized(language: String) {
        if (systemTts != null && systemTtsReady) return
        suspendCancellableCoroutine<Unit> { cont ->
            var resumed = false
            val engine = TextToSpeech(context) { status ->
                systemTtsReady = (status == TextToSpeech.SUCCESS)
                if (systemTtsReady) {
                    configureSystemVoice(language)
                }
                if (!resumed && cont.isActive) {
                    resumed = true
                    cont.resume(Unit)
                }
            }
            systemTts = engine
        }
    }

    private fun configureSystemVoice(language: String) {
        val tts = systemTts ?: return
        val locale = Locale.forLanguageTag(language)
        tts.language = locale
        val offlineVoice = tts.voices?.firstOrNull { v ->
            v.locale.language.equals(locale.language, ignoreCase = true) && !v.isNetworkConnectionRequired
        }
        if (offlineVoice != null) {
            tts.voice = offlineVoice
        }
    }

    private suspend fun speakViaSystemTts(
        text: String,
        language: String,
        speed: Float,
        pitch: Float,
        volumeGain: Float,
        outputMode: AudioOutputMode
    ) {
        val tts = systemTts ?: return
        if (!systemTtsReady) return
        audioRouter.applyOutputMode(outputMode)
        configureSystemVoice(language)

        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (outputMode == AudioOutputMode.HEADSET_ONLY && audioRouter.deviceSnapshot.value.headsetConnected) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                }
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        tts.setAudioAttributes(attrs)
        tts.setSpeechRate(speed)
        tts.setPitch(pitch)

        val uttId = UUID.randomUUID().toString()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volumeGain.coerceIn(0f, 1f))
        }

        suspendCancellableCoroutine<Unit> { cont ->
            var finished = false
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    echoGuard.onTtsPlaybackStateChanged(true)
                }

                override fun onDone(utteranceId: String?) {
                    echoGuard.onTtsPlaybackStateChanged(false)
                    if (!finished && cont.isActive) {
                        finished = true
                        cont.resume(Unit)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    echoGuard.onTtsPlaybackStateChanged(false)
                    if (!finished && cont.isActive) {
                        finished = true
                        cont.resume(Unit)
                    }
                }
            })
            cont.invokeOnCancellation {
                echoGuard.onTtsPlaybackStateChanged(false)
                runCatching { tts.stop() }
            }
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class TtsModule {
    @Binds
    @Singleton
    abstract fun bindSynthesizer(impl: SherpaPiperVitsSynthesizer): Synthesizer
}
