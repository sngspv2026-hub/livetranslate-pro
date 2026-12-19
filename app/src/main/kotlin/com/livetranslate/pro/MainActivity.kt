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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle(initialValue = AppSettings())
            val darkTheme = when (settings.uiThemeMode) {
                UiThemeMode.DARK -> true
                UiThemeMode.LIGHT -> false
                UiThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            LiveTranslateProTheme(darkTheme = darkTheme) {
                LiveTranslateProRoot(
                    onboardingCompleted = settings.onboardingCompleted,
                    onStartForegroundService = { startLiveTranslateForegroundService() },
                    onStopForegroundService = { stopLiveTranslateForegroundService() }
                )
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

    val tabs = listOf(
        Triple("live", "Перевод", Icons.Default.Mic),
        Triple("history", "История", Icons.Default.History),
        Triple("glossary", "Глоссарий", Icons.Default.Book),
        Triple("packs", "Пакеты", Icons.Default.CloudDownload),
        Triple("settings", "Настройки", Icons.Default.Settings)
    )

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEach { (route, label, icon) ->
                    NavigationBarItem(
                        selected = currentRoute == route,
                        onClick = {
                            navController.navigate(route) {
                                popUpTo("live") { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) }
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
