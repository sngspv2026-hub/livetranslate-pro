package com.livetranslate.pro

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.common.model.UiThemeMode
import com.livetranslate.pro.core.designsystem.LiveTranslateProTheme
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.pipeline.SelfTestRunner
import com.livetranslate.pro.feature.diagnostics.DiagnosticsScreen
import com.livetranslate.pro.feature.glossary.GlossaryScreen
import com.livetranslate.pro.feature.history.HistoryScreen
import com.livetranslate.pro.feature.live.LiveScreen
import com.livetranslate.pro.feature.onboarding.OnboardingWizardScreen
import com.livetranslate.pro.feature.packs.PacksScreen
import com.livetranslate.pro.feature.settings.SettingsScreen
import com.livetranslate.pro.service.LiveTranslateService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var settingsStore: AppSettingsStore
    @Inject lateinit var packManager: LanguagePackManager
    @Inject lateinit var selfTestRunner: SelfTestRunner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle(initialValue = AppSettings())
            val extraction by packManager.extractionState.collectAsStateWithLifecycle()

            // First-launch automatic offline extraction from APK assets/models/ + SHA-256 verification + auto Self-Test
            LaunchedEffect(Unit) {
                packManager.unpackBundledAssetsIfNeeded()
                if (!settings.initialSelfTestDone) {
                    selfTestRunner.runFullSelfTest()
                }
            }

            val darkTheme = when (settings.uiThemeMode) {
                UiThemeMode.DARK -> true
                UiThemeMode.LIGHT -> false
                UiThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            LiveTranslateProTheme(darkTheme = darkTheme) {
                if (extraction.inProgress) {
                    Scaffold { inner ->
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(inner)
                                .padding(28.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Подготовка офлайн-моделей", style = MaterialTheme.typography.headlineMedium, color = LtpColors.CyanAccent)
                            Text(
                                text = extraction.currentPackLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 10.dp, bottom = 14.dp)
                            )
                            LinearProgressIndicator(
                                progress = { extraction.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "${(extraction.progress * 100).toInt()}% • Проверка SHA-256 (интернет не требуется)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                } else {
                    LiveTranslateProRoot(
                        onboardingCompleted = settings.onboardingCompleted,
                        onStartForegroundService = { startLiveTranslateForegroundService() },
                        onStopForegroundService = { stopLiveTranslateForegroundService() }
                    )
                }
            }
        }
    }

    private fun startLiveTranslateForegroundService() {
        val intent = Intent(this, LiveTranslateService::class.java).apply {
            action = LiveTranslateService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopLiveTranslateForegroundService() {
        val intent = Intent(this, LiveTranslateService::class.java).apply {
            action = LiveTranslateService.ACTION_STOP
        }
        startService(intent)
    }
}

@Composable
private fun LiveTranslateProRoot(
    onboardingCompleted: Boolean,
    onStartForegroundService: () -> Unit,
    onStopForegroundService: () -> Unit
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val fontScale = LocalDensity.current.fontScale
    var showWizardOverride by remember { mutableStateOf(false) }

    val startPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            onStartForegroundService()
        }
    }

    fun requestPermissionsAndStartService() {
        val missing = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (missing.isEmpty()) {
            onStartForegroundService()
        } else {
            startPermLauncher.launch(missing.toTypedArray())
        }
    }

    if (!onboardingCompleted || showWizardOverride) {
        Scaffold { inner ->
            Box(modifier = Modifier.fillMaxSize().padding(inner)) {
                OnboardingWizardScreen(onFinished = { showWizardOverride = false })
            }
        }
        return
    }

    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: "live"

    // Short 1-line labels guaranteed never to wrap letters on 360dp screens or large system fonts
    val tabs = listOf(
        Triple("live", "Перевод", Icons.Default.Mic),
        Triple("history", "История", Icons.Default.History),
        Triple("glossary", "Термины", Icons.Default.Book),
        Triple("packs", "Пакеты", Icons.Default.CloudDownload),
        Triple("settings", "Настройки", Icons.Default.Settings)
    )

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEach { (route, label, icon) ->
                    NavigationBarItem(
                        selected = currentRoute == route,
                        alwaysShowLabel = fontScale <= 1.15f,
                        onClick = {
                            navController.navigate(route) {
                                popUpTo("live") { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(icon, contentDescription = label) },
                        label = {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "live",
            modifier = Modifier.padding(padding)
        ) {
            composable("live") {
                LiveScreen(
                    onStartServiceRequested = ::requestPermissionsAndStartService,
                    onStopServiceRequested = onStopForegroundService,
                    onOpenGlossary = { navController.navigate("glossary") }
                )
            }
            composable("history") { HistoryScreen() }
            composable("glossary") { GlossaryScreen() }
            composable("packs") { PacksScreen() }
            composable("settings") {
                SettingsScreen(
                    onOpenXiaomiWizard = { showWizardOverride = true },
                    onOpenDiagnostics = { navController.navigate("diagnostics") }
                )
            }
            composable("diagnostics") { DiagnosticsScreen() }
        }
    }
}
