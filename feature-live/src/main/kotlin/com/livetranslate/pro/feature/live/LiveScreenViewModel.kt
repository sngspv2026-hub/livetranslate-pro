package com.livetranslate.pro.feature.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.PipelineState
import com.livetranslate.pro.core.glossary.GlossaryRepository
import com.livetranslate.pro.core.glossary.GlossaryTermEntity
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.pipeline.LiveTranslationPipeline
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Thin UI ViewModel: strictly subscribes to `LiveTranslationPipeline.state` (owned by `LiveTranslateService`).
 * Closing or rotating the UI never affects the background translation pipeline!
 */
@HiltViewModel
class LiveScreenViewModel @Inject constructor(
    private val pipeline: LiveTranslationPipeline,
    private val settingsStore: AppSettingsStore,
    private val glossaryRepository: GlossaryRepository,
    private val packManager: LanguagePackManager
) : ViewModel() {

    val pipelineState: StateFlow<PipelineState> = pipeline.state
    val waveformBars: StateFlow<FloatArray> = pipeline.waveformBars

    val settings: StateFlow<AppSettings> = settingsStore.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppSettings()
    )

    fun availableSourceLanguages(): List<String> =
        listOf("auto") + packManager.getInstalledLanguages()

    fun availableTargetLanguages(): List<String> =
        packManager.getInstalledLanguages()

    fun setSourceLanguage(code: String) = pipeline.setSourceLanguage(code)
    fun setTargetLanguage(code: String) = pipeline.setTargetLanguage(code)
    fun setDialogDirection(sourceLang: String, targetLang: String) {
        pipeline.setSourceLanguage(sourceLang)
        pipeline.setTargetLanguage(targetLang)
        if (pipeline.state.value.isRunning && pipeline.state.value.isPaused) {
            pipeline.togglePause()
        }
    }
    fun setOutputMode(mode: AudioOutputMode) = pipeline.setOutputMode(mode)
    fun setVolumeGain(gain: Float) = pipeline.setVolumeGain(gain)
    fun togglePause() = pipeline.togglePause()
    fun repeatLastPhrase() = pipeline.repeatLastPhrase()
    fun restoreBundledModels() {
        viewModelScope.launch { pipeline.restoreBundledModels() }
    }

    fun quickAddToGlossary(sourceTerm: String, targetTerm: String, sourceLang: String, targetLang: String) {
        if (sourceTerm.isBlank() || targetTerm.isBlank()) return
        viewModelScope.launch {
            glossaryRepository.addOrUpdateTerm(
                GlossaryTermEntity(
                    dictionaryId = "builtin_drilling",
                    domain = "drilling",
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    sourceTerm = sourceTerm.trim(),
                    targetTerm = targetTerm.trim(),
                    priority = 25
                )
            )
        }
    }
}
