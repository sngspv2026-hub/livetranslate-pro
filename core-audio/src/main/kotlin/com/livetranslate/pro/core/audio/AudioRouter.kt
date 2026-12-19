package com.livetranslate.pro.core.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioDeviceSnapshot
import com.livetranslate.pro.core.common.model.AudioOutputMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Routes audio output across Bluetooth/Wired headset, phone loudspeaker, or dual mode
 * using `AudioManager.setCommunicationDevice()` on Android 12+ (API 31+) with clean legacy fallback.
 */
@Singleton
class AudioRouter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) {
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _deviceSnapshot = MutableStateFlow(AudioDeviceSnapshot())
    val deviceSnapshot: StateFlow<AudioDeviceSnapshot> = _deviceSnapshot.asStateFlow()

    @Volatile
    private var activeMode: AudioOutputMode = AudioOutputMode.HEADSET_ONLY

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val snap = refreshDevices()
            logger.i("AudioRouter", "Audio device added -> headset=${snap.headsetConnected} (${snap.headsetName})")
            applyOutputMode(activeMode)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val snap = refreshDevices()
            logger.i("AudioRouter", "Audio device removed -> headset=${snap.headsetConnected}")
            applyOutputMode(activeMode)
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, null)
            refreshDevices()
        }
    }

    fun refreshDevices(): AudioDeviceSnapshot {
        val am = audioManager ?: return _deviceSnapshot.value
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
        val bt = outputs.firstOrNull { isBluetoothOutput(it) }
        val wired = outputs.firstOrNull { isWiredOutput(it) }
        val chosen = bt ?: wired
        val connected = chosen != null
        val name = chosen?.productName?.toString()?.trim().orEmpty().ifBlank {
            when {
                bt != null -> "Bluetooth-гарнитура"
                wired != null -> "Проводные наушники"
                else -> ""
            }
        }
        val speakerInvolved = isSpeakerInvolved(activeMode, connected)
        val summary = when (activeMode) {
            AudioOutputMode.HEADSET_ONLY -> if (connected) "Наушники ($name)" else "Нет гарнитуры (динамик)"
            AudioOutputMode.SPEAKER_ONLY -> "Динамик телефона"
            AudioOutputMode.HEADSET_AND_SPEAKER -> if (connected) "Наушники + Динамик" else "Динамик телефона"
        }
        val snapshot = AudioDeviceSnapshot(
            headsetConnected = connected,
            headsetName = name,
            isBluetooth = bt != null,
            isWired = wired != null,
            activeOutputSummary = summary,
            echoSuppressionActive = speakerInvolved
        )
        _deviceSnapshot.value = snapshot
        return snapshot
    }

    fun isSpeakerInvolved(
        mode: AudioOutputMode = activeMode,
        headsetConnected: Boolean = _deviceSnapshot.value.headsetConnected
    ): Boolean = when (mode) {
        AudioOutputMode.SPEAKER_ONLY -> true
        AudioOutputMode.HEADSET_AND_SPEAKER -> true
        AudioOutputMode.HEADSET_ONLY -> !headsetConnected
    }

    fun applyOutputMode(mode: AudioOutputMode) {
        activeMode = mode
        val am = audioManager ?: return
        val snap = refreshDevices()
        runCatching {
            when (mode) {
                AudioOutputMode.HEADSET_ONLY -> {
                    if (snap.headsetConnected) {
                        routeToHeadset(am)
                    } else {
                        routeToSpeaker(am, enterCommunication = false)
                    }
                }
                AudioOutputMode.SPEAKER_ONLY -> {
                    routeToSpeaker(am, enterCommunication = snap.headsetConnected)
                }
                AudioOutputMode.HEADSET_AND_SPEAKER -> {
                    // Android hardware audio HAL routes a single communication sink at a time;
                    // for simultaneous intelligibility we prefer speaker with echo-guard active
                    // while leaving A2DP media available if user plays media.
                    routeToSpeaker(am, enterCommunication = snap.headsetConnected)
                }
            }
        }.onFailure {
            logger.e("AudioRouter", "Failed to apply output mode $mode", it)
        }
        refreshDevices()
    }

    fun releaseRouting() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun routeToHeadset(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            val headset = am.availableCommunicationDevices.firstOrNull {
                isBluetoothOutput(it) || isWiredOutput(it)
            }
            if (headset != null) {
                am.setCommunicationDevice(headset)
            } else {
                am.clearCommunicationDevice()
                am.mode = AudioManager.MODE_NORMAL
            }
        } else {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
    }

    private fun routeToSpeaker(am: AudioManager, enterCommunication: Boolean) {
        if (enterCommunication) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (speaker != null && enterCommunication) {
                am.setCommunicationDevice(speaker)
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }
    }

    private fun isBluetoothOutput(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (info.type == AudioDeviceInfo.TYPE_BLE_HEADSET || info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    private fun isWiredOutput(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            info.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            info.type == AudioDeviceInfo.TYPE_USB_HEADSET
}
