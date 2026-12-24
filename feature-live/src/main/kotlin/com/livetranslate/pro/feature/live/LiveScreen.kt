package com.livetranslate.pro.feature.live

import android.app.Activity
import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SpeakerPhone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.PipelinePhase
import com.livetranslate.pro.core.common.model.SubtitleSegment
import com.livetranslate.pro.core.common.model.SupportedLanguages
import com.livetranslate.pro.core.designsystem.LtpColors

/**
 * Main Instrument-Panel Screen:
 * - Zero-allocation Canvas waveform (stops collecting automatically when UI pauses/screen off via `collectAsStateWithLifecycle`)
 * - Glowing breathing round "Постоянный перевод" button (`graphicsLayer` scale, respects power-saving & OS reduced motion)
 * - Subtitle stream with search, ASR confidence color coding, and 1-tap "Add to Glossary"
 * - Top telemetry bar (Language, Output, Battery/Temp, Latency ms)
 * - Bottom control bar (Pause, Repeat, Independent Volume, Quick Glossary, OLED Black-Screen Dimmer)
 */
@Composable
fun LiveScreen(
    onStartServiceRequested: () -> Unit,
    onStopServiceRequested: () -> Unit,
    onOpenGlossary: () -> Unit,
    viewModel: LiveScreenViewModel = hiltViewModel()
) {
    // Lifecycle-aware collection: stops updating UI & animations automatically when screen turns off or app goes to background!
    val state by viewModel.pipelineState.collectAsStateWithLifecycle()
    val waveform by viewModel.waveformBars.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val systemAnimScale = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
    }
    val animationsEnabled = !settings.powerSavingMode && systemAnimScale > 0f

    var searchQuery by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var showVolumeDialog by remember { mutableStateOf(false) }
    var showLangMenu by remember { mutableStateOf(false) }
    var showTargetLangMenu by remember { mutableStateOf(false) }
    var showOutputMenu by remember { mutableStateOf(false) }
    var blackScreenDimmer by remember { mutableStateOf(false) }
    var dialogMode by remember { mutableStateOf(false) }
    var dialogUserLang by remember { mutableStateOf("ru") }
    var dialogPartnerLang by remember { mutableStateOf("tr") }
    var glossaryQuickAddTarget by remember { mutableStateOf<SubtitleSegment?>(null) }

    val filteredSubtitles by remember(state.subtitles, searchQuery) {
        derivedStateOf {
            if (searchQuery.isBlank()) state.subtitles
            else state.subtitles.filter {
                it.sourceText.contains(searchQuery, ignoreCase = true) ||
                    it.translatedText.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    // OLED Black-Screen power-saver dimmer (no DevicePolicyManager needed; physical Power button also keeps service alive)
    DisposableEffect(blackScreenDimmer) {
        val activity = context as? Activity
        val prevBrightness = activity?.window?.attributes?.screenBrightness ?: -1f
        if (blackScreenDimmer && activity != null) {
            val lp = activity.window.attributes
            lp.screenBrightness = 0.01f
            activity.window.attributes = lp
        }
        onDispose {
            if (activity != null) {
                val lp = activity.window.attributes
                lp.screenBrightness = prevBrightness
                activity.window.attributes = lp
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Mode Switcher: Continuous Live Mode vs 1-on-1 Split-Screen Conversation Mode
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = !dialogMode,
                    onClick = { dialogMode = false },
                    label = { Text("Постоянный", maxLines = 1) },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = dialogMode,
                    onClick = { dialogMode = true },
                    label = { Text("Диалог 1-на-1", maxLines = 1) },
                    modifier = Modifier.weight(1f)
                )
            }

            if (dialogMode) {
                SplitDialogView(
                    state = state,
                    userLang = dialogUserLang,
                    partnerLang = dialogPartnerLang,
                    availableLangs = viewModel.availableTargetLanguages(),
                    onUserLangChange = { dialogUserLang = it },
                    onPartnerLangChange = { dialogPartnerLang = it },
                    onSwap = {
                        val tmp = dialogUserLang
                        dialogUserLang = dialogPartnerLang
                        dialogPartnerLang = tmp
                    },
                    onSpeakTurn = { src, tgt ->
                        viewModel.setDialogDirection(src, tgt)
                        if (!state.isRunning) {
                            onStartServiceRequested()
                        }
                    },
                    onStop = onStopServiceRequested,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            } else {
            // 1. Top Instrument Telemetry Bar (Source -> Target + Audio Output)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    // Source Language Selector (Auto / EN / TR / RU)
                    Box {
                        FilterChip(
                            selected = true,
                            onClick = { showLangMenu = true },
                            label = {
                                val label = if (state.sourceLanguageSetting == "auto") {
                                    "Авто (${state.detectedLanguage.uppercase()})"
                                } else {
                                    state.sourceLanguageSetting.uppercase()
                                }
                                Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                        )
                        DropdownMenu(expanded = showLangMenu, onDismissRequest = { showLangMenu = false }) {
                            viewModel.availableSourceLanguages().forEach { code ->
                                DropdownMenuItem(
                                    text = { Text(SupportedLanguages.displayName(code, settings.uiLanguage)) },
                                    onClick = {
                                        viewModel.setSourceLanguage(code)
                                        showLangMenu = false
                                    }
                                )
                            }
                        }
                    }

                    Text("→", style = MaterialTheme.typography.labelLarge, color = LtpColors.CyanAccent)

                    // Target Language Selector (RU / EN / TR)
                    Box {
                        FilterChip(
                            selected = true,
                            onClick = { showTargetLangMenu = true },
                            label = {
                                Text(state.targetLanguage.uppercase(), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                        )
                        DropdownMenu(expanded = showTargetLangMenu, onDismissRequest = { showTargetLangMenu = false }) {
                            viewModel.availableTargetLanguages().forEach { code ->
                                DropdownMenuItem(
                                    text = { Text(SupportedLanguages.displayName(code, settings.uiLanguage)) },
                                    onClick = {
                                        viewModel.setTargetLanguage(code)
                                        showTargetLangMenu = false
                                    }
                                )
                            }
                        }
                    }
                }

                // Output Mode Chip
                Box {
                    FilterChip(
                        selected = state.audioDevice.headsetConnected,
                        onClick = { showOutputMenu = true },
                        leadingIcon = {
                            Icon(
                                imageVector = if (state.outputMode == AudioOutputMode.SPEAKER_ONLY) Icons.Default.SpeakerPhone else Icons.Default.Headphones,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = {
                            val txt = when (state.outputMode) {
                                AudioOutputMode.HEADSET_ONLY -> "Наушники"
                                AudioOutputMode.SPEAKER_ONLY -> "Динамик"
                                AudioOutputMode.HEADSET_AND_SPEAKER -> "Оба"
                            }
                            Text(txt, maxLines = 1)
                        }
                    )
                    DropdownMenu(expanded = showOutputMenu, onDismissRequest = { showOutputMenu = false }) {
                        DropdownMenuItem(text = { Text("Только наушники / Bluetooth") }, onClick = {
                            viewModel.setOutputMode(AudioOutputMode.HEADSET_ONLY); showOutputMenu = false
                        })
                        DropdownMenuItem(text = { Text("Динамик телефона (с анти-эхо)") }, onClick = {
                            viewModel.setOutputMode(AudioOutputMode.SPEAKER_ONLY); showOutputMenu = false
                        })
                        DropdownMenuItem(text = { Text("Оба (гарнитура + динамик)") }, onClick = {
                            viewModel.setOutputMode(AudioOutputMode.HEADSET_AND_SPEAKER); showOutputMenu = false
                        })
                    }
                }
            }

            // Telemetry Strip: Battery, Temp, Latency ms, Search toggle, Screen-Off Dimmer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TelemetryPill(Icons.Default.Speed, "${state.metrics.totalMs} мс", LtpColors.CyanAccent)
                    TelemetryPill(Icons.Default.BatteryStd, "${state.metrics.batteryPercent}%", LtpColors.EmeraldOk)
                    TelemetryPill(
                        Icons.Default.Thermostat,
                        "${"%.1f".format(state.metrics.temperatureC)}°C",
                        if (state.metrics.temperatureC >= 40f) LtpColors.AmberAccent else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showSearch = !showSearch }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.Search, contentDescription = "Поиск субтитров", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { blackScreenDimmer = true }, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Default.DarkMode,
                            contentDescription = "Выключить экран (OLED)",
                            tint = LtpColors.AmberAccent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (showSearch) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Поиск по субтитрам...") }
                )
            }

            // 2. Central Glowing Continuous Translation Button + Zero-Allocation Live Waveform
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BreathingPowerButton(
                        phase = state.phase,
                        isRunning = state.isRunning,
                        animationsEnabled = animationsEnabled,
                        onClick = {
                            if (state.isRunning) onStopServiceRequested() else onStartServiceRequested()
                        }
                    )

                    Text(
                        text = phaseLabelRu(state.phase),
                        style = MaterialTheme.typography.titleMedium,
                        color = when (state.phase) {
                            PipelinePhase.LISTENING -> LtpColors.CyanAccent
                            PipelinePhase.TRANSLATING -> LtpColors.AmberAccent
                            PipelinePhase.SPEAKING -> LtpColors.EmeraldOk
                            PipelinePhase.ERROR -> LtpColors.CrimsonAlert
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )

                    // Zero-allocation Canvas Waveform
                    ZeroAllocWaveformCanvas(
                        bars = waveform,
                        isActive = state.isRunning && !state.isPaused,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(32.dp)
                    )

                    // Live Mic Level (dBFS), VAD Indicator (Речь / Тишина), Audio Source & Input Device
                    val shortSrc = when (state.activeInputSourceLabel) {
                        "VOICE_RECOGNITION" -> "V.RECOG"
                        "VOICE_COMMUNICATION" -> "V.COMM"
                        "UNPROCESSED" -> "RAW"
                        else -> state.activeInputSourceLabel
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val vadColor = if (state.vadSpeechActive) LtpColors.EmeraldOk else MaterialTheme.colorScheme.onSurfaceVariant
                        Surface(
                            color = vadColor.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (state.vadSpeechActive) "VAD: Речь" else "VAD: Тишина",
                                style = MaterialTheme.typography.labelSmall,
                                color = vadColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                maxLines = 1
                            )
                        }
                        Text(
                            text = "${state.micLevelDbfs.toInt()} дБFS • $shortSrc",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = "Вход: ${state.audioDevice.activeInputDeviceLabel}  •  Выход: ${state.audioDevice.activeOutputSummary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (state.zeroMicLevelWarning && state.isRunning && !state.isPaused) {
                        Surface(
                            color = LtpColors.CrimsonAlert.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Внимание: уровень микрофона равен 0. Проверьте, не занят ли микрофон другим приложением, или переключите источник записи на MIC в Настройках.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = LtpColors.CrimsonAlert,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    if (!state.statusBanner.isNullOrBlank()) {
                        Text(
                            text = state.statusBanner!!,
                            style = MaterialTheme.typography.labelSmall,
                            color = LtpColors.AmberAccent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!state.errorMessage.isNullOrBlank()) {
                        Text(
                            text = state.errorMessage!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = LtpColors.CrimsonAlert
                        )
                    }
                    if (state.missingModelsWarning) {
                        TextButton(onClick = viewModel::restoreBundledModels) {
                            Text("Восстановить встроенные модели из APK", color = LtpColors.CyanAccent)
                        }
                    }
                }
            }

            // Live partial recognition banner
            if (state.livePartialSource.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "… ${state.livePartialSource}",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = LtpColors.CyanAccent
                    )
                }
            }

            // 3. Live Subtitle Feed (original small gray, translation large crisp white, confidence tinted)
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 6.dp)
            ) {
                if (filteredSubtitles.isEmpty()) {
                    item(key = "empty_placeholder") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Нажмите круглую кнопку выше для постоянного офлайн-перевода.\nПосле запуска можно выключить экран кнопкой питания или иконкой 🌙.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    items(items = filteredSubtitles, key = { it.id }) { seg ->
                        SubtitleCard(
                            segment = seg,
                            onAddToGlossary = { glossaryQuickAddTarget = seg }
                        )
                    }
                }
            }

            // 4. Bottom Instrument Control Bar
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = viewModel::togglePause, enabled = state.isRunning) {
                        Icon(
                            if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                            contentDescription = "Пауза / Продолжить"
                        )
                    }
                    IconButton(onClick = viewModel::repeatLastPhrase, enabled = state.lastFinalTranslation.isNotBlank()) {
                        Icon(Icons.Default.Replay, contentDescription = "Повторить последнюю фразу")
                    }
                    IconButton(onClick = { showVolumeDialog = true }) {
                        Icon(Icons.Default.VolumeUp, contentDescription = "Громкость перевода")
                    }
                    IconButton(onClick = onOpenGlossary) {
                        Icon(Icons.Default.Book, contentDescription = "Быстрый глоссарий")
                    }
                }
            }
            } // end else (!dialogMode)
        }

        // OLED Black-Screen Mode Overlay (dims brightness to 1% without Device Admin)
        if (blackScreenDimmer) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = { blackScreenDimmer = false })
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = if (state.isRunning) "ПЕРЕВОД РАБОТАЕТ В ФОНЕ" else "ЭКРАН ЗАТЕМНЁН",
                        color = Color(0xFF334155),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = "Двойное касание — вернуть экран.\nТакже можно нажать физическую кнопку питания — сервис продолжит работу.",
                        color = Color(0xFF475569),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 32.dp)
                    )
                }
            }
        }
    }

    // Independent Translation Volume Dialog
    if (showVolumeDialog) {
        AlertDialog(
            onDismissRequest = { showVolumeDialog = false },
            title = { Text("Громкость перевода (независимо от системы)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${(state.volumeGain * 100).toInt()}%")
                    Slider(
                        value = state.volumeGain,
                        onValueChange = viewModel::setVolumeGain,
                        valueRange = 0.1f..1.6f
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showVolumeDialog = false }) { Text("Готово") }
            }
        )
    }

    // 1-Tap Add Term to Glossary Dialog
    glossaryQuickAddTarget?.let { seg ->
        var src by remember(seg.id) { mutableStateOf(seg.sourceText) }
        var dst by remember(seg.id) { mutableStateOf(seg.translatedText) }
        AlertDialog(
            onDismissRequest = { glossaryQuickAddTarget = null },
            title = { Text("Добавить в глоссарий") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = src, onValueChange = { src = it }, label = { Text("Термин (${seg.sourceLanguage.uppercase()})") })
                    OutlinedTextField(value = dst, onValueChange = { dst = it }, label = { Text("Перевод (${seg.targetLanguage.uppercase()})") })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.quickAddToGlossary(src, dst, seg.sourceLanguage, seg.targetLanguage)
                    glossaryQuickAddTarget = null
                }) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { glossaryQuickAddTarget = null }) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun BreathingPowerButton(
    phase: PipelinePhase,
    isRunning: Boolean,
    animationsEnabled: Boolean,
    onClick: () -> Unit
) {
    val pulseScale = if (isRunning && animationsEnabled) {
        val infinite = rememberInfiniteTransition(label = "breath")
        val v by infinite.animateFloat(
            initialValue = 1.0f,
            targetValue = 1.07f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "scale"
        )
        v
    } else {
        1.0f
    }

    val ringColor = when (phase) {
        PipelinePhase.LISTENING -> LtpColors.CyanAccent
        PipelinePhase.TRANSLATING -> LtpColors.AmberAccent
        PipelinePhase.SPEAKING -> LtpColors.EmeraldOk
        PipelinePhase.PAUSED -> LtpColors.AmberAccent
        PipelinePhase.ERROR -> LtpColors.CrimsonAlert
        else -> MaterialTheme.colorScheme.outline
    }

    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(104.dp)) {
        // Outer soft glow ring animated strictly on GPU via graphicsLayer
        Box(
            modifier = Modifier
                .size(96.dp)
                .graphicsLayer {
                    scaleX = pulseScale
                    scaleY = pulseScale
                }
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(ringColor.copy(alpha = if (isRunning) 0.34f else 0.12f), Color.Transparent)
                    )
                )
        )
        Box(
            modifier = Modifier
                .size(80.dp)
                .clip(CircleShape)
                .background(if (isRunning) ringColor.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant)
                .border(width = 2.5.dp, color = ringColor, shape = CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = if (isRunning) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = if (isRunning) "Остановить перевод" else "Запустить постоянный перевод",
                    tint = ringColor,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = if (isRunning) "СТОП" else "СТАРТ",
                    style = MaterialTheme.typography.labelLarge,
                    color = ringColor
                )
            }
        }
    }
}

@Composable
private fun ZeroAllocWaveformCanvas(
    bars: FloatArray,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val activeColor = LtpColors.CyanAccent
    val idleColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)

    Canvas(modifier = modifier) {
        val count = bars.size.coerceAtLeast(1)
        val stepX = size.width / count
        val midY = size.height / 2f
        val barWidth = (stepX * 0.52f).coerceAtLeast(2f)

        for (i in 0 until count) {
            val amp = if (isActive) bars[i].coerceIn(0.06f, 1f) else 0.08f
            val halfH = (size.height * 0.44f) * amp
            val x = i * stepX + stepX / 2f
            drawLine(
                color = if (isActive && amp > 0.2f) activeColor else idleColor,
                start = Offset(x, midY - halfH),
                end = Offset(x, midY + halfH),
                strokeWidth = barWidth,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun SubtitleCard(
    segment: SubtitleSegment,
    onAddToGlossary: () -> Unit
) {
    val confTint = when {
        segment.asrConfidence >= 0.85f -> LtpColors.EmeraldOk
        segment.asrConfidence >= 0.65f -> LtpColors.CyanAccent
        else -> LtpColors.AmberAccent
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${segment.sourceLanguage.uppercase()} → ${segment.targetLanguage.uppercase()}  •  ${segment.latencyMs} мс  •  ASR ${(segment.asrConfidence * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = confTint
                )
                IconButton(onClick = onAddToGlossary, modifier = Modifier.size(26.dp)) {
                    Icon(
                        Icons.Default.AddCircleOutline,
                        contentDescription = "В глоссарий",
                        tint = LtpColors.AmberAccent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Text(
                text = segment.sourceText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = segment.translatedText,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (segment.appliedGlossaryTerms.isNotEmpty()) {
                Text(
                    text = "Глоссарий: ${segment.appliedGlossaryTerms.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = LtpColors.AmberAccent
                )
            }
        }
    }
}

@Composable
private fun TelemetryPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    tint: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}

private fun phaseLabelRu(phase: PipelinePhase): String = when (phase) {
    PipelinePhase.IDLE -> "Готов к постоянному переводу"
    PipelinePhase.EXTRACTING_MODELS -> "Распаковка встроенных офлайн-моделей..."
    PipelinePhase.WARMING_UP -> "Прогрев офлайн-моделей..."
    PipelinePhase.LISTENING -> "Слушаю речь..."
    PipelinePhase.TRANSLATING -> "Перевожу фразу..."
    PipelinePhase.SPEAKING -> "Озвучиваю перевод..."
    PipelinePhase.PAUSED -> "На паузе"
    PipelinePhase.ERROR -> "Требуется внимание"
}

/**
 * 1-on-1 Face-to-Face Split-Screen Conversation View:
 * - Top half is rotated 180 degrees via GPU `graphicsLayer` so the partner across the table reads right-side-up.
 * - Bottom half is normal orientation for the user.
 * - One tap switches active translation direction (`userLang -> partnerLang` or `partnerLang -> userLang`) and starts listening.
 */
@Composable
private fun SplitDialogView(
    state: com.livetranslate.pro.core.common.model.PipelineState,
    userLang: String,
    partnerLang: String,
    availableLangs: List<String>,
    onUserLangChange: (String) -> Unit,
    onPartnerLangChange: (String) -> Unit,
    onSwap: () -> Unit,
    onSpeakTurn: (source: String, target: String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestForPartner = state.subtitles.firstOrNull { it.targetLanguage.equals(partnerLang, ignoreCase = true) }
    val latestForUser = state.subtitles.firstOrNull { it.targetLanguage.equals(userLang, ignoreCase = true) }
    val partnerSpeaking = state.isRunning && !state.isPaused &&
        state.sourceLanguageSetting.equals(partnerLang, ignoreCase = true) &&
        state.targetLanguage.equals(userLang, ignoreCase = true)
    val userSpeaking = state.isRunning && !state.isPaused &&
        state.sourceLanguageSetting.equals(userLang, ignoreCase = true) &&
        state.targetLanguage.equals(partnerLang, ignoreCase = true)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // TOP HALF (Rotated 180 deg for Partner across the table)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .graphicsLayer { rotationZ = 180f },
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Собеседник (${partnerLang.uppercase()})",
                        style = MaterialTheme.typography.labelLarge,
                        color = LtpColors.AmberAccent
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        availableLangs.forEach { code ->
                            FilterChip(
                                selected = partnerLang == code,
                                onClick = { onPartnerLangChange(code) },
                                label = { Text(code.uppercase(), maxLines = 1) }
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = latestForPartner?.translatedText ?: "…",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (latestForPartner != null) {
                        Text(
                            text = latestForPartner.sourceText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Button(
                    onClick = { onSpeakTurn(partnerLang, userLang) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (partnerSpeaking) LtpColors.EmeraldOk else LtpColors.AmberAccent,
                        contentColor = Color.Black
                    )
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (partnerSpeaking) "Слушаю ${partnerLang.uppercase()} → ${userLang.uppercase()}..."
                        else "Говорить (${partnerLang.uppercase()} → ${userLang.uppercase()})"
                    )
                }
            }
        }

        // CENTER CONTROL STRIP (Swap + VAD/Latency + Stop)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${if (state.vadSpeechActive) "VAD: Речь" else "VAD: Тишина"} • ${state.metrics.totalMs} мс",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.vadSpeechActive) LtpColors.EmeraldOk else MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(onClick = onSwap, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.SwapHoriz, contentDescription = "Поменять языки", tint = LtpColors.CyanAccent)
                }
                TextButton(onClick = onStop, enabled = state.isRunning) {
                    Text("Стоп", color = if (state.isRunning) LtpColors.CrimsonAlert else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // BOTTOM HALF (Normal orientation for User)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Вы (${userLang.uppercase()})",
                        style = MaterialTheme.typography.labelLarge,
                        color = LtpColors.CyanAccent
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        availableLangs.forEach { code ->
                            FilterChip(
                                selected = userLang == code,
                                onClick = { onUserLangChange(code) },
                                label = { Text(code.uppercase(), maxLines = 1) }
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = latestForUser?.translatedText ?: "Нажмите кнопку ниже и говорите",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (latestForUser != null) {
                        Text(
                            text = latestForUser.sourceText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Button(
                    onClick = { onSpeakTurn(userLang, partnerLang) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (userSpeaking) LtpColors.EmeraldOk else LtpColors.CyanAccent,
                        contentColor = Color.Black
                    )
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (userSpeaking) "Слушаю ${userLang.uppercase()} → ${partnerLang.uppercase()}..."
                        else "Говорить (${userLang.uppercase()} → ${partnerLang.uppercase()})"
                    )
                }
            }
        }
    }
}
