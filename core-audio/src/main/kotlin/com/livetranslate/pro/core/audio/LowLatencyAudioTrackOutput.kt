package com.livetranslate.pro.core.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioOutputMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.tanh

/**
 * Low-latency `AudioTrack` PCM output with explicit `preferredDevice` routing,
 * independent volume boost (soft-clipped), and guaranteed `EchoGuardController` release.
 */
@Singleton
class LowLatencyAudioTrackOutput @Inject constructor(
    private val audioRouter: AudioRouter,
    private val echoGuard: EchoGuardController,
    private val logger: AppLogger
) : AudioOutput {

    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    @Volatile
    private var activeTrack: AudioTrack? = null

    override suspend fun playPcm(
        samples: FloatArray,
        sampleRate: Int,
        volumeGain: Float,
        outputMode: AudioOutputMode
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        audioRouter.applyOutputMode(outputMode)

        val pcm16 = ShortArray(samples.size)
        val gain = volumeGain.coerceIn(0f, 1.8f)
        for (i in samples.indices) {
            val scaled = samples[i] * gain
            val clamped = if (scaled > 1f || scaled < -1f) tanh(scaled.toDouble()).toFloat() else scaled
            pcm16[i] = (clamped * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val usage = if (outputMode == AudioOutputMode.SPEAKER_ONLY && audioRouter.deviceSnapshot.value.headsetConnected) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.onFailure { err ->
            logger.e("AudioTrackOut", "Failed to build AudioTrack", err)
        }.getOrNull() ?: return@withContext

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            logger.e("AudioTrackOut", "AudioTrack uninitialized during device transition")
            runCatching { track.release() }
            return@withContext
        }

        audioRouter.findPreferredOutputDevice(outputMode)?.let { dev ->
            runCatching { track.preferredDevice = dev }
        }

        activeTrack = track
        _isPlaying.value = true
        echoGuard.onTtsPlaybackStateChanged(true)
        try {
            track.play()
            var offset = 0
            while (offset < pcm16.size && _isPlaying.value) {
                val chunk = minOf(2048, pcm16.size - offset)
                val written = track.write(pcm16, offset, chunk, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
        } catch (t: Throwable) {
            logger.e("AudioTrackOut", "Playback error", t)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            if (activeTrack === track) activeTrack = null
            _isPlaying.value = false
            echoGuard.onTtsPlaybackStateChanged(false)
        }
    }

    override fun stopPlayback() {
        _isPlaying.value = false
        echoGuard.onTtsPlaybackStateChanged(false)
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
        }
    }

    override fun release() {
        stopPlayback()
        runCatching { activeTrack?.release() }
        activeTrack = null
    }
}
