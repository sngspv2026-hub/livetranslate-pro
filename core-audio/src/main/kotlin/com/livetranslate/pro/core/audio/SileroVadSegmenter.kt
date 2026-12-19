package com.livetranslate.pro.core.audio

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.sqrt

/**
 * Phrase-level Voice Activity Detection & Segmentation:
 * - Primary: Real **Silero VAD** via `sherpa-onnx` (`Vad` with 512-sample 16 kHz frames) when `silero_vad.onnx` is installed.
 * - Fallback: Energy + Zero-Crossing-Rate streaming VAD with configurable silence pause (300–500 ms)
 *   and max utterance duration (8 s) so chunking works reliably even before the Silero model pack is downloaded.
 */
class SileroVadSegmenter(
    private val sampleRate: Int = 16000,
    var threshold: Float = 0.5f,
    var minSilenceDurationMs: Int = 400,
    var minSpeechDurationMs: Int = 250,
    var maxSpeechDurationMs: Int = 8000
) {
    private var sherpaVad: Vad? = null

    private val speechBuffer = ArrayList<Float>(sampleRate * 4)
    private var inSpeech: Boolean = false
    private var silenceFramesMs: Long = 0L
    private var speechFramesMs: Long = 0L

    val isUsingSileroOnnx: Boolean
        get() = sherpaVad != null

    fun loadSileroModel(modelFile: File, numThreads: Int = 1): Boolean {
        release()
        if (!modelFile.exists() || modelFile.length() <= 0L) return false
        return runCatching {
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = modelFile.absolutePath,
                    threshold = threshold.coerceIn(0.15f, 0.9f),
                    minSilenceDuration = (minSilenceDurationMs / 1000f).coerceIn(0.25f, 1.2f),
                    minSpeechDuration = (minSpeechDurationMs / 1000f).coerceIn(0.15f, 1.0f),
                    windowSize = 512,
                    maxSpeechDuration = (maxSpeechDurationMs / 1000f).coerceIn(3.0f, 15.0f)
                ),
                sampleRate = sampleRate,
                numThreads = numThreads.coerceIn(1, 2),
                provider = "cpu",
                debug = false
            )
            sherpaVad = Vad(assetManager = null, config = cfg)
            true
        }.getOrDefault(false)
    }

    /**
     * Feeds a 16 kHz mono float frame (typically 512 samples = 32 ms) and returns 0 or more
     * finalized speech chunks ready for ASR/MT.
     */
    fun acceptFrame(frame: FloatArray): List<VadSpeechChunk> {
        val t0 = System.nanoTime()
        val nativeVad = sherpaVad
        if (nativeVad != null) {
            nativeVad.acceptWaveform(frame)
            val chunks = mutableListOf<VadSpeechChunk>()
            while (!nativeVad.empty()) {
                val seg = nativeVad.front()
                nativeVad.pop()
                val samples = seg.samples
                val durMs = (samples.size * 1000L) / sampleRate
                if (durMs >= minSpeechDurationMs) {
                    chunks.add(
                        VadSpeechChunk(
                            samples = samples,
                            sampleRate = sampleRate,
                            durationMs = durMs,
                            vadProcessingMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                            triggerReason = "silero_vad_pause"
                        )
                    )
                }
            }
            return chunks
        }

        // Pure-Kotlin Energy + ZCR fallback VAD (used when silero_vad.onnx not yet downloaded and in JVM unit tests)
        val frameMs = (frame.size * 1000L) / sampleRate.coerceAtLeast(1)
        val isVoice = detectSpeechEnergy(frame)

        if (isVoice) {
            inSpeech = true
            silenceFramesMs = 0L
            speechFramesMs += frameMs
            for (s in frame) speechBuffer.add(s)

            if (speechFramesMs >= maxSpeechDurationMs) {
                return listOf(emitBufferedChunk("max_chunk_duration", t0))
            }
        } else if (inSpeech) {
            silenceFramesMs += frameMs
            for (s in frame) speechBuffer.add(s)

            if (silenceFramesMs >= minSilenceDurationMs) {
                return if (speechFramesMs >= minSpeechDurationMs) {
                    listOf(emitBufferedChunk("vad_silence_pause", t0))
                } else {
                    resetInternalBuffer()
                    emptyList()
                }
            }
        }
        return emptyList()
    }

    fun flush(): VadSpeechChunk? {
        val t0 = System.nanoTime()
        val nativeVad = sherpaVad
        if (nativeVad != null) {
            nativeVad.flush()
            if (!nativeVad.empty()) {
                val seg = nativeVad.front()
                nativeVad.pop()
                val durMs = (seg.samples.size * 1000L) / sampleRate
                if (durMs >= minSpeechDurationMs) {
                    return VadSpeechChunk(
                        samples = seg.samples,
                        sampleRate = sampleRate,
                        durationMs = durMs,
                        vadProcessingMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                        triggerReason = "flush"
                    )
                }
            }
            return null
        }

        return if (inSpeech && speechFramesMs >= minSpeechDurationMs) {
            emitBufferedChunk("flush", t0)
        } else {
            resetInternalBuffer()
            null
        }
    }

    fun reset() {
        runCatching { sherpaVad?.reset() }
        resetInternalBuffer()
    }

    fun release() {
        runCatching { sherpaVad?.release() }
        sherpaVad = null
        resetInternalBuffer()
    }

    private fun detectSpeechEnergy(frame: FloatArray): Boolean {
        if (frame.isEmpty()) return false
        var sumSq = 0.0
        var zeroCrossings = 0
        var prev = frame[0]
        for (i in frame.indices) {
            val v = frame[i]
            sumSq += (v * v).toDouble()
            if ((v >= 0f && prev < 0f) || (v < 0f && prev >= 0f)) {
                zeroCrossings++
            }
            prev = v
        }
        val rms = sqrt(sumSq / frame.size).toFloat()
        val zcr = zeroCrossings.toFloat() / frame.size
        // Map user threshold (0.2..0.85) to RMS energy threshold (0.008..0.055)
        val rmsThresh = 0.008f + (threshold.coerceIn(0.1f, 0.9f) * 0.05f)
        return rms >= rmsThresh && zcr < 0.45f
    }

    private fun emitBufferedChunk(reason: String, startNanos: Long): VadSpeechChunk {
        val out = FloatArray(speechBuffer.size) { speechBuffer[it] }
        val durMs = (out.size * 1000L) / sampleRate
        resetInternalBuffer()
        return VadSpeechChunk(
            samples = out,
            sampleRate = sampleRate,
            durationMs = durMs,
            vadProcessingMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L),
            triggerReason = reason
        )
    }

    private fun resetInternalBuffer() {
        speechBuffer.clear()
        inSpeech = false
        silenceFramesMs = 0L
        speechFramesMs = 0L
    }
}
