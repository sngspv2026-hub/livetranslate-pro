package com.livetranslate.pro.core.pipeline

import com.livetranslate.pro.core.asr.Recognizer
import com.livetranslate.pro.core.audio.AudioInput
import com.livetranslate.pro.core.audio.AudioRouter
import com.livetranslate.pro.core.audio.AudioSessionController
import com.livetranslate.pro.core.audio.EchoGuardController
import com.livetranslate.pro.core.audio.SileroVadSegmenter
import com.livetranslate.pro.core.audio.VadSpeechChunk
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AppSettings
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.PipelinePhase
import com.livetranslate.pro.core.common.model.PipelineState
import com.livetranslate.pro.core.common.model.StageMetrics
import com.livetranslate.pro.core.common.model.SubtitleSegment
import com.livetranslate.pro.core.mt.Translator
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackComponentType
import com.livetranslate.pro.core.tts.Synthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single authoritative owner of the LiveTranslate Pro parallel on-device pipeline:
 * `AudioRecord (16 kHz) → Silero VAD → ASR (+LID) → Glossary+MT → CatchUpQueue → TTS → AudioTrack`
 *
 * Lifecycle is driven exclusively by `LiveTranslateService` (Foreground Service) so closing UI,
 * rotating, or turning off the screen never interrupts capture, translation, or audio output.
 */
@Singleton
class LiveTranslationPipeline @Inject constructor(
    private val audioInput: AudioInput,
    private val audioRouter: AudioRouter,
    private val audioSessionController: AudioSessionController,
    private val echoGuard: EchoGuardController,
    private val recognizer: Recognizer,
    private val translator: Translator,
    private val synthesizer: Synthesizer,
    private val packManager: LanguagePackManager,
    private val settingsStore: AppSettingsStore,
    private val hardwareProfiler: DeviceHardwareProfiler,
    private val thermalGovernor: ThermalBatteryGovernor,
    private val historyDao: SessionHistoryDao,
    private val logger: AppLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(PipelineState())
    val state: StateFlow<PipelineState> = _state.asStateFlow()

    val waveformBars: StateFlow<FloatArray> = audioInput.waveformBars

    private val catchUpQueue = CatchUpTtsQueue(maxCapacity = 6)
    private val segmentIdGen = AtomicLong(1L)
    private var activeSessionId: Long = 0L

    private var pipelineSupervisorJob: Job? = null
    private var ttsSignalChannel: Channel<Unit>? = null
    private var vadSegmenter: SileroVadSegmenter? = null

    init {
        // Observe audio device changes, settings, and phone-call/audio-focus interruptions continuously
        scope.launch {
            audioRouter.deviceSnapshot.collect { snap ->
                _state.update { it.copy(audioDevice = snap) }
            }
        }
        scope.launch {
            settingsStore.settingsFlow.collect { s ->
                logger.allowSpeechLogging = s.logSpeechContent
                _state.update {
                    it.copy(
                        sourceLanguageSetting = s.sourceLanguage,
                        targetLanguage = s.targetLanguage,
                        volumeGain = s.translationVolume,
                        outputMode = s.outputMode
                    )
                }
            }
        }
        scope.launch {
            settingsStore.deviceProfileFlow.collect { profile ->
                val resolved = if (profile.model.isBlank()) hardwareProfiler.detectHardwareProfile() else profile
                _state.update { it.copy(deviceProfile = resolved) }
            }
        }
        scope.launch {
            audioSessionController.interruptions.collect { intr ->
                if (!_state.value.isRunning) return@collect
                if (intr.shouldSuspendPipeline && !_state.value.isPaused) {
                    logger.i("Pipeline", "Auto-pausing due to phone call or audio focus loss")
                    setPausedInternal(true, banner = "Пауза (звонок / аудиофокус)")
                } else if (!intr.shouldSuspendPipeline && _state.value.statusBanner == "Пауза (звонок / аудиофокус)") {
                    logger.i("Pipeline", "Auto-resuming after call / focus regain")
                    setPausedInternal(false, banner = null)
                }
            }
        }
    }

    fun startPipeline() {
        if (_state.value.isRunning) return
        pipelineSupervisorJob?.cancel()

        pipelineSupervisorJob = scope.launch {
            try {
                val settings = settingsStore.settingsFlow.first()
                thermalGovernor.markSessionStarted()
                val health = thermalGovernor.sampleHealth(settings.threadCount, settings.batteryThrottlePercent)

                _state.update {
                    it.copy(
                        isRunning = true,
                        isPaused = false,
                        phase = PipelinePhase.WARMING_UP,
                        errorMessage = null,
                        statusBanner = "Прогрев офлайн-моделей...",
                        metrics = it.metrics.copy(
                            activeThreads = health.effectiveThreads,
                            batteryPercent = health.batteryPercent,
                            temperatureC = health.temperatureC,
                            thermalLevel = health.thermalLevel,
                            ramUsedMb = health.ramUsedMb,
                            estimatedBatteryDrainPctPerHour = health.estimatedDrainPctPerHour
                        )
                    )
                }

                // Request audio focus & apply selected output routing
                audioSessionController.requestSessionFocus(duckOtherAudio = settings.duckOtherAudio)
                audioRouter.applyOutputMode(settings.outputMode)

                // Create Room session if history retention is enabled
                activeSessionId = if (settings.keepHistory) {
                    val title = "Сессия ${SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())}"
                    historyDao.insertSession(
                        SessionEntity(
                            startedAtMs = System.currentTimeMillis(),
                            title = title,
                            sourceLanguage = settings.sourceLanguage,
                            targetLanguage = settings.targetLanguage
                        )
                    )
                } else 0L

                // Warm up ASR, MT, TTS on active thread count (1 empty inference eliminates cold-start lag)
                val asrWarm = recognizer.warmUp(health.effectiveThreads, settings.enableNnapi)
                val mtWarm = translator.warmUp(health.effectiveThreads, settings.enableNnapi)
                val ttsWarm = synthesizer.warmUp(health.effectiveThreads.coerceAtMost(3))
                logger.i("Pipeline", "Models warmed up: ASR=${asrWarm}ms, MT=${mtWarm}ms, TTS=${ttsWarm}ms")

                // Initialize Silero VAD (or energy/ZCR fallback if silero_vad.onnx pack not yet installed)
                val segmenter = SileroVadSegmenter(
                    sampleRate = 16000,
                    threshold = settings.vadSensitivity,
                    minSilenceDurationMs = settings.vadSilencePauseMs
                )
                val vadPackDir = packManager.findInstalledPackDir("vad", PackComponentType.VAD)
                val sileroFile = vadPackDir?.let { dir ->
                    dir.listFiles()?.firstOrNull { it.name.endsWith(".onnx") }
                }
                if (sileroFile != null) {
                    segmenter.loadSileroModel(sileroFile, numThreads = 1)
                }
                vadSegmenter = segmenter

                val vadToAsrChannel = Channel<VadSpeechChunk>(capacity = 4)
                val ttsWakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)
                ttsSignalChannel = ttsWakeChannel
                catchUpQueue.clear()

                val engineLabel = "${recognizer.activeEngineName} • ${translator.activeEngineName}"
                val speakerWarn = if (audioRouter.isSpeakerInvolved(settings.outputMode)) {
                    "Вывод в динамик: эхоподавление активно (рекомендуются наушники)"
                } else null

                _state.update {
                    it.copy(
                        phase = PipelinePhase.LISTENING,
                        activeEngineSummary = engineLabel,
                        statusBanner = speakerWarn
                    )
                }

                // Stage 1: Capture + Silero VAD + Streaming Partial ASR
                val captureJob = launch(Dispatchers.IO) {
                    audioInput.captureStream(settings.inputSourceMode).collect { frame ->
                        if (_state.value.isPaused) return@collect

                        val latestSettings = settingsStore.settingsFlow.first()
                        val speakerInvolved = audioRouter.isSpeakerInvolved(latestSettings.outputMode)
                        if (echoGuard.shouldGateMicrophone(isSpeakerInvolved = speakerInvolved)) {
                            return@collect
                        }

                        // Real-time streaming partial update for EN/RU Zipformer
                        val partial = recognizer.feedStreamingFrame(frame.pcmFloat, latestSettings.sourceLanguage)
                        if (partial != null && partial.text.isNotBlank()) {
                            _state.update {
                                it.copy(
                                    livePartialSource = partial.text,
                                    detectedLanguage = partial.detectedLanguage
                                )
                            }
                        }

                        // VAD segmentation (300–500 ms pause)
                        val chunks = segmenter.acceptFrame(frame.pcmFloat)
                        for (chunk in chunks) {
                            vadToAsrChannel.trySend(chunk)
                        }
                    }
                }

                // Stage 2: Parallel ASR + LID + Glossary + MT -> Enqueue into CatchUp TTS Queue
                val asrMtJob = launch(Dispatchers.Default) {
                    for (chunk in vadToAsrChannel) {
                        if (_state.value.isPaused) continue
                        val latestSettings = settingsStore.settingsFlow.first()
                        _state.update { it.copy(phase = PipelinePhase.TRANSLATING) }

                        val asrRes = recognizer.recognizeSegment(
                            samples = chunk.samples,
                            sampleRate = chunk.sampleRate,
                            languageHint = latestSettings.sourceLanguage,
                            qualityMode = latestSettings.qualityMode
                        )

                        if (asrRes.errorMessage != null && asrRes.text.isBlank()) {
                            _state.update {
                                it.copy(
                                    phase = PipelinePhase.LISTENING,
                                    statusBanner = asrRes.errorMessage,
                                    metrics = it.metrics.copy(vadMs = chunk.vadProcessingMs, asrMs = asrRes.asrLatencyMs)
                                )
                            }
                            continue
                        }

                        if (asrRes.text.isBlank()) {
                            _state.update { it.copy(phase = PipelinePhase.LISTENING) }
                            continue
                        }

                        // Split multi-sentence utterances by punctuation so first phrase starts speaking sooner
                        val clauses = splitBySentencePunctuation(asrRes.text)
                        for (clause in clauses) {
                            val mtRes = translator.translate(
                                text = clause,
                                sourceLang = asrRes.detectedLanguage,
                                targetLang = latestSettings.targetLanguage,
                                enabledGlossaryDomains = latestSettings.enabledGlossaryDomains,
                                qualityMode = latestSettings.qualityMode
                            )

                            if (mtRes.errorMessage != null && mtRes.translatedText.isBlank()) {
                                _state.update {
                                    it.copy(
                                        phase = PipelinePhase.LISTENING,
                                        errorMessage = mtRes.errorMessage
                                    )
                                }
                                continue
                            }

                            val totalBeforeTts = chunk.vadProcessingMs + asrRes.asrLatencyMs + asrRes.lidLatencyMs + mtRes.latencyMs
                            val segId = segmentIdGen.getAndIncrement()
                            val now = System.currentTimeMillis()
                            val seg = SubtitleSegment(
                                id = segId,
                                sessionId = activeSessionId,
                                timestampMs = now,
                                sourceLanguage = mtRes.resolvedSourceLang,
                                targetLanguage = mtRes.targetLang,
                                sourceText = clause,
                                translatedText = mtRes.translatedText,
                                asrConfidence = asrRes.confidence,
                                isFinal = true,
                                appliedGlossaryTerms = mtRes.appliedGlossaryTerms,
                                latencyMs = totalBeforeTts
                            )

                            logger.speechDebug(
                                "Pipeline",
                                "Phrase #$segId ${seg.sourceLanguage}->${seg.targetLanguage} VAD=${chunk.vadProcessingMs}ms ASR=${asrRes.asrLatencyMs}ms MT=${mtRes.latencyMs}ms",
                                "${seg.sourceText} => ${seg.translatedText}"
                            )

                            if (latestSettings.keepHistory && activeSessionId > 0L) {
                                historyDao.insertSubtitle(
                                    SubtitleEntity(
                                        sessionId = activeSessionId,
                                        timestampMs = now,
                                        sourceLang = seg.sourceLanguage,
                                        targetLang = seg.targetLanguage,
                                        sourceText = seg.sourceText,
                                        translatedText = seg.translatedText,
                                        asrConfidence = seg.asrConfidence,
                                        latencyMs = totalBeforeTts,
                                        appliedTerms = seg.appliedGlossaryTerms.joinToString("; ")
                                    )
                                )
                            }

                            catchUpQueue.enqueue(
                                QueuedTtsPhrase(
                                    id = segId,
                                    text = seg.translatedText,
                                    language = seg.targetLanguage,
                                    createdAtMs = now
                                )
                            )
                            ttsWakeChannel.trySend(Unit)

                            _state.update { cur ->
                                cur.copy(
                                    detectedLanguage = mtRes.resolvedSourceLang,
                                    livePartialSource = "",
                                    livePartialTranslation = "",
                                    lastFinalTranslation = seg.translatedText,
                                    subtitles = (listOf(seg) + cur.subtitles).take(120),
                                    errorMessage = null,
                                    metrics = cur.metrics.copy(
                                        vadMs = chunk.vadProcessingMs,
                                        asrMs = asrRes.asrLatencyMs,
                                        lidMs = asrRes.lidLatencyMs,
                                        mtMs = mtRes.latencyMs,
                                        totalMs = totalBeforeTts + cur.metrics.ttsMs,
                                        queuedTtsPhrases = catchUpQueue.size(),
                                        droppedStalePhrases = catchUpQueue.totalDropped
                                    )
                                )
                            }
                        }
                        recognizer.resetStream()
                    }
                }

                // Stage 3: Parallel TTS Playback with Catch-Up Queue (>3s skip or TTS speedup)
                val ttsJob = launch(Dispatchers.IO) {
                    for (signal in ttsWakeChannel) {
                        while (isActive) {
                            if (_state.value.isPaused) break
                            val latestSettings = settingsStore.settingsFlow.first()
                            val task = catchUpQueue.dequeueNext(
                                policy = latestSettings.catchUpPolicy,
                                thresholdMs = latestSettings.catchUpThresholdMs,
                                baseSpeed = latestSettings.ttsSpeed
                            ) ?: break

                            _state.update {
                                it.copy(
                                    phase = PipelinePhase.SPEAKING,
                                    metrics = it.metrics.copy(
                                        queuedTtsPhrases = catchUpQueue.size(),
                                        droppedStalePhrases = catchUpQueue.totalDropped
                                    )
                                )
                            }

                            val ttsRes = synthesizer.speak(
                                text = task.phrase.text,
                                language = task.phrase.language,
                                voiceId = latestSettings.ttsVoiceId,
                                speed = task.effectiveSpeed,
                                pitch = latestSettings.ttsPitch,
                                volumeGain = latestSettings.translationVolume,
                                outputMode = latestSettings.outputMode
                            )

                            _state.update { cur ->
                                cur.copy(
                                    phase = if (cur.isPaused) PipelinePhase.PAUSED else PipelinePhase.LISTENING,
                                    metrics = cur.metrics.copy(
                                        ttsMs = ttsRes.synthesisMs,
                                        totalMs = cur.metrics.vadMs + cur.metrics.asrMs + cur.metrics.mtMs + ttsRes.synthesisMs,
                                        queuedTtsPhrases = catchUpQueue.size(),
                                        droppedStalePhrases = catchUpQueue.totalDropped
                                    )
                                )
                            }
                        }
                    }
                }

                // Stage 4: Periodic Thermal, Battery & RAM Telemetry Monitor (every 5 seconds)
                val healthJob = launch(Dispatchers.IO) {
                    while (isActive) {
                        val s = settingsStore.settingsFlow.first()
                        val snap = thermalGovernor.sampleHealth(s.threadCount, s.batteryThrottlePercent)
                        _state.update { cur ->
                            cur.copy(
                                metrics = cur.metrics.copy(
                                    activeThreads = snap.effectiveThreads,
                                    batteryPercent = snap.batteryPercent,
                                    temperatureC = snap.temperatureC,
                                    thermalLevel = snap.thermalLevel,
                                    ramUsedMb = snap.ramUsedMb,
                                    estimatedBatteryDrainPctPerHour = snap.estimatedDrainPctPerHour
                                )
                            )
                        }
                        delay(5_000L)
                    }
                }

                captureJob.join()
                asrMtJob.cancel()
                ttsJob.cancel()
                healthJob.cancel()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e("Pipeline", "Pipeline encountered error", t)
                _state.update {
                    it.copy(
                        phase = PipelinePhase.ERROR,
                        isRunning = false,
                        errorMessage = t.message ?: "Ошибка аудиоконвейера"
                    )
                }
            } finally {
                cleanupPipelineResources()
            }
        }
    }

    fun stopPipeline() {
        pipelineSupervisorJob?.cancel()
        pipelineSupervisorJob = null
        cleanupPipelineResources()
        _state.update {
            it.copy(
                phase = PipelinePhase.IDLE,
                isRunning = false,
                isPaused = false,
                livePartialSource = "",
                livePartialTranslation = "",
                statusBanner = null
            )
        }
    }

    fun togglePause() {
        if (!_state.value.isRunning) return
        val nextPaused = !_state.value.isPaused
        setPausedInternal(nextPaused, banner = if (nextPaused) "На паузе" else null)
    }

    private fun setPausedInternal(paused: Boolean, banner: String?) {
        if (paused) {
            synthesizer.stop()
            vadSegmenter?.reset()
        }
        _state.update {
            it.copy(
                isPaused = paused,
                phase = if (paused) PipelinePhase.PAUSED else PipelinePhase.LISTENING,
                statusBanner = banner
            )
        }
    }

    fun repeatLastPhrase() {
        val last = _state.value.lastFinalTranslation
        if (last.isBlank()) return
        scope.launch {
            val s = settingsStore.settingsFlow.first()
            synthesizer.speak(
                text = last,
                language = s.targetLanguage,
                voiceId = s.ttsVoiceId,
                speed = s.ttsSpeed,
                pitch = s.ttsPitch,
                volumeGain = s.translationVolume,
                outputMode = s.outputMode
            )
        }
    }

    fun setVolumeGain(gain: Float) {
        val clamped = gain.coerceIn(0f, 1.8f)
        scope.launch {
            settingsStore.updateSettings { it.copy(translationVolume = clamped) }
        }
    }

    fun setOutputMode(mode: AudioOutputMode) {
        scope.launch {
            settingsStore.updateSettings { it.copy(outputMode = mode) }
            audioRouter.applyOutputMode(mode)
        }
    }

    fun setSourceLanguage(langCode: String) {
        scope.launch {
            settingsStore.updateSettings { it.copy(sourceLanguage = langCode) }
        }
    }

    /**
     * Allows running an offline MT + Glossary + TTS end-to-end phrase check from Diagnostics or Quick Test.
     */
    suspend fun translateAndSpeakManualPhrase(text: String, sourceLang: String = "auto"): SubtitleSegment? {
        val s = settingsStore.settingsFlow.first()
        val mtRes = translator.translate(
            text = text,
            sourceLang = sourceLang,
            targetLang = s.targetLanguage,
            enabledGlossaryDomains = s.enabledGlossaryDomains,
            qualityMode = s.qualityMode
        )
        if (mtRes.errorMessage != null && mtRes.translatedText.isBlank()) {
            _state.update { it.copy(errorMessage = mtRes.errorMessage) }
            return null
        }
        val seg = SubtitleSegment(
            id = segmentIdGen.getAndIncrement(),
            sessionId = activeSessionId,
            timestampMs = System.currentTimeMillis(),
            sourceLanguage = mtRes.resolvedSourceLang,
            targetLanguage = mtRes.targetLang,
            sourceText = text,
            translatedText = mtRes.translatedText,
            asrConfidence = 1.0f,
            isFinal = true,
            appliedGlossaryTerms = mtRes.appliedGlossaryTerms,
            latencyMs = mtRes.latencyMs
        )
        _state.update { cur ->
            cur.copy(
                lastFinalTranslation = seg.translatedText,
                subtitles = (listOf(seg) + cur.subtitles).take(120),
                errorMessage = null,
                metrics = cur.metrics.copy(mtMs = mtRes.latencyMs, totalMs = mtRes.latencyMs)
            )
        }
        val ttsRes = synthesizer.speak(
            text = seg.translatedText,
            language = seg.targetLanguage,
            voiceId = s.ttsVoiceId,
            speed = s.ttsSpeed,
            pitch = s.ttsPitch,
            volumeGain = s.translationVolume,
            outputMode = s.outputMode
        )
        _state.update { cur ->
            cur.copy(metrics = cur.metrics.copy(ttsMs = ttsRes.synthesisMs, totalMs = mtRes.latencyMs + ttsRes.synthesisMs))
        }
        return seg
    }

    private fun cleanupPipelineResources() {
        audioInput.stop()
        synthesizer.stop()
        vadSegmenter?.release()
        vadSegmenter = null
        catchUpQueue.clear()
        ttsSignalChannel?.close()
        ttsSignalChannel = null
        audioSessionController.abandonSessionFocus()
        audioRouter.releaseRouting()
    }

    private fun splitBySentencePunctuation(text: String): List<String> {
        val parts = text.split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return if (parts.isEmpty()) listOf(text.trim()) else parts
    }
}
