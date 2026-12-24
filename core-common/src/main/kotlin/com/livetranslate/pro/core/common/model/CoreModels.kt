package com.livetranslate.pro.core.common.model

import kotlinx.serialization.Serializable

@Serializable
enum class AudioOutputMode {
    HEADSET_ONLY,
    SPEAKER_ONLY,
    HEADSET_AND_SPEAKER
}

@Serializable
enum class AudioInputSourceMode {
    VOICE_RECOGNITION,
    MIC,
    UNPROCESSED,
    VOICE_COMMUNICATION
}

@Serializable
enum class MicDevicePreference {
    /** Uses phone's built-in mic while playing HD A2DP stereo into Bluetooth headphones (best for room speech, zero SCO crashes). */
    PHONE_MIC_HD,
    /** Uses wired headset mic if plugged in, otherwise phone built-in mic. */
    AUTO_WIRED_OR_PHONE,
    /** Activates Bluetooth SCO / HFP headset microphone (auto-falls back to phone mic if SCO fails). */
    HEADSET_SCO_MIC
}

@Serializable
enum class QualityMode {
    SPEED,
    BALANCED,
    QUALITY
}

@Serializable
enum class CatchUpPolicy {
    SKIP_STALE,
    SPEED_UP_TTS
}

@Serializable
enum class UiThemeMode {
    DARK,
    LIGHT,
    SYSTEM
}

enum class PipelinePhase {
    IDLE,
    EXTRACTING_MODELS,
    WARMING_UP,
    LISTENING,
    TRANSLATING,
    SPEAKING,
    PAUSED,
    ERROR
}

enum class ThermalThrottleLevel {
    NORMAL,
    MODERATE,
    SEVERE
}

@Serializable
data class DeviceProfile(
    val manufacturer: String = "",
    val model: String = "",
    val socHardware: String = "",
    val androidVersion: String = "",
    val sdkInt: Int = 26,
    val osSkinVersion: String = "",
    val isXiaomiFamily: Boolean = false,
    val totalCores: Int = 4,
    val performanceCores: Int = 4,
    val totalRamMb: Long = 4096L,
    val recommendedThreads: Int = 4,
    val useNnapi: Boolean = false,
    val unprocessedAudioSupported: Boolean = false,
    val benchmarkCompleted: Boolean = false,
    val benchmarkAsrMs: Long = 0L,
    val benchmarkMtMs: Long = 0L,
    val benchmarkTtsMs: Long = 0L
)

data class StageMetrics(
    val vadMs: Long = 0L,
    val asrMs: Long = 0L,
    val lidMs: Long = 0L,
    val mtMs: Long = 0L,
    val ttsMs: Long = 0L,
    val totalMs: Long = 0L,
    val activeThreads: Int = 4,
    val cpuLoadPercent: Int = 0,
    val ramUsedMb: Long = 0L,
    val batteryPercent: Int = 100,
    val estimatedBatteryDrainPctPerHour: Float = 0f,
    val temperatureC: Float = 32f,
    val thermalLevel: ThermalThrottleLevel = ThermalThrottleLevel.NORMAL,
    val droppedStalePhrases: Int = 0,
    val queuedTtsPhrases: Int = 0
)

data class SubtitleSegment(
    val id: Long,
    val sessionId: Long,
    val timestampMs: Long,
    val sourceLanguage: String,
    val targetLanguage: String,
    val sourceText: String,
    val translatedText: String,
    val asrConfidence: Float,
    val isFinal: Boolean,
    val appliedGlossaryTerms: List<String> = emptyList(),
    val latencyMs: Long = 0L
)

data class AudioDeviceSnapshot(
    val headsetConnected: Boolean = false,
    val headsetName: String = "",
    val isBluetooth: Boolean = false,
    val isWired: Boolean = false,
    val activeInputDeviceLabel: String = "Встроенный микрофон",
    val activeOutputSummary: String = "Динамик телефона",
    val echoSuppressionActive: Boolean = false
)

data class PipelineState(
    val phase: PipelinePhase = PipelinePhase.IDLE,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val sourceLanguageSetting: String = "auto",
    val detectedLanguage: String = "en",
    val targetLanguage: String = "ru",
    val activeEngineSummary: String = "sherpa-onnx + Marian int8",
    val livePartialSource: String = "",
    val livePartialTranslation: String = "",
    val lastFinalTranslation: String = "",
    val subtitles: List<SubtitleSegment> = emptyList(),
    val audioDevice: AudioDeviceSnapshot = AudioDeviceSnapshot(),
    val micLevelDbfs: Float = -60f,
    val vadSpeechActive: Boolean = false,
    val activeInputSourceLabel: String = "VOICE_RECOGNITION",
    val zeroMicLevelWarning: Boolean = false,
    val metrics: StageMetrics = StageMetrics(),
    val deviceProfile: DeviceProfile = DeviceProfile(),
    val volumeGain: Float = 1.0f,
    val outputMode: AudioOutputMode = AudioOutputMode.HEADSET_ONLY,
    val missingModelsWarning: Boolean = false,
    val statusBanner: String? = null,
    val errorMessage: String? = null
)

@Serializable
data class AppSettings(
    val sourceLanguage: String = "auto",
    val targetLanguage: String = "ru",
    val outputMode: AudioOutputMode = AudioOutputMode.HEADSET_ONLY,
    val inputSourceMode: AudioInputSourceMode = AudioInputSourceMode.VOICE_RECOGNITION,
    val micDevicePreference: MicDevicePreference = MicDevicePreference.PHONE_MIC_HD,
    val micSensitivityGain: Float = 1.0f,
    val autoGainControl: Boolean = true,
    val qualityMode: QualityMode = QualityMode.BALANCED,
    val catchUpPolicy: CatchUpPolicy = CatchUpPolicy.SPEED_UP_TTS,
    val catchUpThresholdMs: Long = 3000L,
    val vadSensitivity: Float = 0.35f,
    val vadSilencePauseMs: Int = 550,
    val skipWhenSourceIsRussian: Boolean = true,
    val ttsVoiceId: String = "ru_irina",
    val ttsSpeed: Float = 1.05f,
    val ttsPitch: Float = 1.0f,
    val translationVolume: Float = 1.0f,
    val duckOtherAudio: Boolean = true,
    val threadCount: Int = 4,
    val enableNnapi: Boolean = false,
    val powerSavingMode: Boolean = false,
    val uiThemeMode: UiThemeMode = UiThemeMode.DARK,
    val uiLanguage: String = "ru",
    val keepHistory: Boolean = true,
    val logSpeechContent: Boolean = false,
    val batteryThrottlePercent: Int = 15,
    val packCatalogUrl: String = "",
    val onboardingCompleted: Boolean = false,
    val initialSelfTestDone: Boolean = false,
    val enabledGlossaryDomains: Set<String> = setOf("drilling", "oil_gas", "mechanical", "electrical", "it")
)

object SupportedLanguages {
    const val AUTO = "auto"
    const val RUSSIAN = "ru"
    const val ENGLISH = "en"
    const val TURKISH = "tr"

    fun displayName(code: String, uiLang: String = "ru"): String = when (code.lowercase()) {
        AUTO -> when (uiLang) {
            "en" -> "Auto"
            "tr" -> "Otomatik"
            else -> "Авто"
        }
        RUSSIAN -> when (uiLang) {
            "en" -> "Russian"
            "tr" -> "Rusça"
            else -> "Русский"
        }
        ENGLISH -> when (uiLang) {
            "en" -> "English"
            "tr" -> "İngilizce"
            else -> "Английский"
        }
        TURKISH -> when (uiLang) {
            "en" -> "Turkish"
            "tr" -> "Türkçe"
            else -> "Турецкий"
        }
        else -> code.uppercase()
    }
}
