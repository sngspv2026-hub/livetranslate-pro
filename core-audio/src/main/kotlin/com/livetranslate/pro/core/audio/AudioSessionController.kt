package com.livetranslate.pro.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import com.livetranslate.pro.core.common.logging.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class AudioSessionInterruptions(
    val inPhoneCall: Boolean = false,
    val focusLostTransient: Boolean = false
) {
    val shouldSuspendPipeline: Boolean get() = inPhoneCall || focusLostTransient
}

/**
 * Coordinates Android AudioFocus (with optional ducking of background media)
 * and Telephony call state so incoming calls pause translation and resume cleanly afterward.
 */
@Singleton
class AudioSessionController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val _interruptions = MutableStateFlow(AudioSessionInterruptions())
    val interruptions: StateFlow<AudioSessionInterruptions> = _interruptions.asStateFlow()

    private var focusRequest: AudioFocusRequest? = null
    private var telephonyCallback: Any? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                logger.i("AudioSession", "Audio focus lost (code=$change)")
                _interruptions.value = _interruptions.value.copy(focusLostTransient = true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                logger.i("AudioSession", "Audio focus regained")
                _interruptions.value = _interruptions.value.copy(focusLostTransient = false)
            }
        }
    }

    fun requestSessionFocus(duckOtherAudio: Boolean) {
        val am = audioManager ?: return
        val gainType = if (duckOtherAudio) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(gainType)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        val res = runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        logger.i("AudioSession", "AudioFocus request result=$res (duck=$duckOtherAudio)")
        registerCallStateObserver()
    }

    fun abandonSessionFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
        unregisterCallStateObserver()
        _interruptions.value = AudioSessionInterruptions()
    }

    private fun registerCallStateObserver() {
        val tm = telephonyManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        val activeCall = state != TelephonyManager.CALL_STATE_IDLE
                        if (_interruptions.value.inPhoneCall != activeCall) {
                            logger.i("AudioSession", "Phone call state changed -> inCall=$activeCall")
                            _interruptions.value = _interruptions.value.copy(inPhoneCall = activeCall)
                        }
                    }
                }
                tm.registerTelephonyCallback(context.mainExecutor, cb)
                telephonyCallback = cb
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        val activeCall = state != TelephonyManager.CALL_STATE_IDLE
                        if (_interruptions.value.inPhoneCall != activeCall) {
                            logger.i("AudioSession", "Phone call state changed (legacy) -> inCall=$activeCall")
                            _interruptions.value = _interruptions.value.copy(inPhoneCall = activeCall)
                        }
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                telephonyCallback = listener
            }
        }.onFailure {
            // READ_PHONE_STATE is optional; audio focus still catches call interruptions reliably.
            logger.i("AudioSession", "Call state callback skipped (relying on AudioFocus): ${it.message}")
        }
    }

    private fun unregisterCallStateObserver() {
        val tm = telephonyManager ?: return
        val cb = telephonyCallback ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                tm.unregisterTelephonyCallback(cb)
            } else if (cb is PhoneStateListener) {
                @Suppress("DEPRECATION")
                tm.listen(cb, PhoneStateListener.LISTEN_NONE)
            }
        }
        telephonyCallback = null
    }
}
