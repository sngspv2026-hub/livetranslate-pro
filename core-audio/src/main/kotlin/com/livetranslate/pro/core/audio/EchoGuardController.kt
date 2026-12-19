package com.livetranslate.pro.core.audio

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prevents acoustic feedback loops when translation TTS plays through the phone's loudspeaker.
 * - Headset-only output -> full duplex (ASR never gated).
 * - Loudspeaker or Both -> pauses ASR frames while TTS is speaking + a reverb tail guard window.
 * - Hard watchdog timeout (`maxGateDurationMs = 10_000L`) GUARANTEES the gate can NEVER stick permanently
 *   if Android TTS fails to deliver `onDone`/`onError` on Xiaomi/HyperOS!
 */
@Singleton
class EchoGuardController @Inject constructor() {
    @Volatile
    private var ttsActive: Boolean = false

    @Volatile
    private var ttsStartedAtMs: Long = 0L

    @Volatile
    private var lastTtsStoppedAtMs: Long = 0L

    @Volatile
    var reverbGuardMs: Long = 260L

    @Volatile
    var maxGateDurationMs: Long = 10_000L

    fun onTtsPlaybackStateChanged(isSpeaking: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (isSpeaking) {
            ttsActive = true
            ttsStartedAtMs = nowMs
        } else {
            if (ttsActive) {
                lastTtsStoppedAtMs = nowMs
            }
            ttsActive = false
        }
    }

    fun forceReset() {
        ttsActive = false
        ttsStartedAtMs = 0L
        lastTtsStoppedAtMs = 0L
    }

    fun isTtsActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!ttsActive) return false
        if (ttsStartedAtMs > 0L && nowMs - ttsStartedAtMs > maxGateDurationMs) {
            // Hard watchdog safety release: never let mic stay muted forever!
            ttsActive = false
            lastTtsStoppedAtMs = 0L
            return false
        }
        return true
    }

    fun shouldGateMicrophone(
        isSpeakerInvolved: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isSpeakerInvolved) return false
        if (isTtsActive(nowMs)) return true
        if (lastTtsStoppedAtMs <= 0L) return false
        val elapsed = nowMs - lastTtsStoppedAtMs
        return elapsed in 0L..reverbGuardMs
    }
}
