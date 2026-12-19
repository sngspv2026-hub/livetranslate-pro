package com.livetranslate.pro.feature.diagnostics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.pipeline.DeviceHardwareProfiler
import com.livetranslate.pro.core.pipeline.LiveTranslationPipeline
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val pipeline: LiveTranslationPipeline,
    private val profiler: DeviceHardwareProfiler,
    private val logger: AppLogger
) : ViewModel() {

    val state = pipeline.state
    val logs = logger.recentLogs

    private val _benchMessage = MutableStateFlow<String?>(null)
    val benchMessage = _benchMessage.asStateFlow()

    fun runDeviceBenchmark() {
        viewModelScope.launch {
            _benchMessage.value = "Запуск замера потоков и прогрева моделей..."
            val profile = profiler.runStartupBenchmarkAndSave()
            _benchMessage.value = "Готово! Оптимум: ${profile.recommendedThreads} потока • ASR=${profile.benchmarkAsrMs}мс, MT=${profile.benchmarkMtMs}мс, TTS=${profile.benchmarkTtsMs}мс"
        }
    }

    fun runEngineeringSelfTest() {
        viewModelScope.launch {
            _benchMessage.value = "Проверка офлайн MT + Глоссарий + TTS..."
            val seg = pipeline.translateAndSpeakManualPhrase(
                text = "Check the mud pump and BOP pressure before starting the top drive.",
                sourceLang = "en"
            )
            _benchMessage.value = if (seg != null) {
                "OK (${seg.latencyMs} мс): ${seg.translatedText}"
            } else {
                "Требуется загрузка офлайн-пакета перевода в «Языковые пакеты»."
            }
        }
    }

    fun clearLogs() = logger.clearLogs()
}

@Composable
fun DiagnosticsScreen(viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val benchMsg by viewModel.benchMessage.collectAsStateWithLifecycle()

    val m = state.metrics
    val p = state.deviceProfile

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Диагностика и метрики", style = MaterialTheme.typography.titleLarge)

        // Stage Latencies vs Target <= 2000 ms
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Задержки этапов (цель ≤ 2000 мс)", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                Text(
                    "VAD: ${m.vadMs} мс  •  ASR: ${m.asrMs} мс  •  LID: ${m.lidMs} мс",
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    "MT: ${m.mtMs} мс  •  TTS: ${m.ttsMs} мс  •  ИТОГО: ${m.totalMs} мс",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (m.totalMs <= 2000L) LtpColors.EmeraldOk else LtpColors.AmberAccent
                )
                Text(
                    "RAM: ${m.ramUsedMb} МБ • Потоки: ${m.activeThreads} • T: ${"%.1f".format(m.temperatureC)}°C (${m.thermalLevel})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Батарея: ${m.batteryPercent}% • Оценка расхода: ~${"%.1f".format(m.estimatedBatteryDrainPctPerHour)}%/ч • Пропущено фраз (>3с): ${m.droppedStalePhrases}",
                    style = MaterialTheme.typography.labelSmall,
                    color = LtpColors.AmberAccent
                )
            }
        }

        // Device Profile Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Профиль устройства", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                Text("${p.manufacturer} ${p.model} • ${p.osSkinVersion}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "SoC: ${p.socHardware} • Ядер: ${p.totalCores} (произв.: ${p.performanceCores}) • RAM: ${p.totalRamMb} МБ",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "${p.androidVersion} • Реком. потоки: ${p.recommendedThreads} • NNAPI: ${if (p.useNnapi) "ON" else "OFF (CPU XNNPACK)"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::runDeviceBenchmark, modifier = Modifier.weight(1f)) {
                Text("Бенчмарк потоков")
            }
            OutlinedButton(onClick = viewModel::runEngineeringSelfTest, modifier = Modifier.weight(1f)) {
                Text("Тест MT+Глоссарий")
            }
        }

        benchMsg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = LtpColors.EmeraldOk) }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Журнал событий (без PII речи)", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = viewModel::clearLogs) { Text("Очистить") }
        }

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(logs.reversed(), key = { "${it.timestamp}_${it.tag}_${it.message.hashCode()}" }) { rec ->
                Text(
                    text = "${rec.timestamp} [${rec.level}/${rec.tag}] ${rec.message}",
                    style = MaterialTheme.typography.labelSmall,
                    color = when (rec.level) {
                        "ERROR" -> LtpColors.CrimsonAlert
                        "WARN" -> LtpColors.AmberAccent
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}
