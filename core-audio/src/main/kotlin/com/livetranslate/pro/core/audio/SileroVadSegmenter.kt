package com.livetranslate.pro.core.audio

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.sqrt

/**
 * Phrase-level Voice Activity Detection & Segmentation:
 * - Primary: Real **Silero VAD v5** via `sherpa-onnx` (`silero_vad_v5.onnx`, 512-sample 16 kHz frames)
 *   with soft default threshold (`0.35f`) and `minSpeechDuration = 180 ms`.
 * - Fallback & Pre-roll helper: Energy + ZCR VAD with:
 *   - 600 ms ambient noise-floor auto-calibration at start
 *   - 250 ms pre-roll ring buffer (never clips the first syllable!)
 *   - Configurable pause segmentation (300–500 ms) + post-roll padding
 * - Exposes live `isSpeechActive` indicator for the UI.
 */
class SileroVadSegmenter(
    private val sampleRate: Int = 16000,
    var threshold: Float = 0.35f,
    var minSilenceDurationMs: Int = 400,
    var minSpeechDurationMs: Int = 180,
    var maxSpeechDurationMs: Int = 7500
) {
    private var sherpaVad: Vad? = null

    // 250 ms pre-roll ring buffer (4000 samples at 16 kHz)
    private val preRollCapacity = (sampleRate * 250) / 1000
    private val preRollBuffer = ArrayDeque<Float>(preRollCapacity + 512)

    private val speechBuffer = ArrayList<Float>(sampleRate * 4)
    private var inSpeech: Boolean = false
    private var silenceFramesMs: Long = 0L
    private var speechFramesMs: Long = 0L

    // Ambient noise floor auto-calibration (first ~18 frames = ~576 ms)
    private var calibrationFrames = 0
    private var ambientRmsSum = 0.0
    private var calibratedNoiseFloorRms = 0.010f

    @Volatile
    var isSpeechActive: Boolean = false
        private set

    val isUsingSileroOnnx: Boolean
        get() = sherpaVad != null

    fun loadSileroModel(modelFile: File, numThreads: Int = 1): Boolean {
        release()
        if (!modelFile.exists() || modelFile.length() <= 0L) return false
        return runCatching {
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = modelFile.absolutePath,
                    threshold = threshold.coerceIn(0.15f, 0.85f),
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

    fun acceptFrame(frame: FloatArray): List<VadSpeechChunk> {
        val t0 = System.nanoTime()
        val nativeVad = sherpaVad
        if (nativeVad != null) {
            nativeVad.acceptWaveform(frame)
            isSpeechActive = nativeVad.isSpeechDetected()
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
                            triggerReason = "silero_vad_v5"
                        )
                    )
                }
            }
            return chunks
        }

        // Pure-Kotlin Energy + ZCR + Ambient Calibration + Pre-roll fallback VAD
        val frameMs = (frame.size * 1000L) / sampleRate.coerceAtLeast(1)
        val isVoice = detectSpeechAdaptive(frame)
        isSpeechActive = isVoice || inSpeech

        if (isVoice) {
            if (!inSpeech) {
                inSpeech = true
                // Prepend 250 ms pre-roll so initial consonant is never clipped!
                for (s in preRollBuffer) speechBuffer.add(s)
                preRollBuffer.clear()
            }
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
        } else {
            // Maintain 250 ms pre-roll ring buffer during silence
            for (s in frame) {
                if (preRollBuffer.size >= preRollCapacity) preRollBuffer.removeFirst()
                preRollBuffer.addLast(s)
            }
        }
        return emptyList()
    }

    fun flush(): VadSpeechChunk? {
        val t0 = System.nanoTime()
        val nativeVad = sherpaVad
        if (nativeVad != null) {
            nativeVad.flush()
            isSpeechActive = false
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

    private fun detectSpeechAdaptive(frame: FloatArray): Boolean {
        if (frame.isEmpty()) return false
        var sumSq = 0.0
        var zeroCrossings = 0
        var prev = frame[0]
        for (i in frame.indices) {
            val v = frame[i]
            sumSq += (v * v).toDouble()
            if ((v >= 0f && prev < 0f) || (v < 0f && prev >= 0f)) zeroCrossings++
            prev = v
        }
        val rms = sqrt(sumSq / frame.size).toFloat()
        val zcr = zeroCrossings.toFloat() / frame.size

        // Auto-calibrate ambient noise floor over the first 18 quiet frames (~576 ms)
        if (calibrationFrames < 18 && rms < 0.08f) {
            ambientRmsSum += rms
            calibrationFrames++
            calibratedNoiseFloorRms = ((ambientRmsSum / calibrationFrames).toFloat()).coerceIn(0.004f, 0.035f)
        }

        val baseThresh = (calibratedNoiseFloorRms * (1.8f + threshold.coerceIn(0.1f, 0.9f) * 2.2f)).coerceIn(0.012f, 0.08f)
        return rms >= baseThresh && zcr < 0.48f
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
        isSpeechActive = false
        silenceFramesMs = 0L
        speechFramesMs = 0L
    }
}
