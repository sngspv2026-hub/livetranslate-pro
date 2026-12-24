package com.livetranslate.pro.feature.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.common.model.AudioInputSourceMode
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.CatchUpPolicy
import com.livetranslate.pro.core.common.model.MicDevicePreference
import com.livetranslate.pro.core.common.model.QualityMode
import com.livetranslate.pro.core.common.model.UiThemeMode
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.tts.Synthesizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsStore: AppSettingsStore,
    val synthesizer: Synthesizer
) : ViewModel() {

    val settings = settingsStore.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppSettings()
    )

    fun update(block: (AppSettings) -> AppSettings) {
        viewModelScope.launch { settingsStore.updateSettings(block) }
    }
}

@Composable
fun SettingsScreen(
    onOpenXiaomiWizard: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val s by viewModel.settings.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Настройки LiveTranslate Pro", style = MaterialTheme.typography.titleLarge)

        // 1. Voice & TTS
        SectionCard("Озвучка перевода (Piper VITS: RU / TR / EN)") {
            Text(
                "Встроенные офлайн-голоса: RU (Ирина / Дмитрий), TR (DFKI), EN (Lessac) — выбираются автоматически под язык перевода.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                viewModel.synthesizer.availableVoices.forEach { v ->
                    FilterChip(
                        selected = s.ttsVoiceId == v.id,
                        onClick = { viewModel.update { it.copy(ttsVoiceId = v.id) } },
                        label = { Text(v.displayName.substringBefore(" (")) }
                    )
                }
            }
            Text("Скорость речи: ${"%.2f".format(s.ttsSpeed)}x", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.ttsSpeed, onValueChange = { v -> viewModel.update { it.copy(ttsSpeed = v) } }, valueRange = 0.7f..1.5f)
            Text("Тембр / высота: ${"%.2f".format(s.ttsPitch)}x", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.ttsPitch, onValueChange = { v -> viewModel.update { it.copy(ttsPitch = v) } }, valueRange = 0.8f..1.25f)
            Text("Режим «догонять» при отставании > 3 с:", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = s.catchUpPolicy == CatchUpPolicy.SPEED_UP_TTS,
                    onClick = { viewModel.update { it.copy(catchUpPolicy = CatchUpPolicy.SPEED_UP_TTS) } },
                    label = { Text("Ускорять TTS") }
                )
                FilterChip(
                    selected = s.catchUpPolicy == CatchUpPolicy.SKIP_STALE,
                    onClick = { viewModel.update { it.copy(catchUpPolicy = CatchUpPolicy.SKIP_STALE) } },
                    label = { Text("Пропускать старые") }
                )
            }
        }

        // 2. Audio Routing, VAD & Echo
        SectionCard("Аудио, VAD и подавление эха") {
            Text("Вывод звука:", style = MaterialTheme.typography.labelLarge)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.outputMode == AudioOutputMode.HEADSET_ONLY, onClick = { viewModel.update { it.copy(outputMode = AudioOutputMode.HEADSET_ONLY) } }, label = { Text("Только наушники") })
                FilterChip(selected = s.outputMode == AudioOutputMode.SPEAKER_ONLY, onClick = { viewModel.update { it.copy(outputMode = AudioOutputMode.SPEAKER_ONLY) } }, label = { Text("Динамик") })
                FilterChip(selected = s.outputMode == AudioOutputMode.HEADSET_AND_SPEAKER, onClick = { viewModel.update { it.copy(outputMode = AudioOutputMode.HEADSET_AND_SPEAKER) } }, label = { Text("Оба") })
            }
            Text("Микрофон при Bluetooth-гарнитуре (по умолчанию Телефон HD — без обрывов SCO):", style = MaterialTheme.typography.labelLarge)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.micDevicePreference == MicDevicePreference.PHONE_MIC_HD, onClick = { viewModel.update { it.copy(micDevicePreference = MicDevicePreference.PHONE_MIC_HD) } }, label = { Text("Телефон (HD)") })
                FilterChip(selected = s.micDevicePreference == MicDevicePreference.AUTO_WIRED_OR_PHONE, onClick = { viewModel.update { it.copy(micDevicePreference = MicDevicePreference.AUTO_WIRED_OR_PHONE) } }, label = { Text("Проводн./Тел.") })
                FilterChip(selected = s.micDevicePreference == MicDevicePreference.HEADSET_SCO_MIC, onClick = { viewModel.update { it.copy(micDevicePreference = MicDevicePreference.HEADSET_SCO_MIC) } }, label = { Text("BT SCO микрофон") })
            }
            Text("Источник микрофона (для дальнего поля лучше VOICE_RECOGNITION или MIC):", style = MaterialTheme.typography.labelLarge)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.inputSourceMode == AudioInputSourceMode.VOICE_RECOGNITION, onClick = { viewModel.update { it.copy(inputSourceMode = AudioInputSourceMode.VOICE_RECOGNITION) } }, label = { Text("VOICE_RECOG") })
                FilterChip(selected = s.inputSourceMode == AudioInputSourceMode.MIC, onClick = { viewModel.update { it.copy(inputSourceMode = AudioInputSourceMode.MIC) } }, label = { Text("MIC") })
                FilterChip(selected = s.inputSourceMode == AudioInputSourceMode.UNPROCESSED, onClick = { viewModel.update { it.copy(inputSourceMode = AudioInputSourceMode.UNPROCESSED) } }, label = { Text("UNPROCESSED") })
                FilterChip(selected = s.inputSourceMode == AudioInputSourceMode.VOICE_COMMUNICATION, onClick = { viewModel.update { it.copy(inputSourceMode = AudioInputSourceMode.VOICE_COMMUNICATION) } }, label = { Text("VOICE_COMM") })
            }
            ToggleRow("Программное усиление микрофона (AGC к −5 дБFS)", s.autoGainControl) { v ->
                viewModel.update { it.copy(autoGainControl = v) }
            }
            Text("Чувствительность микрофона: ${"%.1f".format(s.micSensitivityGain)}x", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.micSensitivityGain, onValueChange = { v -> viewModel.update { it.copy(micSensitivityGain = v) } }, valueRange = 0.5f..3.5f)
            Text("Порог Silero VAD (ниже = чувствительнее): ${"%.2f".format(s.vadSensitivity)}", style = MaterialTheme.typography.bodyMedium)
            Slider(value = s.vadSensitivity, onValueChange = { v -> viewModel.update { it.copy(vadSensitivity = v) } }, valueRange = 0.15f..0.80f)
            Text("Пауза VAD для отправки фразы: ${s.vadSilencePauseMs} мс", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = s.vadSilencePauseMs.toFloat(),
                onValueChange = { v -> viewModel.update { it.copy(vadSilencePauseMs = v.toInt()) } },
                valueRange = 250f..600f
            )
            ToggleRow("Пропускать перевод/озвучку русской речи", s.skipWhenSourceIsRussian) { v ->
                viewModel.update { it.copy(skipWhenSourceIsRussian = v) }
            }
            ToggleRow("Приглушать другой звук (Audio Ducking)", s.duckOtherAudio) { v ->
                viewModel.update { it.copy(duckOtherAudio = v) }
            }
        }

        // 3. Performance, Threads & Quality
        SectionCard("Производительность и железо") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.qualityMode == QualityMode.SPEED, onClick = { viewModel.update { it.copy(qualityMode = QualityMode.SPEED) } }, label = { Text("Скорость") })
                FilterChip(selected = s.qualityMode == QualityMode.BALANCED, onClick = { viewModel.update { it.copy(qualityMode = QualityMode.BALANCED) } }, label = { Text("Баланс") })
                FilterChip(selected = s.qualityMode == QualityMode.QUALITY, onClick = { viewModel.update { it.copy(qualityMode = QualityMode.QUALITY) } }, label = { Text("Качество") })
            }
            Text("Потоки CPU (рекомендуется 3–4): ${s.threadCount}", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = s.threadCount.toFloat(),
                onValueChange = { v -> viewModel.update { it.copy(threadCount = v.toInt().coerceIn(1, 6)) } },
                valueRange = 1f..6f,
                steps = 4
            )
            ToggleRow("Включить NNAPI (только если бенчмарк стабилен)", s.enableNnapi) { v ->
                viewModel.update { it.copy(enableNnapi = v) }
            }
            ToggleRow("Режим экономии (отключить анимации UI)", s.powerSavingMode) { v ->
                viewModel.update { it.copy(powerSavingMode = v) }
            }
        }

        // 4. Interface & Privacy
        SectionCard("Интерфейс и приватность") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = s.uiThemeMode == UiThemeMode.DARK, onClick = { viewModel.update { it.copy(uiThemeMode = UiThemeMode.DARK) } }, label = { Text("Тёмная") })
                FilterChip(selected = s.uiThemeMode == UiThemeMode.LIGHT, onClick = { viewModel.update { it.copy(uiThemeMode = UiThemeMode.LIGHT) } }, label = { Text("Светлая") })
                FilterChip(selected = s.uiThemeMode == UiThemeMode.SYSTEM, onClick = { viewModel.update { it.copy(uiThemeMode = UiThemeMode.SYSTEM) } }, label = { Text("Системная") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("ru" to "Русский", "en" to "English", "tr" to "Türkçe").forEach { (code, name) ->
                    FilterChip(
                        selected = s.uiLanguage == code,
                        onClick = { viewModel.update { it.copy(uiLanguage = code) } },
                        label = { Text(name) }
                    )
                }
            }
            ToggleRow("Хранить историю сессий (Room)", s.keepHistory) { v ->
                viewModel.update { it.copy(keepHistory = v) }
            }
            ToggleRow("Записывать текст речи в диагностический лог", s.logSpeechContent) { v ->
                viewModel.update { it.copy(logSpeechContent = v) }
            }
        }

        // 5. System Tools
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenXiaomiWizard, modifier = Modifier.weight(1f)) {
                Text("Мастер Xiaomi/HyperOS")
            }
            OutlinedButton(onClick = onOpenDiagnostics, modifier = Modifier.weight(1f)) {
                Text("Диагностика")
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
