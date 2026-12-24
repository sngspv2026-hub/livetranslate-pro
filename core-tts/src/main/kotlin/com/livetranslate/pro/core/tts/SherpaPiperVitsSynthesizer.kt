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
import java.util.concurrent.ConcurrentHashMap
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
    suspend fun synthesizeDryRun(text: String, voiceId: String, speed: Float = 1.0f, language: String = "ru"): TtsSynthesisResult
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
 * Multi-Language Offline TTS Synthesizer using **sherpa-onnx v1.12.40 Piper/VITS** with shared `espeak-ng-data`:
 * - Built-in offline neural voices for ALL 3 languages:
 *   - RU: Ирина (`ru_irina`) & Дмитрий (`ru_dmitri`)
 *   - TR: DFKI (`tr_dfki`)
 *   - EN: Lessac (`en_lessac`)
 * - Caches loaded `OfflineTts` engines per pack directory so switching RU <-> TR <-> EN in Dialog mode is instant.
 * - Falls back cleanly to Android System Offline TTS with a 9 s timeout guard for any sideloaded extra language.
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
        VoiceOption("ru_irina", "Ирина — RU (Piper VITS int8)", packIdHint = "irina", speakerId = 0, language = "ru"),
        VoiceOption("ru_dmitri", "Дмитрий — RU (Piper VITS int8)", packIdHint = "dmitri", speakerId = 0, language = "ru"),
        VoiceOption("tr_dfki", "DFKI — TR (Piper VITS int8)", packIdHint = "dfki", speakerId = 0, language = "tr"),
        VoiceOption("en_lessac", "Lessac — EN (Piper VITS int8)", packIdHint = "lessac", speakerId = 0, language = "en")
    )

    private val piperCache = ConcurrentHashMap<String, OfflineTts>()
    private var systemTts: TextToSpeech? = null

    @Volatile
    private var systemTtsReady: Boolean = false
    private var activeThreads: Int = 2

    override val activeEngineName: String
        get() = if (piperCache.isNotEmpty()) "sherpa-onnx Piper/VITS int8 (RU/EN/TR)" else "Android System Offline TTS"

    override suspend fun warmUp(numThreads: Int): Long = withContext(Dispatchers.IO) {
        activeThreads = numThreads.coerceIn(1, 4)
        val t0 = System.nanoTime()
        val ru = ensurePiperLoaded("ru", "irina")
        ensureSystemTtsInitialized("ru")
        runCatching {
            ru?.generate(text = "ок", sid = 0, speed = 1.0f)
        }
        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        logger.i("SherpaTTS", "TTS warm-up completed in ${elapsed}ms ($activeEngineName)")
        elapsed
    }

    override suspend fun synthesizeDryRun(
        text: String,
        voiceId: String,
        speed: Float,
        language: String
    ): TtsSynthesisResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val voice = resolveVoiceForLanguage(language, voiceId)
        val piper = ensurePiperLoaded(voice.language, voice.packIdHint)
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
                engineName = "sherpa-onnx Piper/VITS (${voice.language}:${voice.packIdHint})",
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
        val lang = language.lowercase()
        val voice = resolveVoiceForLanguage(lang, voiceId)
        val clampedSpeed = speed.coerceIn(0.6f, 1.8f)
        val clampedPitch = pitch.coerceIn(0.75f, 1.35f)

        val piper = ensurePiperLoaded(lang, voice.packIdHint)
        if (piper != null) {
            val generated = runCatching {
                val sid = voice.speakerId.coerceIn(0, (piper.numSpeakers() - 1).coerceAtLeast(0))
                piper.generate(text = cleaned, sid = sid, speed = clampedSpeed)
            }.onFailure { err ->
                logger.e("SherpaTTS", "Piper generate failed ($lang), falling back to system TTS", err)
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
                return@withContext TtsSynthesisResult(
                    synthMs,
                    "sherpa-onnx Piper/VITS ($lang:${voice.packIdHint})",
                    generated.samples.size
                )
            }
        }

        // Fallback: Android System Offline TTS with hard 9-second timeout so EchoGuard never sticks!
        ensureSystemTtsInitialized(lang)
        val synthMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        speakViaSystemTts(cleaned, lang, clampedSpeed, clampedPitch, volumeGain, outputMode)
        TtsSynthesisResult(synthMs, "Android System Offline TTS ($lang)")
    }

    override fun stop() {
        audioOutput.stopPlayback()
        runCatching { systemTts?.stop() }
        echoGuard.onTtsPlaybackStateChanged(false)
    }

    override fun release() {
        stop()
        for ((_, engine) in piperCache) {
            runCatching { engine.release() }
        }
        piperCache.clear()
        runCatching { systemTts?.shutdown() }
        systemTts = null
        systemTtsReady = false
    }

    private fun resolveVoiceForLanguage(language: String, requestedVoiceId: String): VoiceOption {
        val lang = language.lowercase()
        val requested = availableVoices.firstOrNull { it.id == requestedVoiceId }
        if (requested != null && requested.language.equals(lang, ignoreCase = true)) {
            return requested
        }
        return availableVoices.firstOrNull { it.language.equals(lang, ignoreCase = true) }
            ?: VoiceOption("${lang}_auto", lang.uppercase(), packIdHint = "", speakerId = 0, language = lang)
    }

    private fun ensurePiperLoaded(language: String, packIdHint: String): OfflineTts? {
        val dir = packManager.findInstalledPackDir(language, PackComponentType.TTS, packIdHint = packIdHint) ?: return null
        val key = dir.absolutePath
        piperCache[key]?.let { return it }

        val onnx = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return null
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() } ?: return null
        val lexicon = File(dir, "lexicon.txt").takeIf { it.exists() }?.absolutePath.orEmpty()
        // Support both per-pack espeak-ng-data (legacy/sideload) and deduplicated shared espeak-ng-data (v2.2.0+)
        val espeakDir = File(dir, "espeak-ng-data").takeIf { it.exists() && it.isDirectory }?.absolutePath
            ?: packManager.findSharedEspeakDataDir()?.absolutePath.orEmpty()

        return runCatching {
            // Keep at most 3 Piper engines resident in RAM (~60 MB total) to stay well within 6 GB RAM budget
            if (piperCache.size >= 3) {
                val oldestKey = piperCache.keys.firstOrNull()
                if (oldestKey != null) {
                    runCatching { piperCache.remove(oldestKey)?.release() }
                }
            }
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
            piperCache[key] = created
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
