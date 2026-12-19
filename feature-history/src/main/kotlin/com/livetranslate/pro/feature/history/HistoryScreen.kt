package com.livetranslate.pro.feature.history

import android.content.Intent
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
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.livetranslate.pro.core.designsystem.LtpColors
import com.livetranslate.pro.core.glossary.GlossaryRepository
import com.livetranslate.pro.core.glossary.GlossaryTermEntity
import com.livetranslate.pro.core.pipeline.SessionExporter
import com.livetranslate.pro.core.pipeline.SessionHistoryDao
import com.livetranslate.pro.core.pipeline.SubtitleEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val dao: SessionHistoryDao,
    private val glossaryRepository: GlossaryRepository
) : ViewModel() {

    val subtitles = dao.observeAllSubtitles().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    fun clearAll() {
        viewModelScope.launch {
            dao.clearAllSubtitles()
            dao.clearAllSessions()
        }
    }

    fun addSubtitleToGlossary(item: SubtitleEntity) {
        viewModelScope.launch {
            glossaryRepository.addOrUpdateTerm(
                GlossaryTermEntity(
                    dictionaryId = "builtin_drilling",
                    domain = "drilling",
                    sourceLang = item.sourceLang,
                    targetLang = item.targetLang,
                    sourceTerm = item.sourceText,
                    targetTerm = item.translatedText,
                    priority = 20
                )
            )
        }
    }
}

@Composable
fun HistoryScreen(viewModel: HistoryViewModel = hiltViewModel()) {
    val allItems by viewModel.subtitles.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }

    val filtered by remember(allItems, query) {
        derivedStateOf {
            if (query.isBlank()) allItems
            else allItems.filter {
                it.sourceText.contains(query, ignoreCase = true) ||
                    it.translatedText.contains(query, ignoreCase = true)
            }
        }
    }

    fun shareExport(title: String, mime: String, payload: String) {
        if (payload.isBlank()) {
            feedback = "История пуста — нечего экспортировать"
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, payload)
        }
        context.startActivity(Intent.createChooser(intent, title))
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
            Text("История сессий (${filtered.size})", style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = viewModel::clearAll) {
                Icon(Icons.Default.Delete, contentDescription = "Очистить историю", tint = LtpColors.CrimsonAlert)
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Поиск по истории переводов...") }
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { shareExport("LiveTranslatePro.txt", "text/plain", SessionExporter.toTxt(filtered)) },
                modifier = Modifier.weight(1f)
            ) { Text("TXT") }
            OutlinedButton(
                onClick = { shareExport("LiveTranslatePro.srt", "text/plain", SessionExporter.toSrt(filtered)) },
                modifier = Modifier.weight(1f)
            ) { Text("SRT") }
            OutlinedButton(
                onClick = { shareExport("LiveTranslatePro.json", "application/json", SessionExporter.toJson(filtered)) },
                modifier = Modifier.weight(1f)
            ) { Text("JSON") }
        }

        feedback?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = LtpColors.AmberAccent) }

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { item ->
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
                                "${item.sourceLang.uppercase()} → ${item.targetLang.uppercase()} • ${item.latencyMs} мс",
                                style = MaterialTheme.typography.labelSmall,
                                color = LtpColors.CyanAccent
                            )
                            IconButton(onClick = {
                                viewModel.addSubtitleToGlossary(item)
                                feedback = "Добавлено в глоссарий: ${item.sourceText.take(24)}"
                            }) {
                                Icon(Icons.Default.AddCircleOutline, contentDescription = "В глоссарий", tint = LtpColors.AmberAccent)
                            }
                        }
                        Text(item.sourceText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(item.translatedText, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}
