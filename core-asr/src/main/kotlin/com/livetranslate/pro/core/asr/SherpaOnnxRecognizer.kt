package com.livetranslate.pro.core.asr

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.QualityMode
import com.livetranslate.pro.core.common.model.SupportedLanguages
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackComponentType
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production on-device ASR powered by **sherpa-onnx** (v1.12.40 static-link):
 * - Explicit JNI library check (`sherpa-onnx-jni`) — never swallows `UnsatisfiedLinkError`.
 * - Streaming Zipformer / Transducer (`OnlineRecognizer`) for English (`en`) and Russian (`ru`).
 * - Whisper Base int8 (`OfflineRecognizer` + `SpokenLanguageIdentification`) for Turkish (`tr`), Auto-LID, and any additional language packs.
 */
@Singleton
class SherpaOnnxRecognizer @Inject constructor(
    private val packManager: LanguagePackManager,
    private val logger: AppLogger
) : Recognizer {

    private var activeThreads: Int = 4
    private var activeProvider: String = "cpu"

    private var onlineRecognizer: OnlineRecognizer? = null
    private var onlineStream: OnlineStream? = null
    private var loadedOnlineLang: String? = null

    private var offlineWhisper: OfflineRecognizer? = null
    private var loadedWhisperDir: String? = null

    private var lidEngine: SpokenLanguageIdentification? = null

    @Volatile
    var lastLoadError: String? = null
        private set

    override val activeEngineName: String
        get() = when {
            onlineRecognizer != null && offlineWhisper != null -> "sherpa-onnx (Zipformer + Whisper Base int8)"
            onlineRecognizer != null -> "sherpa-onnx Zipformer ($loadedOnlineLang)"
            offlineWhisper != null -> "sherpa-onnx Whisper Base int8"
            else -> "sherpa-onnx (модели не загружены)"
        }

    fun checkJniLibrary(): Result<Unit> = runCatching {
        System.loadLibrary("sherpa-onnx-jni")
    }.onFailure { err ->
        val msg = "Ошибка загрузки JNI libsherpa-onnx-jni.so: ${err.message}"
        lastLoadError = msg
        logger.e("SherpaASR", msg, err)
    }

    override suspend fun warmUp(numThreads: Int, useNnapi: Boolean): Long = withContext(Dispatchers.IO) {
        activeThreads = numThreads.coerceIn(1, 6)
        activeProvider = if (useNnapi) "nnapi" else "cpu"
        lastLoadError = null
        val t0 = System.nanoTime()

        checkJniLibrary().onFailure { return@withContext 1L }

        ensureOnlineZipformer("en") ?: ensureOnlineZipformer("ru")
        ensureWhisperPack("tr")

        val silentSamples = FloatArray(4000) { 0f }
        runCatching {
            onlineRecognizer?.let { rec ->
                val s = rec.createStream()
                s.acceptWaveform(silentSamples, 16000)
                while (rec.isReady(s)) rec.decode(s)
                s.release()
            }
            offlineWhisper?.let { rec ->
                val s = rec.createStream()
                s.acceptWaveform(silentSamples, 16000)
                rec.decode(s)
                s.release()
            }
        }.onFailure {
            logger.w("SherpaASR", "Warm-up warning: ${it.message}")
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        logger.i("SherpaASR", "Warm-up completed in ${elapsedMs}ms (engine=$activeEngineName, threads=$activeThreads)")
        elapsedMs
    }

    override fun feedStreamingFrame(samples: FloatArray, languageHint: String): AsrPartial? {
        val lang = languageHint.lowercase()
        if (lang != "en" && lang != "ru") return null
        val rec = ensureOnlineZipformer(lang) ?: return null
        val stream = onlineStream ?: rec.createStream().also { onlineStream = it }

        return runCatching {
            stream.acceptWaveform(samples, 16000)
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val res = rec.getResult(stream)
            val txt = res.text.trim()
            if (txt.isEmpty()) return null
            val avgConf = if (res.ysProbs.isNotEmpty()) {
                res.ysProbs.map { it.coerceIn(0f, 1f) }.average().toFloat()
            } else 0.86f
            AsrPartial(text = txt, detectedLanguage = lang, confidence = avgConf)
        }.getOrNull()
    }

    override suspend fun recognizeSegment(
        samples: FloatArray,
        sampleRate: Int,
        languageHint: String,
        qualityMode: QualityMode
    ): AsrResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val jniCheck = checkJniLibrary()
        if (jniCheck.isFailure) {
            return@withContext AsrResult(
                text = "",
                detectedLanguage = "en",
                confidence = 0f,
                asrLatencyMs = 1L,
                engineName = activeEngineName,
                errorMessage = lastLoadError
            )
        }

        val hint = languageHint.lowercase()

        // 1. Explicit EN or RU -> fast streaming Zipformer int8
        if (hint == "en" || hint == "ru") {
            val zipRec = ensureOnlineZipformer(hint)
            if (zipRec != null) {
                return@withContext runCatching {
                    val s = zipRec.createStream()
                    s.acceptWaveform(samples, sampleRate)
                    s.inputFinished()
                    while (zipRec.isReady(s)) zipRec.decode(s)
                    val res = zipRec.getResult(s)
                    s.release()
                    val avgConf = if (res.ysProbs.isNotEmpty()) {
                        res.ysProbs.map { it.coerceIn(0f, 1f) }.average().toFloat()
                    } else 0.88f
                    AsrResult(
                        text = res.text.trim(),
                        detectedLanguage = hint,
                        confidence = avgConf,
                        asrLatencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                        engineName = "sherpa-onnx Zipformer ($hint)"
                    )
                }.getOrElse { err ->
                    logger.e("SherpaASR", "Zipformer decode error", err)
                    AsrResult("", hint, 0f, 1L, engineName = activeEngineName, errorMessage = "Ошибка Zipformer ASR: ${err.message}")
                }
            }
        }

        // 2. AUTO-LID, TR, or multilingual -> Whisper Base int8 + SpokenLanguageIdentification
        val whisperRec = ensureWhisperPack(if (hint == SupportedLanguages.AUTO) "tr" else hint)
        if (whisperRec != null) {
            return@withContext runCatching {
                var lidMs = 0L
                var detectedLang = if (hint == SupportedLanguages.AUTO) "" else hint

                if (hint == SupportedLanguages.AUTO) {
                    val lid = lidEngine
                    if (lid != null) {
                        val lidStart = System.nanoTime()
                        val lidStream = lid.createStream()
                        lidStream.acceptWaveform(samples, sampleRate)
                        val computed = lid.compute(lidStream)
                        lidStream.release()
                        lidMs = ((System.nanoTime() - lidStart) / 1_000_000L).coerceAtLeast(1L)
                        val cleanLid = normalizeWhisperLangCode(computed)
                        if (cleanLid.isNotBlank()) detectedLang = cleanLid
                    }
                }

                val s = whisperRec.createStream()
                s.acceptWaveform(samples, sampleRate)
                whisperRec.decode(s)
                val res = whisperRec.getResult(s)
                s.release()

                val rawText = res.text.trim()
                val rawLang = normalizeWhisperLangCode(res.lang).ifBlank { detectedLang }

                // Filter out Whisper background-noise hallucinations in unsupported scripts (Arabic, CJK, etc.)
                if (isUnsupportedNoiseHallucination(rawText)) {
                    logger.i("SherpaASR", "Dropped non-Latin/non-Cyrillic Whisper noise hallucination (rawLang=$rawLang)")
                    return@withContext AsrResult(
                        text = "",
                        detectedLanguage = "en",
                        confidence = 0f,
                        asrLatencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                        lidLatencyMs = lidMs,
                        engineName = "sherpa-onnx Whisper Base int8"
                    )
                }

                val allowedLangs = packManager.getInstalledLanguages().map { it.lowercase() }.toSet()
                val finalLang = resolveAllowedLanguage(rawLang, rawText, allowedLangs)

                AsrResult(
                    text = rawText,
                    detectedLanguage = finalLang,
                    confidence = if (rawText.isNotBlank()) 0.86f else 0f,
                    asrLatencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    lidLatencyMs = lidMs,
                    engineName = "sherpa-onnx Whisper Base int8"
                )
            }.getOrElse { err ->
                logger.e("SherpaASR", "Whisper decode error", err)
                AsrResult("", hint, 0f, 1L, engineName = activeEngineName, errorMessage = "Ошибка Whisper ASR: ${err.message}")
            }
        }

        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        AsrResult(
            text = "",
            detectedLanguage = if (hint == SupportedLanguages.AUTO) "en" else hint,
            confidence = 0f,
            asrLatencyMs = elapsed,
            engineName = activeEngineName,
            errorMessage = lastLoadError ?: "Не найдена встроенная модель ASR для «$languageHint». Нажмите «Восстановить из встроенных» в разделе Пакеты."
        )
    }

    override fun resetStream() {
        runCatching {
            onlineStream?.let { s -> onlineRecognizer?.reset(s) }
        }
    }

    override fun release() {
        runCatching { onlineStream?.release() }
        runCatching { onlineRecognizer?.release() }
        runCatching { offlineWhisper?.release() }
        runCatching { lidEngine?.release() }
        onlineStream = null
        onlineRecognizer = null
        loadedOnlineLang = null
        offlineWhisper = null
        loadedWhisperDir = null
        lidEngine = null
    }

    private fun normalizeWhisperLangCode(raw: String?): String =
        raw.orEmpty()
            .replace("<|", "")
            .replace("|>", "")
            .trim()
            .lowercase()

    private fun isUnsupportedNoiseHallucination(text: String): Boolean {
        if (text.isBlank()) return true
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        val supportedScriptCount = letters.count { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' ||
                ch in '\u0400'..'\u04FF' ||
                ch in "çğışöüÇĞİŞÖÜâîûÂÎÛ"
        }
        // If > 40% of letters are Arabic, CJK, Devanagari, etc., treat as Whisper background-noise hallucination
        return supportedScriptCount.toFloat() / letters.length.toFloat() < 0.6f
    }

    private fun resolveAllowedLanguage(rawLang: String, text: String, allowedLangs: Set<String>): String {
        val cyrillic = text.count { it in '\u0400'..'\u04FF' }
        val turkishDiacritics = text.count { it in "çğışöüÇĞİŞÖÜ" }

        // Script always wins over noisy Whisper LID guesses (e.g., Whisper guessing uk/be/bg/ar on Russian or Turkish)
        if (cyrillic >= 2) return "ru"
        if (turkishDiacritics >= 1) return "tr"

        if (rawLang in allowedLangs) return rawLang

        // Map closely related Whisper guesses to our installed languages
        return when (rawLang) {
            "uk", "be", "bg", "sr", "kk", "ky", "mn" -> "ru"
            "az", "uz", "tk" -> "tr"
            else -> if ("en" in allowedLangs) "en" else allowedLangs.firstOrNull() ?: "en"
        }
    }

    private fun ensureOnlineZipformer(lang: String): OnlineRecognizer? {
        if (loadedOnlineLang == lang && onlineRecognizer != null) return onlineRecognizer
        val dir = packManager.findInstalledPackDir(lang, PackComponentType.ASR) ?: return null
        val encoder = findFirstOnnx(dir, "encoder") ?: return null
        val decoder = findFirstOnnx(dir, "decoder") ?: return null
        val joiner = findFirstOnnx(dir, "joiner") ?: return null
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() } ?: return null

        return runCatching {
            onlineStream?.release()
            onlineRecognizer?.release()
            val cfg = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = activeThreads,
                    debug = false,
                    provider = activeProvider
                ),
                endpointConfig = EndpointConfig(),
                enableEndpoint = true,
                decodingMethod = "greedy_search"
            )
            val created = OnlineRecognizer(assetManager = null, config = cfg)
            onlineRecognizer = created
            onlineStream = created.createStream()
            loadedOnlineLang = lang
            logger.i("SherpaASR", "Loaded Zipformer streaming ASR ($lang) from ${dir.name}")
            created
        }.onFailure { err ->
            lastLoadError = "Ошибка загрузки Zipformer ($lang): ${err.message}"
            logger.e("SherpaASR", lastLoadError!!, err)
            activeProvider = "cpu"
        }.getOrNull()
    }

    private fun ensureWhisperPack(lang: String): OfflineRecognizer? {
        val dir = packManager.findInstalledPackDir(lang, PackComponentType.ASR)
            ?: packManager.findInstalledPackDir("tr", PackComponentType.ASR)
            ?: return null
        if (loadedWhisperDir == dir.absolutePath && offlineWhisper != null) return offlineWhisper

        val encoder = findFirstOnnx(dir, "encoder") ?: return null
        val decoder = findFirstOnnx(dir, "decoder") ?: return null
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() }
            ?: dir.listFiles()?.firstOrNull { it.name.endsWith("tokens.txt") }
            ?: return null

        return runCatching {
            offlineWhisper?.release()
            lidEngine?.release()
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        language = "", // Auto-LID across EN, TR, RU
                        task = "transcribe"
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = activeThreads,
                    debug = false,
                    provider = activeProvider
                )
            )
            val created = OfflineRecognizer(assetManager = null, config = cfg)
            offlineWhisper = created
            loadedWhisperDir = dir.absolutePath

            lidEngine = runCatching {
                SpokenLanguageIdentification(
                    assetManager = null,
                    config = SpokenLanguageIdentificationConfig(
                        whisper = SpokenLanguageIdentificationWhisperConfig(
                            encoder = encoder.absolutePath,
                            decoder = decoder.absolutePath
                        ),
                        numThreads = activeThreads.coerceAtMost(2),
                        provider = "cpu"
                    )
                )
            }.getOrNull()

            logger.i("SherpaASR", "Loaded Whisper Base int8 ASR+LID from ${dir.name}")
            created
        }.onFailure { err ->
            lastLoadError = "Ошибка загрузки Whisper Base int8: ${err.message}"
            logger.e("SherpaASR", lastLoadError!!, err)
            activeProvider = "cpu"
        }.getOrNull()
    }

    private fun findFirstOnnx(dir: File, keyword: String): File? {
        val all = dir.listFiles()?.filter {
            it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.name.contains(keyword, ignoreCase = true)
        }.orEmpty()
        return all.firstOrNull { it.name.contains("int8", ignoreCase = true) } ?: all.firstOrNull()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AsrModule {
    @Binds
    @Singleton
    abstract fun bindRecognizer(impl: SherpaOnnxRecognizer): Recognizer
}
