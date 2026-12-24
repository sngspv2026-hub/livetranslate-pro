package com.livetranslate.pro.core.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioDeviceSnapshot
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.MicDevicePreference
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Crash-proof Bluetooth & Wired Audio Router for Xiaomi/HyperOS and Android 8–15:
 * - Debounces rapid Bluetooth A2DP/HFP/BLE connect/disconnect bursts by 600 ms so `AudioRecord` never races.
 * - Default `MicDevicePreference.PHONE_MIC_HD` keeps Bluetooth A2DP in crystal-clear stereo while capturing
 *   from `TYPE_BUILTIN_MIC` (never binds to an inactive Bluetooth SCO stream!).
 * - When user explicitly selects `HEADSET_SCO_MIC`, cleanly activates Bluetooth SCO (`setCommunicationDevice` API 31+
 *   or `startBluetoothSco` legacy) and falls back to `TYPE_BUILTIN_MIC` if SCO fails.
 */
@Singleton
class AudioRouter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: AppLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _deviceSnapshot = MutableStateFlow(AudioDeviceSnapshot())
    val deviceSnapshot: StateFlow<AudioDeviceSnapshot> = _deviceSnapshot.asStateFlow()

    private val _deviceChangeGeneration = MutableStateFlow(0)
    val deviceChangeGeneration: StateFlow<Int> = _deviceChangeGeneration.asStateFlow()

    @Volatile
    private var activeOutputMode: AudioOutputMode = AudioOutputMode.HEADSET_ONLY

    @Volatile
    private var activeMicPreference: MicDevicePreference = MicDevicePreference.PHONE_MIC_HD

    private var debounceJob: Job? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            scheduleDebouncedDeviceChange("added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            scheduleDebouncedDeviceChange("removed")
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, null)
            refreshDevices()
        }
    }

    private fun scheduleDebouncedDeviceChange(reason: String) {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(600L) // Coalesce rapid Bluetooth A2DP + HFP + SCO profile transitions into 1 clean event
            runCatching {
                val snap = refreshDevices()
                logger.i("AudioRouter", "Audio device $reason -> headset=${snap.headsetConnected} (${snap.headsetName}), micPref=$activeMicPreference")
                applyOutputMode(activeOutputMode)
                _deviceChangeGeneration.value = _deviceChangeGeneration.value + 1
            }.onFailure { err ->
                logger.w("AudioRouter", "Non-fatal device change callback error: ${err.message}")
            }
        }
    }

    fun isUnprocessedSupported(): Boolean = runCatching {
        audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }.getOrDefault(false)

    fun setMicDevicePreference(pref: MicDevicePreference) {
        if (activeMicPreference != pref) {
            activeMicPreference = pref
            refreshDevices()
            _deviceChangeGeneration.value = _deviceChangeGeneration.value + 1
        }
    }

    /**
     * Selects the active input device AND activates Bluetooth SCO ONLY when `HEADSET_SCO_MIC` is requested.
     * Guarantees `AudioRecord` NEVER binds to a silent/inactive BT SCO channel!
     */
    fun prepareAndFindInputDevice(pref: MicDevicePreference = activeMicPreference): Pair<AudioDeviceInfo?, String> {
        activeMicPreference = pref
        val am = audioManager ?: return null to "Встроенный микрофон"
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrDefault(emptyArray())
        val wiredMic = inputs.firstOrNull { isWiredInput(it) }
        val btMic = inputs.firstOrNull { isBluetoothInput(it) }
        val builtIn = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

        return when (pref) {
            MicDevicePreference.PHONE_MIC_HD -> {
                deactivateScoIfActive(am)
                builtIn to "Микрофон телефона (HD A2DP)"
            }
            MicDevicePreference.AUTO_WIRED_OR_PHONE -> {
                deactivateScoIfActive(am)
                if (wiredMic != null) {
                    wiredMic to "Микрофон проводной гарнитуры"
                } else {
                    builtIn to "Микрофон телефона"
                }
            }
            MicDevicePreference.HEADSET_SCO_MIC -> {
                if (wiredMic != null) {
                    deactivateScoIfActive(am)
                    wiredMic to "Микрофон проводной гарнитуры"
                } else if (btMic != null && activateBluetoothScoInput(am)) {
                    val name = btMic.productName?.toString().orEmpty().ifBlank { "BT" }
                    btMic to "Bluetooth-микрофон ($name)"
                } else {
                    deactivateScoIfActive(am)
                    builtIn to "Микрофон телефона (BT SCO недоступен)"
                }
            }
        }
    }

    fun findPreferredOutputDevice(mode: AudioOutputMode): AudioDeviceInfo? {
        val am = audioManager ?: return null
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
        val btA2dp = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val btAny = outputs.firstOrNull { isBluetoothOutput(it) }
        val wired = outputs.firstOrNull { isWiredOutput(it) }
        val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        return when (mode) {
            AudioOutputMode.HEADSET_ONLY -> {
                if (activeMicPreference == MicDevicePreference.HEADSET_SCO_MIC) {
                    wired ?: btAny ?: speaker
                } else {
                    wired ?: btA2dp ?: btAny ?: speaker
                }
            }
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
        val inputLabel = when (activeMicPreference) {
            MicDevicePreference.PHONE_MIC_HD -> "Микрофон телефона"
            MicDevicePreference.AUTO_WIRED_OR_PHONE -> if (wired != null) "Проводная гарнитура" else "Микрофон телефона"
            MicDevicePreference.HEADSET_SCO_MIC -> if (bt != null) "BT-гарнитура ($name)" else "Микрофон телефона"
        }
        val speakerInvolved = isSpeakerInvolved(activeOutputMode, connected)
        val summary = when (activeOutputMode) {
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
        mode: AudioOutputMode = activeOutputMode,
        headsetConnected: Boolean = _deviceSnapshot.value.headsetConnected
    ): Boolean = when (mode) {
        AudioOutputMode.SPEAKER_ONLY -> true
        AudioOutputMode.HEADSET_AND_SPEAKER -> true
        AudioOutputMode.HEADSET_ONLY -> !headsetConnected
    }

    fun applyOutputMode(mode: AudioOutputMode) {
        activeOutputMode = mode
        val am = audioManager ?: return
        val snap = refreshDevices()
        runCatching {
            when (mode) {
                AudioOutputMode.HEADSET_ONLY -> {
                    if (snap.headsetConnected && activeMicPreference == MicDevicePreference.HEADSET_SCO_MIC) {
                        activateBluetoothScoInput(am)
                    } else {
                        // A2DP stereo or built-in speaker: keep MODE_NORMAL (zero SCO drop/crash)
                        deactivateScoIfActive(am)
                    }
                }
                AudioOutputMode.SPEAKER_ONLY,
                AudioOutputMode.HEADSET_AND_SPEAKER -> {
                    if (snap.headsetConnected) {
                        routeToSpeakerOverridingHeadset(am)
                    } else {
                        deactivateScoIfActive(am)
                    }
                }
            }
        }.onFailure {
            logger.w("AudioRouter", "Non-fatal output routing error ($mode): ${it.message}")
        }
        refreshDevices()
    }

    fun releaseRouting() {
        val am = audioManager ?: return
        runCatching { deactivateScoIfActive(am) }
    }

    private fun activateBluetoothScoInput(am: AudioManager): Boolean = runCatching {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scoDev = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (scoDev != null) {
                am.setCommunicationDevice(scoDev)
            } else {
                false
            }
        } else {
            @Suppress("DEPRECATION")
            am.startBluetoothSco()
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = true
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            true
        }
    }.onFailure {
        logger.w("AudioRouter", "BT SCO activation failed, falling back to phone mic: ${it.message}")
    }.getOrDefault(false)

    private fun deactivateScoIfActive(am: AudioManager) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.communicationDevice != null) am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoOn) {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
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
