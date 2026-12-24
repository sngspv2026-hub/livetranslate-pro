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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import com.livetranslate.pro.core.audio.MicLoopbackResult
import com.livetranslate.pro.core.audio.MicLoopbackTester
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.pipeline.DeviceHardwareProfiler
import com.livetranslate.pro.core.pipeline.LiveTranslationPipeline
import com.livetranslate.pro.core.pipeline.SelfTestRunner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val pipeline: LiveTranslationPipeline,
    private val profiler: DeviceHardwareProfiler,
    private val selfTestRunner: SelfTestRunner,
    private val micLoopbackTester: MicLoopbackTester,
    private val settingsStore: AppSettingsStore,
    private val logger: AppLogger
) : ViewModel() {

    val state = pipeline.state
    val logs = logger.recentLogs
    val selfTestReport = selfTestRunner.report

    private val _benchMessage = MutableStateFlow<String?>(null)
    val benchMessage = _benchMessage.asStateFlow()

    private val _micTestRunning = MutableStateFlow(false)
    val micTestRunning = _micTestRunning.asStateFlow()

    private val _micTestStatus = MutableStateFlow("Запишет 3 секунды и сразу воспроизведёт — проверьте чистоту микрофона (Телефон HD vs BT SCO).")
    val micTestStatus = _micTestStatus.asStateFlow()

    private val _micTestResult = MutableStateFlow<MicLoopbackResult?>(null)
    val micTestResult = _micTestResult.asStateFlow()

    fun runSelfTest() {
        viewModelScope.launch { selfTestRunner.runFullSelfTest() }
    }

    fun runMicLoopbackTest() {
        if (_micTestRunning.value) return
        viewModelScope.launch {
            if (pipeline.state.value.isRunning) {
                _micTestStatus.value = "Сначала остановите активный перевод на главном экране, чтобы освободить микрофон."
                return@launch
            }
            _micTestRunning.value = true
            _micTestResult.value = null
            try {
                val s = settingsStore.settingsFlow.first()
                val res = micLoopbackTester.recordAndPlayback(
                    sourceMode = s.inputSourceMode,
                    micPreference = s.micDevicePreference,
                    outputMode = s.outputMode,
                    durationSeconds = 3.0f,
                    onStatus = { msg -> _micTestStatus.value = msg }
                )
                _micTestResult.value = res
                _micTestStatus.value = res.message
            } finally {
                _micTestRunning.value = false
            }
        }
    }

    fun runDeviceBenchmark() {
        viewModelScope.launch {
            _benchMessage.value = "Запуск замера потоков и прогрева моделей..."
            val profile = profiler.runStartupBenchmarkAndSave()
            _benchMessage.value = "Оптимум: ${profile.recommendedThreads} потока • ASR=${profile.benchmarkAsrMs}мс, MT=${profile.benchmarkMtMs}мс, TTS=${profile.benchmarkTtsMs}мс"
        }
    }

    fun clearLogs() = logger.clearLogs()
}

@Composable
fun DiagnosticsScreen(viewModel: DiagnosticsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val report by viewModel.selfTestReport.collectAsStateWithLifecycle()
    val benchMsg by viewModel.benchMessage.collectAsStateWithLifecycle()
    val micRunning by viewModel.micTestRunning.collectAsStateWithLifecycle()
    val micStatus by viewModel.micTestStatus.collectAsStateWithLifecycle()
    val micResult by viewModel.micTestResult.collectAsStateWithLifecycle()

    val m = state.metrics
    val p = state.deviceProfile

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Диагностика и самотест", style = MaterialTheme.typography.titleLarge)
        }

        // 1. 3-Second Mic Loopback Test Card (Phone HD vs Bluetooth SCO clarity check)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Тест микрофона (3 сек)", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                        Button(onClick = viewModel::runMicLoopbackTest, enabled = !micRunning) {
                            Text(if (micRunning) "Идёт тест..." else "Запись 3 с")
                        }
                    }
                    if (micRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        text = micStatus,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            micResult == null -> MaterialTheme.colorScheme.onSurfaceVariant
                            micResult!!.success -> LtpColors.EmeraldOk
                            else -> LtpColors.CrimsonAlert
                        }
                    )
                    micResult?.let { r ->
                        Text(
                            text = "Устройство: ${r.inputDeviceLabel} • Источник: ${r.sourceLabel} • Пик: ${r.peakDbfs.toInt()} дБFS • RMS: ${r.rmsDbfs.toInt()} дБFS",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 2. Self-Test Card (JNI + Models + Embedded WAV EN & TR -> ASR -> MT -> Piper TTS RU/EN/TR + KV-Cache)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Самотест офлайн-конвейера", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                        Button(onClick = viewModel::runSelfTest, enabled = !report.isRunning) {
                            Text(if (report.isRunning) "Тест..." else "Запустить")
                        }
                    }

                    if (report.isRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    Text(
                        text = report.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            !report.completed -> MaterialTheme.colorScheme.onSurfaceVariant
                            report.allPassed -> LtpColors.EmeraldOk
                            else -> LtpColors.AmberAccent
                        }
                    )

                    report.steps.forEach { step ->
                        val color = if (step.passed) LtpColors.EmeraldOk else LtpColors.CrimsonAlert
                        Surface(
                            color = color.copy(alpha = 0.10f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(step.title, style = MaterialTheme.typography.labelLarge, color = color)
                                    Text("${if (step.passed) "ОК" else "ОШИБКА"} • ${step.latencyMs} мс", style = MaterialTheme.typography.labelSmall, color = color)
                                }
                                Text(step.details, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
            }
        }

        // 3. Stage Latencies & Live Audio Metrics
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Задержки этапов (цель ≤ 2000 мс)", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                    Text("VAD: ${m.vadMs} мс • ASR: ${m.asrMs} мс • LID: ${m.lidMs} мс • MT: ${m.mtMs} мс • TTS: ${m.ttsMs} мс", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "ИТОГО: ${m.totalMs} мс  •  Микрофон: ${state.micLevelDbfs.toInt()} дБFS (${state.activeInputSourceLabel})",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (m.totalMs <= 2000L) LtpColors.EmeraldOk else LtpColors.AmberAccent
                    )
                    Text(
                        "RAM: ${m.ramUsedMb} МБ • Потоки: ${m.activeThreads} • T: ${"%.1f".format(m.temperatureC)}°C • ~${"%.1f".format(m.estimatedBatteryDrainPctPerHour)}%/ч",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 4. Hardware Profile & Thread Benchmark
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Профиль устройства", style = MaterialTheme.typography.titleMedium, color = LtpColors.CyanAccent)
                    Text("${p.manufacturer} ${p.model} • ${p.osSkinVersion}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "SoC: ${p.socHardware} • Ядер: ${p.totalCores} (произв.: ${p.performanceCores}) • RAM: ${p.totalRamMb} МБ • UNPROCESSED: ${if (p.unprocessedAudioSupported) "Да" else "Нет"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(onClick = viewModel::runDeviceBenchmark, modifier = Modifier.fillMaxWidth()) {
                        Text("Запустить бенчмарк потоков")
                    }
                    benchMsg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = LtpColors.EmeraldOk) }
                }
            }
        }

        // 5. Logs header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Журнал событий (без речи)", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = viewModel::clearLogs) { Text("Очистить") }
            }
        }

        items(logs.reversed().take(60), key = { "${it.timestamp}_${it.tag}_${it.message.hashCode()}" }) { rec ->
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
