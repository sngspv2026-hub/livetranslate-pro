package com.livetranslate.pro.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class VoiceOption(
    val id: String,
    val displayName: String,
    val packIdHint: String,
    val speakerId: Int = 0,
    val language: String = "ru"
)

data class TtsSynthesisResult(
    val synthesisMs: Long,
    val engineName: String,
    val generatedSamplesCount: Int = 0,
    val errorMessage: String? = null
)

interface Synthesizer {
    val availableVoices: List<VoiceOption>
    val activeEngineName: String
    suspend fun warmUp(numThreads: Int): Long
    suspend fun synthesizeDryRun(text: String, voiceId: String, speed: Float = 1.0f): TtsSynthesisResult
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
 * Production Offline TTS Synthesizer using **sherpa-onnx v1.12.40 Piper/VITS** with full `espeak-ng-data`
 * Russian phonemization (2 embedded voices: Irina & Dmitri) + System Offline TTS fallback with timeout protection!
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
        VoiceOption("ru_irina", "Ирина (Piper VITS int8)", packIdHint = "irina", speakerId = 0),
        VoiceOption("ru_dmitri", "Дмитрий (Piper VITS int8)", packIdHint = "dmitri", speakerId = 0)
    )

    private var piperTts: OfflineTts? = null
    private var loadedPackDir: String? = null
    private var systemTts: TextToSpeech? = null

    @Volatile
    private var systemTtsReady: Boolean = false
    private var activeThreads: Int = 2

    override val activeEngineName: String
        get() = if (piperTts != null) "sherpa-onnx Piper/VITS int8" else "Android System Offline TTS"

    override suspend fun warmUp(numThreads: Int): Long = withContext(Dispatchers.IO) {
        activeThreads = numThreads.coerceIn(1, 4)
        val t0 = System.nanoTime()
        ensurePiperLoaded("ru", "irina")
        ensureSystemTtsInitialized("ru")
        runCatching {
            piperTts?.generate(text = "ок", sid = 0, speed = 1.0f)
        }
        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        logger.i("SherpaTTS", "TTS warm-up completed in ${elapsed}ms ($activeEngineName)")
        elapsed
    }

    override suspend fun synthesizeDryRun(text: String, voiceId: String, speed: Float): TtsSynthesisResult =
        withContext(Dispatchers.IO) {
            val t0 = System.nanoTime()
            val voice = availableVoices.firstOrNull { it.id == voiceId } ?: availableVoices.first()
            val piper = ensurePiperLoaded("ru", voice.packIdHint)
                ?: return@withContext TtsSynthesisResult(
                    synthesisMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = activeEngineName,
                    errorMessage = "Модель Piper VITS (${voice.displayName}) не загружена."
                )
            return@withContext runCatching {
                val audio = piper.generate(text = text, sid = voice.speakerId, speed = speed.coerceIn(0.6f, 1.8f))
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                TtsSynthesisResult(
                    synthesisMs = ms,
                    engineName = "sherpa-onnx Piper/VITS (${voice.packIdHint})",
                    generatedSamplesCount = audio.samples.size,
                    errorMessage = if (audio.samples.isEmpty()) "Piper VITS вернул пустой PCM-буфер" else null
                )
            }.getOrElse { err ->
                TtsSynthesisResult(
                    synthesisMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = activeEngineName,
                    errorMessage = "Ошибка синтеза Piper VITS: ${err.message}"
                )
            }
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

        val piper = ensurePiperLoaded(language, voice.packIdHint)
        if (piper != null) {
            val generated = runCatching {
                val sid = voice.speakerId.coerceIn(0, (piper.numSpeakers() - 1).coerceAtLeast(0))
                piper.generate(text = cleaned, sid = sid, speed = clampedSpeed)
            }.onFailure { err ->
                logger.e("SherpaTTS", "Piper generate failed, falling back to system TTS", err)
            }.getOrNull()

            if (generated != null && generated.samples.isNotEmpty()) {
                val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val pitchedSr = (generated.sampleRate * clampedPitch).toInt().coerceIn(8000, 48000)
                audioOutput.playPcm(
                    samples = generated.samples,
                    sampleRate = pitchedSr,
                    volumeGain = volumeGain,
                    outputMode = outputMode
                )
                return@withContext TtsSynthesisResult(synthMs, "sherpa-onnx Piper/VITS (${voice.packIdHint})", generated.samples.size)
            }
        }

        // Fallback: Android System Offline TTS with hard 9-second timeout so EchoGuard never sticks!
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

    private fun ensurePiperLoaded(language: String, packIdHint: String): OfflineTts? {
        val dir = packManager.findInstalledPackDir(language, PackComponentType.TTS, packIdHint = packIdHint) ?: return null
        if (loadedPackDir == dir.absolutePath && piperTts != null) return piperTts
        val onnx = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return null
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() } ?: return null
        val lexicon = File(dir, "lexicon.txt").takeIf { it.exists() }?.absolutePath.orEmpty()
        val espeakDir = File(dir, "espeak-ng-data").takeIf { it.exists() && it.isDirectory }?.absolutePath.orEmpty()

        return runCatching {
            piperTts?.release()
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = onnx.absolutePath,
                        lexicon = lexicon,
                        tokens = tokens.absolutePath,
                        dataDir = espeakDir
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
            logger.i("SherpaTTS", "Loaded Piper VITS (${dir.name}, espeak=${espeakDir.isNotBlank()}, sr=${created.sampleRate()})")
            created
        }.onFailure { err ->
            logger.e("SherpaTTS", "Failed to initialize Piper VITS (${dir.name})", err)
        }.getOrNull()
    }

    private suspend fun ensureSystemTtsInitialized(language: String) {
        if (systemTts != null && systemTtsReady) return
        withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                var resumed = false
                val engine = TextToSpeech(context) { status ->
                    systemTtsReady = (status == TextToSpeech.SUCCESS)
                    if (systemTtsReady) configureSystemVoice(language)
                    if (!resumed && cont.isActive) {
                        resumed = true
                        cont.resume(Unit)
                    }
                }
                systemTts = engine
            }
        }
    }

    private fun configureSystemVoice(language: String) {
        val tts = systemTts ?: return
        val locale = Locale.forLanguageTag(language)
        tts.language = locale
        val offlineVoice = tts.voices?.firstOrNull { v ->
            v.locale.language.equals(locale.language, ignoreCase = true) && !v.isNetworkConnectionRequired
        }
        if (offlineVoice != null) tts.voice = offlineVoice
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
                if (outputMode == AudioOutputMode.SPEAKER_ONLY && audioRouter.deviceSnapshot.value.headsetConnected) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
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

        try {
            // Hard 9-second timeout guarantees EchoGuard is ALWAYS released even if OEM TTS drops callback
            withTimeoutOrNull(9000L) {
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
                    echoGuard.onTtsPlaybackStateChanged(true)
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
                }
            }
        } finally {
            echoGuard.onTtsPlaybackStateChanged(false)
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
