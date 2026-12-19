package com.livetranslate.pro.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SileroVadSegmenterTest {

    private fun sineWaveFrame(samples: Int = 512, freqHz: Float = 300f, amplitude: Float = 0.25f): FloatArray =
        FloatArray(samples) { i ->
            (amplitude * sin(2.0 * PI * freqHz * i / 16000.0)).toFloat()
        }

    private fun silenceFrame(samples: Int = 512): FloatArray = FloatArray(samples) { 0f }

    @Test
    fun `segments speech phrase after 400ms silence pause`() {
        val vad = SileroVadSegmenter(
            sampleRate = 16000,
            threshold = 0.4f,
            minSilenceDurationMs = 384,
            minSpeechDurationMs = 250,
            maxSpeechDurationMs = 5000
        )

        val emitted = mutableListOf<VadSpeechChunk>()
        // 15 frames of speech (~480 ms)
        repeat(15) { emitted.addAll(vad.acceptFrame(sineWaveFrame())) }
        assertTrue("Should not split mid-speech", emitted.isEmpty())

        // 14 frames of silence (~448 ms > 384 ms)
        repeat(14) { emitted.addAll(vad.acceptFrame(silenceFrame())) }

        assertEquals(1, emitted.size)
        assertEquals("vad_silence_pause", emitted.first().triggerReason)
        assertTrue(emitted.first().durationMs >= 400L)
    }

    @Test
    fun `forces split when continuous monologue exceeds maxSpeechDurationMs`() {
        val vad = SileroVadSegmenter(
            sampleRate = 16000,
            threshold = 0.4f,
            minSilenceDurationMs = 400,
            minSpeechDurationMs = 200,
            maxSpeechDurationMs = 1000
        )

        val emitted = mutableListOf<VadSpeechChunk>()
        // 40 frames = 1280 ms continuous speech
        repeat(40) { emitted.addAll(vad.acceptFrame(sineWaveFrame())) }

        assertEquals(1, emitted.size)
        assertEquals("max_chunk_duration", emitted.first().triggerReason)
    }

    @Test
    fun `ignores tiny transient noise bursts shorter than minSpeechDurationMs`() {
        val vad = SileroVadSegmenter(
            sampleRate = 16000,
            threshold = 0.4f,
            minSilenceDurationMs = 320,
            minSpeechDurationMs = 250
        )

        val emitted = mutableListOf<VadSpeechChunk>()
        // Only 3 frames (~96 ms) of click noise
        repeat(3) { emitted.addAll(vad.acceptFrame(sineWaveFrame())) }
        repeat(15) { emitted.addAll(vad.acceptFrame(silenceFrame())) }

        assertTrue(emitted.isEmpty())
    }
}
