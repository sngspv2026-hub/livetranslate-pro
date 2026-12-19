package com.livetranslate.pro.feature.packs

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    val catalogStatus = packManager.catalogStatus
    val settings = settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    private val _message = MutableStateFlow<String?>(null)
    val message = _message.asStateFlow()

    fun saveCatalogUrl(url: String) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(packCatalogUrl = url.trim()) }
            packManager.refreshRemoteCatalog()
        }
    }

    fun refreshCatalog() {
        viewModelScope.launch { packManager.refreshRemoteCatalog() }
    }

    fun downloadPack(packId: String) {
        viewModelScope.launch {
            val res = packManager.downloadAndInstallPack(packId)
            _message.value = res.fold(
                onSuccess = { "Пакет $packId успешно установлен и проверен по SHA-256" },
                onFailure = { it.message ?: "Ошибка установки пакета" }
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
                onFailure = { "Ошибка sideload: ${it.message}" }
            )
        }
    }

    fun downloadMlKitFallbackPacks() {
        viewModelScope.launch {
            _message.value = "Загрузка офлайн-базы перевода RU ↔ EN ↔ TR (ML Kit)..."
            val r1 = translator.ensureOnDevicePairReady("en", "ru")
            val r2 = translator.ensureOnDevicePairReady("tr", "ru")
            _message.value = if (r1.isSuccess && r2.isSuccess) {
                "Офлайн-модели перевода EN→RU и TR→RU готовы к работе без интернета!"
            } else {
                "Ошибка загрузки: ${r1.exceptionOrNull()?.message ?: r2.exceptionOrNull()?.message}"
            }
        }
    }
}

@Composable
fun PacksScreen(viewModel: PacksViewModel = hiltViewModel()) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val catalogStatus by viewModel.catalogStatus.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var urlInput by remember(settings.packCatalogUrl) { mutableStateOf(settings.packCatalogUrl) }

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
        Text("Языковые пакеты (офлайн)", style = MaterialTheme.typography.titleLarge)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(LanguagePackManager.HOSTING_GUIDE_RU, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("URL каталога пакетов (catalog.json)") }
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { viewModel.saveCatalogUrl(urlInput) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Text(" Обновить")
                    }
                    Button(onClick = { sideloadLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Text(" Из файла")
                    }
                }
                OutlinedButton(onClick = viewModel::downloadMlKitFallbackPacks, modifier = Modifier.fillMaxWidth()) {
                    Text("Скачать встроенный офлайн-перевод RU ↔ EN ↔ TR (ML Kit)")
                }
                Text(catalogStatus, style = MaterialTheme.typography.labelSmall, color = LtpColors.CyanAccent)
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = LtpColors.AmberAccent) }
            }
        }

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(packs, key = { it.manifest.packId }) { item ->
                val sizeMb = item.manifest.totalSizeBytes / (1024f * 1024f)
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.manifest.displayName, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${item.manifest.type} • ${item.manifest.language.uppercase()} • v${item.manifest.version} • ${"%.1f".format(sizeMb)} МБ • ${item.manifest.engine}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.status == PackStatus.INSTALLED) {
                                IconButton(onClick = { viewModel.deletePack(item.manifest.packId) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Удалить пакет", tint = LtpColors.CrimsonAlert)
                                }
                            } else {
                                IconButton(onClick = { viewModel.downloadPack(item.manifest.packId) }) {
                                    Icon(Icons.Default.Download, contentDescription = "Скачать пакет", tint = LtpColors.CyanAccent)
                                }
                            }
                        }

                        if (item.status == PackStatus.DOWNLOADING || item.status == PackStatus.VERIFYING) {
                            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
                        }
                        val statusColor = when (item.status) {
                            PackStatus.INSTALLED -> LtpColors.EmeraldOk
                            PackStatus.CORRUPTED, PackStatus.ERROR -> LtpColors.CrimsonAlert
                            PackStatus.UPDATE_AVAILABLE -> LtpColors.AmberAccent
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text("Статус: ${item.status}" + (item.errorMessage?.let { " — $it" } ?: ""), style = MaterialTheme.typography.labelSmall, color = statusColor)
                    }
                }
            }
        }
    }
}
