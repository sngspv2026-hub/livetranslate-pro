package com.livetranslate.pro.core.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioInputSourceMode
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.MicDevicePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class MicLoopbackResult(
    val success: Boolean,
    val inputDeviceLabel: String,
    val sourceLabel: String,
    val peakDbfs: Float,
    val rmsDbfs: Float,
    val durationMs: Long,
    val message: String
)

/**
 * 3-Second Microphone Loopback Diagnostic Tool:
 * Records 3.0 s from the user's configured audio source + Bluetooth/Phone mic routing,
 * computes real peak & RMS dBFS levels, and plays the clip back immediately so the user
 * can verify acoustic clarity of Phone HD vs Wired vs Bluetooth SCO microphone.
 */
@Singleton
class MicLoopbackTester @Inject constructor(
    private val audioRouter: AudioRouter,
    private val audioOutput: AudioOutput,
    private val logger: AppLogger
) {
    @SuppressLint("MissingPermission")
    suspend fun recordAndPlayback(
        sourceMode: AudioInputSourceMode,
        micPreference: MicDevicePreference,
        outputMode: AudioOutputMode,
        durationSeconds: Float = 3.0f,
        onStatus: (String) -> Unit = {}
    ): MicLoopbackResult = withContext(Dispatchers.IO) {
        val sampleRate = 16000
        val totalSamples = (sampleRate * durationSeconds).toInt().coerceIn(sampleRate, sampleRate * 5)
        val (preferredDev, devLabel) = audioRouter.prepareAndFindInputDevice(micPreference)
        if (micPreference == MicDevicePreference.HEADSET_SCO_MIC && preferredDev != null) {
            onStatus("Подключение Bluetooth SCO микрофона...")
            delay(350L)
        }

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        val audioSrc = when (sourceMode) {
            AudioInputSourceMode.MIC -> MediaRecorder.AudioSource.MIC
            AudioInputSourceMode.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
            AudioInputSourceMode.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            AudioInputSourceMode.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        val record = runCatching {
            AudioRecord(
                audioSrc,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull() ?: runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()

        if (record == null) {
            return@withContext MicLoopbackResult(
                success = false,
                inputDeviceLabel = devLabel,
                sourceLabel = sourceMode.name,
                peakDbfs = -60f,
                rmsDbfs = -60f,
                durationMs = 0L,
                message = "Не удалось открыть микрофон (проверьте разрешение RECORD_AUDIO и остановите активный перевод)."
            )
        }

        if (preferredDev != null) {
            runCatching { record.preferredDevice = preferredDev }
        }

        val captured = FloatArray(totalSamples)
        var capturedCount = 0
        var peak = 0f
        var sumSq = 0.0
        val t0 = System.nanoTime()

        try {
            onStatus("Запись 3 секунды ($devLabel)... Говорите!")
            record.startRecording()
            val chunk = ShortArray(512)
            while (capturedCount < totalSamples) {
                val toRead = minOf(chunk.size, totalSamples - capturedCount)
                val n = record.read(chunk, 0, toRead)
                if (n <= 0) break
                for (i in 0 until n) {
                    val f = chunk[i] / 32768f
                    captured[capturedCount + i] = f
                    val a = abs(f)
                    if (a > peak) peak = a
                    sumSq += (f * f).toDouble()
                }
                capturedCount += n
            }
        } catch (t: Throwable) {
            logger.e("MicLoopback", "Record error", t)
            return@withContext MicLoopbackResult(
                success = false,
                inputDeviceLabel = devLabel,
                sourceLabel = sourceMode.name,
                peakDbfs = -60f,
                rmsDbfs = -60f,
                durationMs = 0L,
                message = "Ошибка записи: ${t.message}"
            )
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val rms = if (capturedCount > 0) sqrt(sumSq / capturedCount).toFloat() else 0f
        val peakDbfs = if (peak > 1e-6f) (20.0 * log10(peak.toDouble())).toFloat().coerceIn(-60f, 0f) else -60f
        val rmsDbfs = if (rms > 1e-6f) (20.0 * log10(rms.toDouble())).toFloat().coerceIn(-60f, 0f) else -60f

        if (capturedCount > 0) {
            onStatus("Воспроизведение записи (${capturedCount / 16} мс)...")
            val slice = if (capturedCount == captured.size) captured else captured.copyOf(capturedCount)
            runCatching {
                audioOutput.playPcm(
                    samples = slice,
                    sampleRate = sampleRate,
                    volumeGain = 1.15f,
                    outputMode = outputMode
                )
            }
        }

        val verdict = when {
            peakDbfs < -48f -> "Сигнал почти отсутствует (${peakDbfs.toInt()} дБFS). Попробуйте переключить микрофон на «Телефон (HD)»."
            peakDbfs < -24f -> "Тихий, но рабочий сигнал (пик ${peakDbfs.toInt()} дБFS, RMS ${rmsDbfs.toInt()} дБFS)."
            else -> "Отличный чистый сигнал! Пик ${peakDbfs.toInt()} дБFS, RMS ${rmsDbfs.toInt()} дБFS."
        }
        logger.i("MicLoopback", "3s test done: dev=$devLabel, peak=${peakDbfs.toInt()}dBFS, rms=${rmsDbfs.toInt()}dBFS")

        MicLoopbackResult(
            success = peakDbfs >= -48f,
            inputDeviceLabel = devLabel,
            sourceLabel = sourceMode.name,
            peakDbfs = peakDbfs,
            rmsDbfs = rmsDbfs,
            durationMs = elapsedMs,
            message = verdict
        )
    }
}
