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
 * Routes audio input & output cleanly across Bluetooth/Wired headset and built-in phone mic/speaker:
 * - Emits `deviceChangeGeneration` whenever a headset connects/disconnects so `AudioRecordInput` can rebind cleanly.
 * - Explicitly finds `TYPE_BUILTIN_MIC` when no headset is connected (critical on Xiaomi/HyperOS!).
 * - Uses `AudioManager.setCommunicationDevice()` (API 31+) with clean legacy fallback.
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

    private val _deviceChangeGeneration = MutableStateFlow(0)
    val deviceChangeGeneration: StateFlow<Int> = _deviceChangeGeneration.asStateFlow()

    @Volatile
    private var activeMode: AudioOutputMode = AudioOutputMode.HEADSET_ONLY

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val snap = refreshDevices()
            logger.i("AudioRouter", "Audio device added -> headset=${snap.headsetConnected} (${snap.headsetName})")
            applyOutputMode(activeMode)
            _deviceChangeGeneration.value = _deviceChangeGeneration.value + 1
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val snap = refreshDevices()
            logger.i("AudioRouter", "Audio device removed -> headset=${snap.headsetConnected}")
            applyOutputMode(activeMode)
            _deviceChangeGeneration.value = _deviceChangeGeneration.value + 1
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, null)
            refreshDevices()
        }
    }

    fun isUnprocessedSupported(): Boolean = runCatching {
        audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }.getOrDefault(false)

    fun findPreferredInputDevice(): Pair<AudioDeviceInfo?, String> {
        val am = audioManager ?: return null to "Встроенный микрофон"
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
        val wiredMic = inputs.firstOrNull { isWiredInput(it) }
        val btMic = inputs.firstOrNull { isBluetoothInput(it) }
        val builtIn = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

        // Without headphones -> explicitly select TYPE_BUILTIN_MIC!
        val chosen = wiredMic ?: btMic ?: builtIn
        val label = when {
            wiredMic != null -> "Микрофон гарнитуры (проводной)"
            btMic != null -> "Bluetooth-микрофон (${btMic.productName?.toString().orEmpty().ifBlank { "BT" }})"
            builtIn != null -> "Встроенный микрофон телефона"
            else -> "Микрофон по умолчанию"
        }
        return chosen to label
    }

    fun findPreferredOutputDevice(mode: AudioOutputMode): AudioDeviceInfo? {
        val am = audioManager ?: return null
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
        val bt = outputs.firstOrNull { isBluetoothOutput(it) }
        val wired = outputs.firstOrNull { isWiredOutput(it) }
        val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        return when (mode) {
            AudioOutputMode.HEADSET_ONLY -> wired ?: bt ?: speaker
            AudioOutputMode.SPEAKER_ONLY -> speaker
            AudioOutputMode.HEADSET_AND_SPEAKER -> speaker
        }
    }

    fun refreshDevices(): AudioDeviceSnapshot {
        val am = audioManager ?: return _deviceSnapshot.value
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
        val bt = outputs.firstOrNull { isBluetoothOutput(it) }
        val wired = outputs.firstOrNull { isWiredOutput(it) }
        val chosen = wired ?: bt
        val connected = chosen != null
        val name = chosen?.productName?.toString()?.trim().orEmpty().ifBlank {
            when {
                wired != null -> "Проводные наушники"
                bt != null -> "Bluetooth-гарнитура"
                else -> ""
            }
        }
        val (_, inputLabel) = findPreferredInputDevice()
        val speakerInvolved = isSpeakerInvolved(activeMode, connected)
        val summary = when (activeMode) {
            AudioOutputMode.HEADSET_ONLY -> if (connected) "Наушники ($name)" else "Динамик (гарнитура не подкл.)"
            AudioOutputMode.SPEAKER_ONLY -> "Динамик телефона"
            AudioOutputMode.HEADSET_AND_SPEAKER -> if (connected) "Наушники + Динамик" else "Динамик телефона"
        }
        val snapshot = AudioDeviceSnapshot(
            headsetConnected = connected,
            headsetName = name,
            isBluetooth = bt != null,
            isWired = wired != null,
            activeInputDeviceLabel = inputLabel,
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
                        // No headset connected -> keep MODE_NORMAL so built-in mic isn't hijacked by telephony SCO!
                        releaseCommunicationToNormal(am)
                    }
                }
                AudioOutputMode.SPEAKER_ONLY,
                AudioOutputMode.HEADSET_AND_SPEAKER -> {
                    if (snap.headsetConnected) {
                        routeToSpeakerOverridingHeadset(am)
                    } else {
                        releaseCommunicationToNormal(am)
                    }
                }
            }
        }.onFailure {
            logger.e("AudioRouter", "Failed to apply output mode $mode", it)
        }
        refreshDevices()
    }

    fun releaseRouting() {
        val am = audioManager ?: return
        runCatching { releaseCommunicationToNormal(am) }
    }

    private fun releaseCommunicationToNormal(am: AudioManager) {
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

    private fun routeToHeadset(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Keep MODE_NORMAL for A2DP stereo / wired playback unless BT SCO mic is explicitly needed
            am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
        } else {
            am.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
    }

    private fun routeToSpeakerOverridingHeadset(am: AudioManager) {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (speaker != null) am.setCommunicationDevice(speaker) else am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }
    }

    private fun isBluetoothInput(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isWiredInput(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || info.type == AudioDeviceInfo.TYPE_USB_HEADSET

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
