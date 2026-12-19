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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * 16 kHz mono PCM AudioRecord capture designed to continue running when screen is off on Android 14/15
 * inside a `microphone` ForegroundService.
 * Uses `VOICE_COMMUNICATION` (hardware AEC + NS) by default, with optional `UNPROCESSED`.
 */
@Singleton
class AudioRecordInput @Inject constructor(
    private val logger: AppLogger
) : AudioInput {

    private val _waveformBars = MutableStateFlow(FloatArray(WAVEFORM_BAR_COUNT))
    override val waveformBars: StateFlow<FloatArray> = _waveformBars.asStateFlow()

    @Volatile
    private var activeRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun captureStream(sourceMode: AudioInputSourceMode): Flow<AudioFrame> = flow {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        val audioSource = when (sourceMode) {
            AudioInputSourceMode.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
            AudioInputSourceMode.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }

        var record = createRecord(audioSource, minBuf * 2)
        if (record == null && audioSource == MediaRecorder.AudioSource.UNPROCESSED) {
            logger.w("AudioInput", "UNPROCESSED audio source unsupported on this device; falling back to VOICE_COMMUNICATION")
            record = createRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, minBuf * 2)
        }
        if (record == null) {
            record = createRecord(MediaRecorder.AudioSource.MIC, minBuf * 2)
        }
        if (record == null) {
            throw IllegalStateException("Не удалось открыть микрофон (AudioRecord). Проверьте разрешение RECORD_AUDIO.")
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
        val waveformHistory = FloatArray(WAVEFORM_BAR_COUNT)
        var cursor = 0

        try {
            record.startRecording()
            logger.i("AudioInput", "AudioRecord started: ${SAMPLE_RATE}Hz mono, source=$sourceMode, aec=${aec != null}, ns=${ns != null}")
            while (currentCoroutineContext().isActive) {
                val read = record.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) continue

                val floats = FloatArray(read)
                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = shortBuf[i] / 32768f
                    floats[i] = v
                    sumSq += (v * v).toDouble()
                }
                val rms = sqrt(sumSq / read.coerceAtLeast(1)).toFloat()
                val normalized = (rms * 4.5f).coerceIn(0f, 1f)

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
            _waveformBars.value = FloatArray(WAVEFORM_BAR_COUNT)
            logger.i("AudioInput", "AudioRecord stopped and released")
        }
    }.flowOn(Dispatchers.IO)

    override fun stop() {
        runCatching { activeRecord?.stop() }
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
        const val FRAME_SAMPLES = 512 // 32 ms window (matches Silero VAD 512-sample frame!)
        const val WAVEFORM_BAR_COUNT = 48
    }
}
