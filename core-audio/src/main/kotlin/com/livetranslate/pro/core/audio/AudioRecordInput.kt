package com.livetranslate.pro.core.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioInputSourceMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Resilient 16 kHz mono PCM16 AudioRecord capture designed specifically for far-field (0.5–1 m)
 * room speech on Xiaomi / HyperOS smartphones without headphones AND with Bluetooth/wired headsets:
 * - Default source: `VOICE_RECOGNITION` (avoids Xiaomi's telephony near-field attenuation of `VOICE_COMMUNICATION`).
 * - Supports all 4 sources: `VOICE_RECOGNITION`, `MIC`, `UNPROCESSED`, `VOICE_COMMUNICATION`.
 * - Explicitly binds `record.preferredDevice` (`TYPE_BUILTIN_MIC` when no headset connected) and
 *   automatically recreates `AudioRecord` if headset changes or `read < 0` occurs!
 * - Built-in Software AGC + manual sensitivity gain normalizing peaks toward -6..-3 dBFS (`0.50..0.70`) before VAD/ASR.
 * - Real-time zero-signal watchdog warning if microphone outputs 0.0 for > 3 seconds.
 */
@Singleton
class AudioRecordInput @Inject constructor(
    private val audioRouter: AudioRouter,
    private val logger: AppLogger
) : AudioInput {

    private val _waveformBars = MutableStateFlow(FloatArray(WAVEFORM_BAR_COUNT))
    override val waveformBars: StateFlow<FloatArray> = _waveformBars.asStateFlow()

    @Volatile
    private var activeRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun captureStream(
        sourceMode: AudioInputSourceMode,
        manualGainProvider: () -> Float,
        agcEnabledProvider: () -> Boolean
    ): Flow<AudioFrame> = flow {
        val waveformHistory = FloatArray(WAVEFORM_BAR_COUNT)
        var cursor = 0
        var agcGain = 1.5f

        while (currentCoroutineContext().isActive) {
            val startGen = audioRouter.deviceChangeGeneration.value
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SAMPLES * 4)

            val (record, resolvedSourceName) = openBestAudioRecord(sourceMode, minBuf * 2)
            if (record == null) {
                throw IllegalStateException(
                    "Не удалось открыть микрофон (AudioRecord UNINITIALIZED). Проверьте разрешение RECORD_AUDIO и убедитесь, что микрофон не занят другим приложением."
                )
            }

            val (preferredDev, inputDeviceLabel) = audioRouter.findPreferredInputDevice()
            if (preferredDev != null) {
                runCatching { record.preferredDevice = preferredDev }
            }

            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            if (sourceMode == AudioInputSourceMode.VOICE_COMMUNICATION) {
                runCatching {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
                    }
                }
            }

            activeRecord = record
            val shortBuf = ShortArray(FRAME_SAMPLES)
            var zeroSamplesStreakMs = 0L
            var consecutiveReadErrors = 0

            try {
                record.startRecording()
                logger.i(
                    "AudioInput",
                    "AudioRecord started: ${SAMPLE_RATE}Hz mono, source=$resolvedSourceName, device=$inputDeviceLabel"
                )

                while (currentCoroutineContext().isActive) {
                    // Rebind AudioRecord cleanly if user plugged/unplugged headphones
                    if (audioRouter.deviceChangeGeneration.value != startGen) {
                        logger.i("AudioInput", "Audio device topology changed -> recreating AudioRecord cleanly")
                        break
                    }

                    val read = record.read(shortBuf, 0, shortBuf.size)
                    if (read < 0) {
                        consecutiveReadErrors++
                        logger.e("AudioInput", "AudioRecord.read returned error code $read (streak=$consecutiveReadErrors)")
                        if (consecutiveReadErrors >= 5) {
                            logger.w("AudioInput", "Recreating AudioRecord after read errors")
                            break
                        }
                        delay(50L)
                        continue
                    }
                    if (read == 0) continue
                    consecutiveReadErrors = 0

                    // Convert PCM16 -> raw float & measure raw peak/RMS
                    val floats = FloatArray(read)
                    var rawPeak = 0f
                    var rawSumSq = 0.0
                    for (i in 0 until read) {
                        val v = shortBuf[i] / 32768f
                        floats[i] = v
                        val a = abs(v)
                        if (a > rawPeak) rawPeak = a
                        rawSumSq += (v * v).toDouble()
                    }
                    val rawRms = sqrt(rawSumSq / read).toFloat()

                    // Track zero-level mic failure (e.g. hardware muted / hijacked by another app)
                    val frameMs = (read * 1000L) / SAMPLE_RATE
                    if (rawPeak < 1e-5f) {
                        zeroSamplesStreakMs += frameMs
                    } else {
                        zeroSamplesStreakMs = 0L
                    }

                    // Speech-Aware Software AGC:
                    // Only boosts when actual speech energy is present (rawPeak > 0.025 ~= -32 dBFS).
                    // During room silence, smoothly decays back toward 1.0x so room hiss is NEVER amplified to -11 dBFS!
                    val userGain = manualGainProvider().coerceIn(0.4f, 3.5f)
                    val useAgc = agcEnabledProvider()
                    if (useAgc) {
                        if (rawPeak > 0.025f) {
                            val targetPeak = 0.45f // ~ -7 dBFS
                            val desired = (targetPeak / rawPeak).coerceIn(0.8f, 3.0f)
                            val alpha = if (desired < agcGain) 0.35f else 0.08f
                            agcGain += alpha * (desired - agcGain)
                        } else {
                            // Room silence: gently return AGC gain to 1.0x so noise floor stays quiet & clean for Silero VAD
                            agcGain += 0.05f * (1.0f - agcGain)
                        }
                    } else {
                        agcGain = 1.0f
                    }

                    val totalGain = (agcGain * userGain).coerceIn(0.4f, 4.5f)
                    var outSumSq = 0.0
                    for (i in 0 until read) {
                        val boosted = floats[i] * totalGain
                        // Soft clip prevents harsh distortion while maximizing VAD/ASR clarity
                        val safe = if (boosted > 0.92f || boosted < -0.92f) tanh(boosted.toDouble()).toFloat() else boosted
                        floats[i] = safe
                        outSumSq += (safe * safe).toDouble()
                    }

                    val outRms = sqrt(outSumSq / read).toFloat()
                    val dbfs = if (outRms > 1e-6f) (20.0 * log10(outRms.toDouble())).toFloat().coerceIn(-60f, 0f) else -60f
                    val normalized = ((dbfs + 55f) / 50f).coerceIn(0f, 1f)

                    waveformHistory[cursor] = normalized
                    cursor = (cursor + 1) % WAVEFORM_BAR_COUNT
                    val ordered = FloatArray(WAVEFORM_BAR_COUNT)
                    for (i in 0 until WAVEFORM_BAR_COUNT) {
                        ordered[i] = waveformHistory[(cursor + i) % WAVEFORM_BAR_COUNT]
                    }
                    _waveformBars.value = ordered

                    emit(
                        AudioFrame(
                            pcmFloat = floats,
                            rmsNormalized = normalized,
                            dbfs = dbfs,
                            appliedGain = totalGain,
                            activeSourceLabel = resolvedSourceName,
                            activeInputDeviceLabel = inputDeviceLabel,
                            zeroLevelWarning = zeroSamplesStreakMs >= 3000L,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { record.stop() }
                runCatching { record.release() }
                if (activeRecord === record) activeRecord = null
            }

            // Small pause before recreating after device change / read error
            if (currentCoroutineContext().isActive) {
                delay(120L)
            }
        }
        _waveformBars.value = FloatArray(WAVEFORM_BAR_COUNT)
    }.flowOn(Dispatchers.IO)

    override fun stop() {
        runCatching { activeRecord?.stop() }
    }

    private fun openBestAudioRecord(
        requested: AudioInputSourceMode,
        bufferBytes: Int
    ): Pair<AudioRecord?, String> {
        val candidates = when (requested) {
            AudioInputSourceMode.VOICE_RECOGNITION -> listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
            AudioInputSourceMode.MIC -> listOf(
                MediaRecorder.AudioSource.MIC to "MIC",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
            )
            AudioInputSourceMode.UNPROCESSED -> listOf(
                MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
            AudioInputSourceMode.VOICE_COMMUNICATION -> listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
        }
        for ((src, name) in candidates) {
            val rec = createRecord(src, bufferBytes)
            if (rec != null) return rec to name
        }
        return null to requested.name
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(source: Int, bufferBytes: Int): AudioRecord? = runCatching {
        val r = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes
        )
        if (r.state == AudioRecord.STATE_INITIALIZED) r else {
            r.release()
            null
        }
    }.getOrNull()

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 512 // 32 ms window matching Silero VAD v5
        const val WAVEFORM_BAR_COUNT = 48
    }
}
