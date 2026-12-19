package com.livetranslate.pro.core.mt

import com.livetranslate.pro.core.common.model.QualityMode

data class TranslationResult(
    val sourceText: String,
    val translatedText: String,
    val resolvedSourceLang: String,
    val targetLang: String,
    val latencyMs: Long,
    val engineName: String,
    val usedPivot: Boolean = false,
    val appliedGlossaryTerms: List<String> = emptyList(),
    val errorMessage: String? = null
)

/**
 * Pluggable offline machine translation interface.
 * Default implementation uses OPUS-MT Marian int8 (ONNX Runtime mmap) + English pivot bridge
 * with ML Kit on-device offline fallback, and cleanly supports future NLLB / Local LLM "Quality" backends.
 */
interface Translator {
    val activeEngineName: String
    suspend fun warmUp(numThreads: Int, useNnapi: Boolean): Long
    suspend fun ensureOnDevicePairReady(sourceLang: String, targetLang: String): Result<Unit>
    suspend fun translate(
        text: String,
        sourceLang: String,
        targetLang: String,
        enabledGlossaryDomains: Set<String>,
        qualityMode: QualityMode
    ): TranslationResult
    fun release()
}
