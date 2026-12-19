package com.livetranslate.pro.feature.glossary

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.glossary.GlossaryRepository
import com.livetranslate.pro.core.glossary.GlossaryTermEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class GlossaryViewModel @Inject constructor(
    private val repo: GlossaryRepository,
    private val settingsStore: AppSettingsStore
) : ViewModel() {

    val dictionaries = repo.dictionaries.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val terms = repo.allTerms.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val settings = settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.livetranslate.pro.core.common.model.AppSettings())

    init {
        viewModelScope.launch { repo.ensureSeeded() }
    }

    fun toggleDomain(domain: String) {
        viewModelScope.launch {
            settingsStore.updateSettings { s ->
                val next = s.enabledGlossaryDomains.toMutableSet()
                if (!next.add(domain)) next.remove(domain)
                s.copy(enabledGlossaryDomains = next)
            }
        }
    }

    fun toggleDictionary(id: String, enabled: Boolean) {
        viewModelScope.launch { repo.setDictionaryEnabled(id, enabled) }
    }

    fun saveTerm(term: GlossaryTermEntity) {
        viewModelScope.launch { repo.addOrUpdateTerm(term) }
    }

    fun deleteTerm(id: Long) {
        viewModelScope.launch { repo.deleteTerm(id) }
    }

    fun exportCsv(): String = repo.processor.exportCsv(terms.value)
    fun exportJson(): String = repo.processor.exportJson(terms.value)

    fun importFileText(raw: String, onDone: (Int) -> Unit) {
        viewModelScope.launch {
            val count = if (raw.trimStart().startsWith("[")) {
                repo.importJson(raw)
            } else {
                repo.importCsv(raw)
            }
            onDone(count)
        }
    }
}

@Composable
fun GlossaryScreen(viewModel: GlossaryViewModel = hiltViewModel()) {
    val terms by viewModel.terms.collectAsStateWithLifecycle()
    val dicts by viewModel.dictionaries.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var selectedDomain by remember { mutableStateOf("all") }
    var search by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            }.onSuccess { text ->
                viewModel.importFileText(text) { count ->
                    statusMsg = "Импортировано терминов: $count"
                }
            }.onFailure {
                statusMsg = "Ошибка чтения файла: ${it.message}"
            }
        }
    }

    val domains = listOf(
        "all" to "Все",
        "drilling" to "Бурение",
        "oil_gas" to "Нефтегаз",
        "mechanical" to "Механика",
        "electrical" to "Электрика",
        "it" to "IT"
    )

    val filteredTerms by remember(terms, selectedDomain, search) {
        derivedStateOf {
            terms.filter { t ->
                (selectedDomain == "all" || t.domain == selectedDomain) &&
                    (search.isBlank() || t.sourceTerm.contains(search, true) || t.targetTerm.contains(search, true))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Технический глоссарий (${filteredTerms.size})", style = MaterialTheme.typography.titleLarge)
            Button(onClick = { showAddDialog = true }) {
                Icon(Icons.Default.Add, contentDescription = null)
                Text(" Термин")
            }
        }

        // Domain filter + toggle strip
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            domains.forEach { (id, label) ->
                FilterChip(
                    selected = selectedDomain == id,
                    onClick = { selectedDomain = id },
                    label = { Text(label) }
                )
            }
        }

        // Import / Export CSV & JSON
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { importLauncher.launch(arrayOf("text/*", "application/json", "*/*")) },
                modifier = Modifier.weight(1f)
            ) { Text("Импорт CSV/JSON") }
            OutlinedButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_TEXT, viewModel.exportCsv())
                    }
                    context.startActivity(Intent.createChooser(intent, "Экспорт CSV"))
                },
                modifier = Modifier.weight(1f)
            ) { Text("Экспорт CSV") }
            OutlinedButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_TEXT, viewModel.exportJson())
                    }
                    context.startActivity(Intent.createChooser(intent, "Экспорт JSON"))
                },
                modifier = Modifier.weight(1f)
            ) { Text("JSON") }
        }

        statusMsg?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = LtpColors.EmeraldOk) }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Поиск термина (Aho-Corasick)...") }
        )

        // Active Dictionaries Toggles
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            dicts.forEach { d ->
                FilterChip(
                    selected = d.enabled && d.domain in settings.enabledGlossaryDomains,
                    onClick = {
                        viewModel.toggleDictionary(d.id, !d.enabled)
                        viewModel.toggleDomain(d.domain)
                    },
                    label = { Text(d.name) }
                )
            }
        }

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filteredTerms, key = { it.id }) { term ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${term.sourceTerm}  →  ${term.targetTerm}", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${term.domain} • ${term.sourceLang.uppercase()}→${term.targetLang.uppercase()} • приор. ${term.priority}" +
                                    (if (term.caseSensitive) " • регистр" else "") +
                                    (if (term.matchInflections) " • склонения" else ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = LtpColors.CyanAccent
                            )
                        }
                        IconButton(onClick = { viewModel.deleteTerm(term.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Удалить", tint = LtpColors.CrimsonAlert)
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var src by remember { mutableStateOf("") }
        var dst by remember { mutableStateOf("") }
        var domain by remember { mutableStateOf("drilling") }
        var srcLang by remember { mutableStateOf("en") }
        var priority by remember { mutableStateOf("20") }
        var caseSens by remember { mutableStateOf(false) }
        var inflections by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Новый технический термин") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(value = src, onValueChange = { src = it }, label = { Text("Исходный термин") }, singleLine = true)
                    OutlinedTextField(value = dst, onValueChange = { dst = it }, label = { Text("Утверждённый перевод") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = srcLang, onValueChange = { srcLang = it }, label = { Text("Язык (en/tr)") }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(value = domain, onValueChange = { domain = it }, label = { Text("Домен") }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(value = priority, onValueChange = { priority = it }, label = { Text("Приор.") }, modifier = Modifier.weight(0.8f), singleLine = true)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = caseSens, onCheckedChange = { caseSens = it })
                        Text("Учитывать регистр", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = inflections, onCheckedChange = { inflections = it })
                        Text("Учитывать склонения/множ. число", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (src.isNotBlank() && dst.isNotBlank()) {
                        viewModel.saveTerm(
                            GlossaryTermEntity(
                                dictionaryId = "builtin_$domain",
                                domain = domain.trim().ifBlank { "drilling" },
                                sourceLang = srcLang.trim().lowercase().ifBlank { "en" },
                                targetLang = "ru",
                                sourceTerm = src.trim(),
                                targetTerm = dst.trim(),
                                priority = priority.toIntOrNull() ?: 20,
                                caseSensitive = caseSens,
                                matchInflections = inflections
                            )
                        )
                        showAddDialog = false
                    }
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("Отмена") } }
        )
    }
}
