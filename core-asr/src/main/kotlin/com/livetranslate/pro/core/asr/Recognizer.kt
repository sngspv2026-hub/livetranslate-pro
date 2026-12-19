package com.livetranslate.pro.core.asr

import com.livetranslate.pro.core.common.model.QualityMode

data class AsrPartial(
    val text: String,
    val detectedLanguage: String,
    val confidence: Float
)

data class AsrResult(
    val text: String,
    val detectedLanguage: String,
    val confidence: Float,
    val asrLatencyMs: Long,
    val lidLatencyMs: Long = 0L,
    val engineName: String,
    val errorMessage: String? = null
)

/**
 * Clean abstraction for on-device speech recognition & language identification.
 */
interface Recognizer {
    val activeEngineName: String
    suspend fun warmUp(numThreads: Int, useNnapi: Boolean): Long
    fun feedStreamingFrame(samples: FloatArray, languageHint: String): AsrPartial?
    suspend fun recognizeSegment(
        samples: FloatArray,
        sampleRate: Int,
        languageHint: String,
        qualityMode: QualityMode
    ): AsrResult
    fun resetStream()
    fun release()
}
