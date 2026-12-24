package com.livetranslate.pro.core.mt

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.QualityMode
import com.livetranslate.pro.core.common.model.SupportedLanguages
import com.livetranslate.pro.core.glossary.GlossaryRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production Offline Hybrid Translator behind the clean `Translator` interface:
 * 1. Primary: OPUS-MT Marian int8 via ONNX Runtime (`MarianOnnxTranslator`), with automatic English pivot bridge
 *    (e.g. `tr -> en -> ru`) when a direct pair pack isn't installed.
 * 2. On-device Fallback: ML Kit Offline Neural Translate (`RU <-> EN <-> TR`) so offline translation works reliably
 *    out of the box after a one-time Wi-Fi download.
 * 3. Mandatory Technical Glossary layer (`GlossaryRepository` + Aho-Corasick `<T1>` masking/restoration).
 * 4. Designed behind `Translator` so an NLLB or Local LLM "Quality" backend can be plugged in without touching the pipeline.
 */
@Singleton
class HybridOfflineTranslator @Inject constructor(
    private val marianOnnx: MarianOnnxTranslator,
    private val glossaryRepository: GlossaryRepository,
    private val logger: AppLogger
) : Translator {

    private val mlKitTranslators = ConcurrentHashMap<String, com.google.mlkit.nl.translate.Translator>()
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }

    @Volatile
    private var lastBackendLabel: String = "OPUS-MT Marian int8 / ML Kit Offline"

    override val activeEngineName: String get() = lastBackendLabel

    override suspend fun warmUp(numThreads: Int, useNnapi: Boolean): Long = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        marianOnnx.configure(numThreads, useNnapi)
        glossaryRepository.ensureSeeded()
        // Lightweight warm-up of en->ru translator if already downloaded
        runCatching {
            if (marianOnnx.isPairInstalled("en", "ru")) {
                marianOnnx.translateDirect("ok", "en", "ru")
                lastBackendLabel = "OPUS-MT Marian int8 (ONNX mmap)"
            }
        }
        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        logger.i("HybridMT", "MT warm-up completed in ${elapsed}ms ($lastBackendLabel)")
        elapsed
    }

    override suspend fun ensureOnDevicePairReady(sourceLang: String, targetLang: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val src = mapMlKitLang(sourceLang) ?: return@runCatching
                val tgt = mapMlKitLang(targetLang) ?: return@runCatching
                if (src == tgt) return@runCatching
                val client = getOrCreateMlKitClient(src, tgt)
                client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                Unit
            }
        }

    override suspend fun translate(
        text: String,
        sourceLang: String,
        targetLang: String,
        enabledGlossaryDomains: Set<String>,
        qualityMode: QualityMode
    ): TranslationResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            return@withContext TranslationResult(
                sourceText = "",
                translatedText = "",
                resolvedSourceLang = sourceLang,
                targetLang = targetLang,
                latencyMs = 0L,
                engineName = lastBackendLabel
            )
        }

        val resolvedTarget = targetLang.lowercase()

        // Fast exact spoken-word conversion for standalone digits (e.g. "20", "30", "10, 20, 30")
        val numberSpoken = SpokenNumberConverter.translateStandaloneNumbers(cleaned, resolvedTarget)
        if (numberSpoken != null) {
            lastBackendLabel = "SpokenNumberConverter (→$resolvedTarget)"
            return@withContext TranslationResult(
                sourceText = cleaned,
                translatedText = numberSpoken,
                resolvedSourceLang = if (sourceLang.equals(SupportedLanguages.AUTO, ignoreCase = true)) "num" else sourceLang.lowercase(),
                targetLang = resolvedTarget,
                latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                engineName = lastBackendLabel
            )
        }

        val resolvedSource = if (sourceLang.equals(SupportedLanguages.AUTO, ignoreCase = true)) {
            detectLanguageOffline(cleaned)
        } else {
            sourceLang.lowercase()
        }

        if (resolvedSource == resolvedTarget) {
            return@withContext TranslationResult(
                sourceText = cleaned,
                translatedText = cleaned,
                resolvedSourceLang = resolvedSource,
                targetLang = resolvedTarget,
                latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                engineName = "identity ($resolvedSource)"
            )
        }

        // Split multi-sentence utterances by [.!?] so Marian OPUS-MT never drops the first sentence of a 2-sentence block!
        val sentences = cleaned.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.size > 1) {
            val outParts = ArrayList<String>(sentences.size)
            val allTerms = ArrayList<String>()
            var anyPivot = false
            for (sent in sentences) {
                val sub = translate(sent, resolvedSource, resolvedTarget, enabledGlossaryDomains, qualityMode)
                if (sub.errorMessage != null && sub.translatedText.isBlank()) return@withContext sub
                if (sub.translatedText.isNotBlank()) outParts.add(sub.translatedText)
                allTerms.addAll(sub.appliedGlossaryTerms)
                anyPivot = anyPivot || sub.usedPivot
            }
            return@withContext TranslationResult(
                sourceText = cleaned,
                translatedText = outParts.joinToString(" "),
                resolvedSourceLang = resolvedSource,
                targetLang = resolvedTarget,
                latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                engineName = lastBackendLabel,
                usedPivot = anyPivot,
                appliedGlossaryTerms = allTerms.distinct()
            )
        }

        // Apply technical glossary (<T1> placeholders before MT)
        val activeTerms = glossaryRepository.getActiveTerms(enabledGlossaryDomains, resolvedSource, resolvedTarget)
        val masked = glossaryRepository.processor.maskForTranslation(cleaned, activeTerms)

        // 1. Direct OPUS-MT Marian ONNX int8
        if (marianOnnx.isPairInstalled(resolvedSource, resolvedTarget)) {
            val out = marianOnnx.translateDirect(masked.maskedText, resolvedSource, resolvedTarget)
            if (!out.isNullOrBlank()) {
                val restored = glossaryRepository.processor.restoreAfterTranslation(out, masked)
                lastBackendLabel = "OPUS-MT Marian int8 ($resolvedSource→$resolvedTarget)"
                return@withContext TranslationResult(
                    sourceText = cleaned,
                    translatedText = restored,
                    resolvedSourceLang = resolvedSource,
                    targetLang = resolvedTarget,
                    latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = lastBackendLabel,
                    usedPivot = false,
                    appliedGlossaryTerms = masked.appliedPairs
                )
            }
        }

        // 2. Pivot OPUS-MT Marian ONNX via English bridge (e.g., tr -> en -> ru)
        if (resolvedSource != "en" && resolvedTarget != "en" &&
            marianOnnx.isPairInstalled(resolvedSource, "en") &&
            marianOnnx.isPairInstalled("en", resolvedTarget)
        ) {
            val enIntermediate = marianOnnx.translateDirect(masked.maskedText, resolvedSource, "en")
            val finalOut = enIntermediate?.let { marianOnnx.translateDirect(it, "en", resolvedTarget) }
            if (!finalOut.isNullOrBlank()) {
                val restored = glossaryRepository.processor.restoreAfterTranslation(finalOut, masked)
                lastBackendLabel = "OPUS-MT Marian int8 Pivot ($resolvedSource→en→$resolvedTarget)"
                return@withContext TranslationResult(
                    sourceText = cleaned,
                    translatedText = restored,
                    resolvedSourceLang = resolvedSource,
                    targetLang = resolvedTarget,
                    latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = lastBackendLabel,
                    usedPivot = true,
                    appliedGlossaryTerms = masked.appliedPairs
                )
            }
        }

        // 3. On-device ML Kit Offline Translate fallback (100% offline once downloaded)
        val mlSrc = mapMlKitLang(resolvedSource)
        val mlTgt = mapMlKitLang(resolvedTarget)
        if (mlSrc != null && mlTgt != null) {
            val mlResult = runCatching {
                val client = getOrCreateMlKitClient(mlSrc, mlTgt)
                client.translate(masked.maskedText).await()
            }
            if (mlResult.isSuccess) {
                val rawTranslated = mlResult.getOrThrow()
                val restored = glossaryRepository.processor.restoreAfterTranslation(rawTranslated, masked)
                lastBackendLabel = "ML Kit Offline NMT ($resolvedSource→$resolvedTarget)"
                return@withContext TranslationResult(
                    sourceText = cleaned,
                    translatedText = restored,
                    resolvedSourceLang = resolvedSource,
                    targetLang = resolvedTarget,
                    latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = lastBackendLabel,
                    usedPivot = resolvedSource != "en" && resolvedTarget != "en",
                    appliedGlossaryTerms = masked.appliedPairs
                )
            } else {
                val errMsg = mlResult.exceptionOrNull()?.message ?: "Офлайн-модель перевода не установлена"
                logger.w("HybridMT", "Offline MT unavailable for $resolvedSource->$resolvedTarget: $errMsg")
                return@withContext TranslationResult(
                    sourceText = cleaned,
                    translatedText = "",
                    resolvedSourceLang = resolvedSource,
                    targetLang = resolvedTarget,
                    latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                    engineName = lastBackendLabel,
                    errorMessage = "Не установлена офлайн-модель перевода $resolvedSource→$resolvedTarget. Откройте «Языковые пакеты»."
                )
            }
        }

        TranslationResult(
            sourceText = cleaned,
            translatedText = "",
            resolvedSourceLang = resolvedSource,
            targetLang = resolvedTarget,
            latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
            engineName = lastBackendLabel,
            errorMessage = "Языковая пара $resolvedSource→$resolvedTarget требует установки пакета OPUS-MT."
        )
    }

    override fun release() {
        marianOnnx.releaseAll()
        for ((_, client) in mlKitTranslators) {
            runCatching { client.close() }
        }
        mlKitTranslators.clear()
    }

    private suspend fun detectLanguageOffline(text: String): String {
        val cyrillicCount = text.count { it in '\u0400'..'\u04FF' }
        if (cyrillicCount >= 2) return "ru"
        val turkishSpecific = text.count { it in "çğışöüÇĞİŞÖÜ" }
        if (turkishSpecific >= 1) return "tr"

        return runCatching {
            val tag = languageIdentifier.identifyLanguage(text).await()
            if (tag == "und" || tag.isBlank()) "en" else tag.take(2).lowercase()
        }.getOrDefault("en")
    }

    private fun getOrCreateMlKitClient(src: String, tgt: String): com.google.mlkit.nl.translate.Translator {
        val key = "${src}_$tgt"
        return mlKitTranslators.getOrPut(key) {
            val opts = TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(tgt)
                .build()
            Translation.getClient(opts)
        }
    }

    private fun mapMlKitLang(code: String): String? = when (code.lowercase()) {
        "ru" -> TranslateLanguage.RUSSIAN
        "en" -> TranslateLanguage.ENGLISH
        "tr" -> TranslateLanguage.TURKISH
        "de" -> TranslateLanguage.GERMAN
        "fr" -> TranslateLanguage.FRENCH
        "es" -> TranslateLanguage.SPANISH
        "zh" -> TranslateLanguage.CHINESE
        else -> null
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class MtModule {
    @Binds
    @Singleton
    abstract fun bindTranslator(impl: HybridOfflineTranslator): Translator
}
