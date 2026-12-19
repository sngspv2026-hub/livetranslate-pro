package com.livetranslate.pro.feature.onboarding

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.model.DeviceProfile
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.pipeline.DeviceHardwareProfiler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val profiler: DeviceHardwareProfiler,
    private val settingsStore: AppSettingsStore
) : ViewModel() {

    private val _profile = MutableStateFlow(profiler.detectHardwareProfile())
    val profile = _profile.asStateFlow()

    fun runInitialBenchmark() {
        viewModelScope.launch {
            _profile.value = profiler.runStartupBenchmarkAndSave()
        }
    }

    fun markCompleted() {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(onboardingCompleted = true) }
        }
    }
}

/**
 * First-run Setup Wizard specialized for Xiaomi / Redmi / POCO (HyperOS & MIUI) and Android 14/15:
 * Verifies every permission live and launches direct system Intents for Autostart, Battery Saver "No restrictions",
 * Doze exemption, Microphone, Notifications, and Bluetooth Connect.
 */
@Composable
fun OnboardingWizardScreen(
    onFinished: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        if (!profile.benchmarkCompleted) {
            viewModel.runInitialBenchmark()
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshTick++
    }

    val micGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val notifGranted = remember(refreshTick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val btGranted = remember(refreshTick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
    val batteryIgnored = remember(refreshTick) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    val missingSummary = buildList {
        if (!micGranted) add("Микрофон")
        if (!notifGranted) add("Уведомления")
        if (!btGranted) add("Bluetooth-гарнитура")
        if (!batteryIgnored) add("Исключение оптимизации батареи (Doze)")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Настройка фоновой работы", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Обнаружено устройство: ${profile.manufacturer} ${profile.model} (${profile.osSkinVersion}, ${profile.socHardware}, ${profile.totalRamMb} МБ RAM). Подобрано потоков CPU: ${profile.recommendedThreads}.",
            style = MaterialTheme.typography.bodyMedium,
            color = LtpColors.CyanAccent
        )

        // Step 1: Core Android Runtime Permissions
        WizardStepCard(
            title = "1. Микрофон, уведомления и Bluetooth",
            description = "Требуется для Android 14/15 Foreground Service (микрофон в фоне, панель управления в шторке и выбор гарнитуры).",
            isOk = micGranted && notifGranted && btGranted,
            actionText = "Выдать разрешения"
        ) {
            val perms = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            permLauncher.launch(perms.toTypedArray())
        }

        // Step 2: Doze Exemption
        WizardStepCard(
            title = "2. Исключение из оптимизации батареи (Doze)",
            description = "Запрещает Android усыплять аудиопоток и PARTIAL_WAKE_LOCK после выключения экрана.",
            isOk = batteryIgnored,
            actionText = "Отключить оптимизацию"
        ) {
            runCatching {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                context.startActivity(intent)
            }.onFailure {
                openAppDetails(context)
            }
            refreshTick++
        }

        // Step 3: Xiaomi / HyperOS / MIUI specific intents
        if (profile.isXiaomiFamily) {
            WizardStepCard(
                title = "3. Xiaomi / HyperOS: Автозапуск = ВКЛ",
                description = "Откройте экран «Автозапуск в фоне» и включите LiveTranslate Pro, чтобы HyperOS не убивала сервис через 10 минут.",
                isOk = false,
                actionText = "Открыть Автозапуск Xiaomi"
            ) {
                openXiaomiIntent(
                    context,
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                )
            }

            WizardStepCard(
                title = "4. Xiaomi / HyperOS: Контроль активности = «Нет ограничений»",
                description = "В настройках батареи приложения выберите «Нет ограничений» (No restrictions).",
                isOk = batteryIgnored,
                actionText = "Открыть Экономию заряда Xiaomi"
            ) {
                val intent = Intent().apply {
                    component = ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                    putExtra("package_name", context.packageName)
                    putExtra("package_label", "LiveTranslate Pro")
                }
                runCatching { context.startActivity(intent) }.onFailure { openAppDetails(context) }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("5. Закрепление в списке недавних (Замок 🔒)", style = MaterialTheme.typography.titleMedium, color = LtpColors.AmberAccent)
                    Text(
                        "Откройте экран «Недавние приложения» → удерживайте карточку LiveTranslate Pro → нажмите иконку замка 🔒. Это защитит сервис при очистке памяти кнопкой «×».",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        if (missingSummary.isNotEmpty()) {
            Text(
                "Ещё не выдано: ${missingSummary.joinToString(", ")}",
                style = MaterialTheme.typography.labelLarge,
                color = LtpColors.AmberAccent
            )
        } else {
            Text(
                "Все проверяемые разрешения выданы! Приложение готово к многочасовой работе при выключенном экране.",
                style = MaterialTheme.typography.labelLarge,
                color = LtpColors.EmeraldOk
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { refreshTick++ }, modifier = Modifier.weight(1f)) {
                Text("Проверить статус")
            }
            Button(
                onClick = {
                    viewModel.markCompleted()
                    onFinished()
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Перейти к переводу")
            }
        }
    }
}

@Composable
private fun WizardStepCard(
    title: String,
    description: String,
    isOk: Boolean,
    actionText: String,
    onAction: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = if (isOk) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (isOk) LtpColors.EmeraldOk else LtpColors.AmberAccent
                )
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
                Text(actionText)
            }
        }
    }
}

private fun openXiaomiIntent(context: Context, componentName: ComponentName) {
    runCatching {
        context.startActivity(Intent().setComponent(componentName))
    }.onFailure {
        openAppDetails(context)
    }
}

private fun openAppDetails(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        )
    }
}
