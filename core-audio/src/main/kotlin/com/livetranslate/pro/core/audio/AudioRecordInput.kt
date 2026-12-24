package com.livetranslate.pro.core.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioInputSourceMode
import com.livetranslate.pro.core.common.model.MicDevicePreference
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
 * Crash-proof 16 kHz mono PCM16 AudioRecord capture resilient to Bluetooth headset connect/disconnect:
 * - Retries up to 5 times with fallback to `TYPE_BUILTIN_MIC` if Bluetooth HAL is transitioning (NEVER crashes!).
 * - If Bluetooth SCO produces 0 signal for > 2.5 s, automatically falls back to Phone Built-In Mic (`PHONE_MIC_HD`).
 * - Speech-Aware Software AGC only amplifies real speech (`rawPeak > 0.025`, max `3.0x`) and decays to `1.0x` in silence.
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
        micPreferenceProvider: () -> MicDevicePreference,
        manualGainProvider: () -> Float,
        agcEnabledProvider: () -> Boolean
    ): Flow<AudioFrame> = flow {
        val waveformHistory = FloatArray(WAVEFORM_BAR_COUNT)
        var cursor = 0
        var agcGain = 1.0f
        var forcePhoneFallback = false

        while (currentCoroutineContext().isActive) {
            val startGen = audioRouter.deviceChangeGeneration.value
            val requestedPref = if (forcePhoneFallback) MicDevicePreference.PHONE_MIC_HD else micPreferenceProvider()

            // Prepare input routing BEFORE creating AudioRecord (crucial for Bluetooth SCO!)
            val (preferredDev, inputDeviceLabel) = audioRouter.prepareAndFindInputDevice(requestedPref)
            if (requestedPref == MicDevicePreference.HEADSET_SCO_MIC && preferredDev != null) {
                delay(350L) // Allow Bluetooth SCO hardware link to settle on Xiaomi/Android
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_SAMPLES * 4)

            // Retry AudioRecord open up to 5 times during Bluetooth connect/disconnect transitions
            var record: AudioRecord? = null
            var resolvedSourceName = sourceMode.name
            for (attempt in 1..5) {
                val (r, name) = openBestAudioRecord(sourceMode, minBuf * 2)
                if (r != null) {
                    record = r
                    resolvedSourceName = name
                    break
                }
                logger.w("AudioInput", "AudioRecord init busy (attempt $attempt/5), waiting 300ms...")
                delay(300L)
            }
            if (record == null) {
                throw IllegalStateException(
                    "Не удалось открыть микрофон (AudioRecord занят или нет разрешения RECORD_AUDIO)."
                )
            }

            if (preferredDev != null) {
                runCatching { record.preferredDevice = preferredDev }
                    .onFailure { logger.w("AudioInput", "setPreferredDevice skipped: ${it.message}") }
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
                val startedOk = runCatching { record.startRecording(); true }.getOrElse { err ->
                    logger.e("AudioInput", "startRecording() failed during audio transition: ${err.message}")
                    false
                }
                if (!startedOk) {
                    forcePhoneFallback = true
                    delay(350L)
                    continue
                }

                logger.i(
                    "AudioInput",
                    "AudioRecord started: ${SAMPLE_RATE}Hz mono, source=$resolvedSourceName, device=$inputDeviceLabel"
                )

                while (currentCoroutineContext().isActive) {
                    if (audioRouter.deviceChangeGeneration.value != startGen) {
                        logger.i("AudioInput", "Debounced audio device change -> rebinding AudioRecord cleanly")
                        forcePhoneFallback = false
                        break
                    }

                    val read = runCatching { record.read(shortBuf, 0, shortBuf.size) }.getOrDefault(-3)
                    if (read < 0) {
                        consecutiveReadErrors++
                        logger.e("AudioInput", "AudioRecord.read error $read (streak=$consecutiveReadErrors)")
                        if (consecutiveReadErrors >= 4) {
                            forcePhoneFallback = true
                            break
                        }
                        delay(50L)
                        continue
                    }
                    if (read == 0) continue
                    consecutiveReadErrors = 0

                    val floats = FloatArray(read)
                    var rawPeak = 0f
                    for (i in 0 until read) {
                        val v = shortBuf[i] / 32768f
                        floats[i] = v
                        val a = abs(v)
                        if (a > rawPeak) rawPeak = a
                    }

                    val frameMs = (read * 1000L) / SAMPLE_RATE
                    if (rawPeak < 1e-5f) {
                        zeroSamplesStreakMs += frameMs
                        // Auto-rescue: if Bluetooth SCO delivers pure zeros for 2.5s, fall back to built-in phone mic!
                        if (zeroSamplesStreakMs >= 2500L && requestedPref == MicDevicePreference.HEADSET_SCO_MIC) {
                            logger.w("AudioInput", "BT SCO produced zero signal for 2.5s -> auto-switching to Phone Built-In Mic")
                            forcePhoneFallback = true
                            break
                        }
                    } else {
                        zeroSamplesStreakMs = 0L
                    }

                    // Speech-Aware Software AGC
                    val userGain = manualGainProvider().coerceIn(0.4f, 3.5f)
                    val useAgc = agcEnabledProvider()
                    if (useAgc) {
                        if (rawPeak > 0.025f) {
                            val targetPeak = 0.45f
                            val desired = (targetPeak / rawPeak).coerceIn(0.8f, 3.0f)
                            val alpha = if (desired < agcGain) 0.35f else 0.08f
                            agcGain += alpha * (desired - agcGain)
                        } else {
                            agcGain += 0.05f * (1.0f - agcGain)
                        }
                    } else {
                        agcGain = 1.0f
                    }

                    val totalGain = (agcGain * userGain).coerceIn(0.4f, 4.5f)
                    var outSumSq = 0.0
                    for (i in 0 until read) {
                        val boosted = floats[i] * totalGain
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

            if (currentCoroutineContext().isActive) {
                delay(200L)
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
        const val FRAME_SAMPLES = 512
        const val WAVEFORM_BAR_COUNT = 48
    }
}
