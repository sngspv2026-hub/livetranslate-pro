package com.livetranslate.pro.core.audio

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prevents acoustic feedback loops when translation TTS plays through the phone's loudspeaker.
 * - Headset-only output -> full duplex (ASR never gated).
 * - Loudspeaker or Both -> pauses ASR frames while TTS is speaking + a reverb tail guard window.
 */
@Singleton
class EchoGuardController @Inject constructor() {
    @Volatile
    private var ttsActive: Boolean = false

    @Volatile
    private var lastTtsStoppedAtMs: Long = 0L

    @Volatile
    var reverbGuardMs: Long = 260L

    fun onTtsPlaybackStateChanged(isSpeaking: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (!isSpeaking && ttsActive) {
            lastTtsStoppedAtMs = nowMs
        }
        ttsActive = isSpeaking
    }

    fun isTtsActive(): Boolean = ttsActive

    fun shouldGateMicrophone(
        isSpeakerInvolved: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isSpeakerInvolved) return false
        if (ttsActive) return true
        val elapsed = nowMs - lastTtsStoppedAtMs
        return elapsed in 0L..reverbGuardMs
    }
}
