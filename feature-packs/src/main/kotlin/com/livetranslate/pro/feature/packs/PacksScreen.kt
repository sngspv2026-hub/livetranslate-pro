package com.livetranslate.pro.feature.packs

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.mt.Translator
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.InputStream
import javax.inject.Inject

@HiltViewModel
class PacksViewModel @Inject constructor(
    private val packManager: LanguagePackManager,
    private val translator: Translator,
    private val settingsStore: AppSettingsStore
) : ViewModel() {

    val packs = packManager.packs
    val extractionState = packManager.extractionState
    val catalogStatus = packManager.catalogStatus
    val settings = settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()

    fun restoreBundledModels() {
        viewModelScope.launch {
            _message.value = "Восстановление встроенных моделей из APK..."
            val res = packManager.unpackBundledAssetsIfNeeded(forceRestore = true)
            _message.value = res.fold(
                onSuccess = { count -> "Восстановлено и проверено по SHA-256: $count пакетов" },
                onFailure = { err -> "Ошибка восстановления: ${err.message}" }
            )
        }
    }

    fun saveCatalogUrl(url: String) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(packCatalogUrl = url.trim()) }
            packManager.refreshRemoteCatalog()
        }
    }

    fun downloadPack(packId: String) {
        viewModelScope.launch {
            val res = packManager.downloadAndInstallPack(packId)
            _message.value = res.fold(
                onSuccess = { "Пакет $packId готов к работе офлайн" },
                onFailure = { it.message ?: "Не удалось установить пакет" }
            )
        }
    }

    fun deletePack(packId: String) {
        viewModelScope.launch {
            packManager.deletePack(packId)
            _message.value = "Пакет $packId удалён"
        }
    }

    fun sideloadFromStream(stream: InputStream) {
        viewModelScope.launch {
            val res = stream.use { packManager.installFromLocalZip(it) }
            _message.value = res.fold(
                onSuccess = { "Локальный пакет установлен в ${it.name}" },
                onFailure = { "Ошибка установки из файла: ${it.message}" }
            )
        }
    }

    fun downloadOptionalMlKit() {
        viewModelScope.launch {
            _message.value = "Загрузка дополнительного резерва ML Kit (необязательно)..."
            val r1 = translator.ensureOnDevicePairReady("en", "ru")
            val r2 = translator.ensureOnDevicePairReady("tr", "ru")
            _message.value = if (r1.isSuccess && r2.isSuccess) {
                "Дополнительный резерв ML Kit (RU/EN/TR) загружен."
            } else {
                "ML Kit не загружен (не требуется для работы встроенного Marian OPUS-MT)."
            }
        }
    }
}

@Composable
fun PacksScreen(viewModel: PacksViewModel = hiltViewModel()) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val extraction by viewModel.extractionState.collectAsStateWithLifecycle()
    val catalogStatus by viewModel.catalogStatus.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var urlInput by remember(settings.packCatalogUrl) { mutableStateOf(settings.packCatalogUrl) }
    var showHowItWorks by remember { mutableStateOf(false) }

    val sideloadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()?.let { stream ->
                viewModel.sideloadFromStream(stream)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Языковые пакеты", style = MaterialTheme.typography.titleLarge)

        if (extraction.inProgress) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(extraction.currentPackLabel, style = MaterialTheme.typography.bodyMedium, color = LtpColors.CyanAccent)
                    LinearProgressIndicator(progress = { extraction.progress }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // Primary offline actions
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = viewModel::restoreBundledModels,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Восстановить", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = { sideloadLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Из файла", maxLines = 1, softWrap = false)
            }
        }

        // Collapsible "Как это работает" + optional server URL & optional ML Kit
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showHowItWorks = !showHowItWorks },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Как это работает и сервер каталога", style = MaterialTheme.typography.titleMedium)
                    Icon(
                        imageVector = if (showHowItWorks) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null
                    )
                }

                Text(
                    text = catalogStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (showHowItWorks) {
                    Text(
                        text = LanguagePackManager.HOW_IT_WORKS_RU,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Необязательно: https://.../catalog.json") },
                        label = { Text("URL каталога (пусто = офлайн)") }
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.saveCatalogUrl(urlInput) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Проверить URL", maxLines = 1)
                        }
                        OutlinedButton(onClick = viewModel::downloadOptionalMlKit, modifier = Modifier.weight(1f)) {
                            Text("Резерв ML Kit", maxLines = 1)
                        }
                    }
                }

                message?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = LtpColors.CyanAccent)
                }
            }
        }

        // Clean, non-clipped Pack Cards
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(packs, key = { it.manifest.packId }) { item ->
                val sizeMb = item.manifest.totalSizeBytes / (1024f * 1024f)
                val (chipLabel, chipColor) = when (item.status) {
                    PackStatus.INSTALLED_BUNDLED -> "Установлен (встроен)" to LtpColors.EmeraldOk
                    PackStatus.INSTALLED -> "Установлен" to LtpColors.EmeraldOk
                    PackStatus.DOWNLOADING -> "Скачивается" to LtpColors.CyanAccent
                    PackStatus.VERIFYING -> "Проверка SHA-256" to LtpColors.CyanAccent
                    PackStatus.UPDATE_AVAILABLE -> "Доступно обновление" to LtpColors.AmberAccent
                    PackStatus.CORRUPTED -> "Повреждён" to LtpColors.CrimsonAlert
                    PackStatus.ERROR -> "Ошибка" to LtpColors.CrimsonAlert
                    PackStatus.NOT_INSTALLED -> "Не установлен" to MaterialTheme.colorScheme.onSurfaceVariant
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.manifest.displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${item.manifest.type} • ${item.manifest.language.uppercase()} • ${"%.1f".format(sizeMb)} МБ • v${item.manifest.version}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            if (item.isReady) {
                                IconButton(onClick = { viewModel.deletePack(item.manifest.packId) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Удалить", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            } else {
                                IconButton(onClick = { viewModel.downloadPack(item.manifest.packId) }) {
                                    Icon(Icons.Default.Download, contentDescription = "Установить", tint = LtpColors.CyanAccent)
                                }
                            }
                        }

                        if (item.status == PackStatus.DOWNLOADING || item.status == PackStatus.VERIFYING) {
                            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
                        }

                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(
                                color = chipColor.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = chipLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = chipColor,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    maxLines = 1
                                )
                            }
                            if (!item.errorMessage.isNullOrBlank()) {
                                Text(
                                    text = item.errorMessage!!,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LtpColors.CrimsonAlert,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
