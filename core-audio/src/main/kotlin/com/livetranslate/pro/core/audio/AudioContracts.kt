package com.livetranslate.pro.core.audio

import com.livetranslate.pro.core.common.model.AudioInputSourceMode
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.MicDevicePreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class AudioFrame(
    val pcmFloat: FloatArray,
    val rmsNormalized: Float,
    val dbfs: Float,
    val appliedGain: Float,
    val activeSourceLabel: String,
    val activeInputDeviceLabel: String,
    val zeroLevelWarning: Boolean,
    val timestampMs: Long
)

data class VadSpeechChunk(
    val samples: FloatArray,
    val sampleRate: Int = 16000,
    val durationMs: Long,
    val vadProcessingMs: Long,
    val triggerReason: String
)

interface AudioInput {
    val waveformBars: StateFlow<FloatArray>
    fun captureStream(
        sourceMode: AudioInputSourceMode,
        micPreferenceProvider: () -> MicDevicePreference,
        manualGainProvider: () -> Float,
        agcEnabledProvider: () -> Boolean
    ): Flow<AudioFrame>
    fun stop()
}

interface AudioOutput {
    val isPlaying: StateFlow<Boolean>
    suspend fun playPcm(
        samples: FloatArray,
        sampleRate: Int,
        volumeGain: Float,
        outputMode: AudioOutputMode
    )
    fun stopPlayback()
    fun release()
}
