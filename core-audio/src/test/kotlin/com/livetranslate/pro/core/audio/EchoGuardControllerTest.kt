package com.livetranslate.pro.core.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoGuardControllerTest {

    @Test
    fun `full duplex stays open in headset-only mode even while TTS plays`() {
        val guard = EchoGuardController()
        guard.onTtsPlaybackStateChanged(true, nowMs = 1000L)
        assertFalse(guard.shouldGateMicrophone(isSpeakerInvolved = false, nowMs = 1050L))
    }

    @Test
    fun `speaker playback gates mic during speech and reverb guard tail then reopens`() {
        val guard = EchoGuardController().apply { reverbGuardMs = 250L }
        guard.onTtsPlaybackStateChanged(true, nowMs = 1000L)
        assertTrue(guard.shouldGateMicrophone(isSpeakerInvolved = true, nowMs = 1500L))

        guard.onTtsPlaybackStateChanged(false, nowMs = 2000L)
        // Inside 250 ms reverb tail
        assertTrue(guard.shouldGateMicrophone(isSpeakerInvolved = true, nowMs = 2200L))
        // After reverb tail expires -> mic reopens
        assertFalse(guard.shouldGateMicrophone(isSpeakerInvolved = true, nowMs = 2300L))
    }
}
