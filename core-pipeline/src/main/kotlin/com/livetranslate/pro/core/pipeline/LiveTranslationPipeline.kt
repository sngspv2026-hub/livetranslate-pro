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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single authoritative owner of the LiveTranslate Pro parallel on-device pipeline:
 * `AudioRecord (16 kHz + Software AGC) → Silero VAD v5 → ASR (+LID) → Glossary+Marian MT → CatchUpQueue → Piper VITS TTS → AudioTrack`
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

    @Volatile
    private var latestSettings: AppSettings = AppSettings()

    private val catchUpQueue = CatchUpTtsQueue(maxCapacity = 6)
    private val segmentIdGen = AtomicLong(1L)
    private var activeSessionId: Long = 0L

    private var pipelineSupervisorJob: Job? = null
    private var ttsSignalChannel: Channel<Unit>? = null
    private var vadSegmenter: SileroVadSegmenter? = null

    init {
        scope.launch {
            audioRouter.deviceSnapshot.collect { snap ->
                _state.update { it.copy(audioDevice = snap) }
            }
        }
        scope.launch {
            settingsStore.settingsFlow.collect { s ->
                latestSettings = s
                logger.allowSpeechLogging = s.logSpeechContent
                audioRouter.setMicDevicePreference(s.micDevicePreference)
                _state.update {
                    it.copy(
                        sourceLanguageSetting = s.sourceLanguage,
                        targetLanguage = s.targetLanguage,
                        volumeGain = s.translationVolume,
                        outputMode = s.outputMode,
                        activeInputSourceLabel = s.inputSourceMode.name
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
                latestSettings = settings
                echoGuard.forceReset()
                thermalGovernor.markSessionStarted()

                // 0. Ensure bundled models are unpacked & verified before warming up
                if (packManager.areCoreModelsMissingOrCorrupted()) {
                    _state.update {
                        it.copy(
                            isRunning = true,
                            phase = PipelinePhase.EXTRACTING_MODELS,
                            statusBanner = "Распаковка встроенных офлайн-моделей..."
                        )
                    }
                    packManager.unpackBundledAssetsIfNeeded()
                }

                if (packManager.areCoreModelsMissingOrCorrupted()) {
                    _state.update {
                        it.copy(
                            isRunning = false,
                            phase = PipelinePhase.ERROR,
                            missingModelsWarning = true,
                            errorMessage = "Отсутствуют или повреждены обязательные офлайн-модели. Нажмите «Восстановить из встроенных»."
                        )
                    }
                    return@launch
                }

                val health = thermalGovernor.sampleHealth(settings.threadCount, settings.batteryThrottlePercent)
                _state.update {
                    it.copy(
                        isRunning = true,
                        isPaused = false,
                        phase = PipelinePhase.WARMING_UP,
                        missingModelsWarning = false,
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

                audioSessionController.requestSessionFocus(duckOtherAudio = settings.duckOtherAudio)
                audioRouter.applyOutputMode(settings.outputMode)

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

                val asrWarm = recognizer.warmUp(health.effectiveThreads, settings.enableNnapi)
                val mtWarm = translator.warmUp(health.effectiveThreads, settings.enableNnapi)
                val ttsWarm = synthesizer.warmUp(health.effectiveThreads.coerceAtMost(3))
                logger.i("Pipeline", "Models warmed up: ASR=${asrWarm}ms, MT=${mtWarm}ms, TTS=${ttsWarm}ms")

                val segmenter = SileroVadSegmenter(
                    sampleRate = 16000,
                    threshold = settings.vadSensitivity,
                    minSilenceDurationMs = settings.vadSilencePauseMs,
                    minSpeechDurationMs = 180
                )
                val vadPackDir = packManager.findInstalledPackDir("vad", PackComponentType.VAD)
                val sileroFile = vadPackDir?.let { dir -> dir.listFiles()?.firstOrNull { it.name.endsWith(".onnx") } }
                if (sileroFile != null) {
                    val loaded = segmenter.loadSileroModel(sileroFile, numThreads = 1)
                    logger.i("Pipeline", "Silero VAD v5 loaded=$loaded (${sileroFile.name})")
                }
                vadSegmenter = segmenter

                val vadToAsrChannel = Channel<VadSpeechChunk>(capacity = 16)
                val ttsWakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)
                ttsSignalChannel = ttsWakeChannel
                catchUpQueue.clear()

                val engineLabel = "${recognizer.activeEngineName} • ${translator.activeEngineName}"
                val speakerWarn = if (audioRouter.isSpeakerInvolved(settings.outputMode)) {
                    "Динамик телефона: анти-эхо активно (для полного дуплекса подключите наушники)"
                } else null

                _state.update {
                    it.copy(
                        phase = PipelinePhase.LISTENING,
                        activeEngineSummary = engineLabel,
                        statusBanner = speakerWarn
                    )
                }

                // Stage 1: Capture + AGC + Silero VAD + Live Mic Telemetry
                val captureJob = launch(Dispatchers.IO) {
                    var lastTelemetryUiMs = 0L
                    audioInput.captureStream(
                        sourceMode = settings.inputSourceMode,
                        micPreferenceProvider = { latestSettings.micDevicePreference },
                        manualGainProvider = { latestSettings.micSensitivityGain },
                        agcEnabledProvider = { latestSettings.autoGainControl }
                    ).collect { frame ->
                        if (_state.value.isPaused) return@collect

                        val curSettings = latestSettings
                        val speakerInvolved = audioRouter.isSpeakerInvolved(curSettings.outputMode)
                        val gated = echoGuard.shouldGateMicrophone(isSpeakerInvolved = speakerInvolved)

                        val nowMs = frame.timestampMs
                        if (nowMs - lastTelemetryUiMs >= 120L) {
                            lastTelemetryUiMs = nowMs
                            _state.update {
                                it.copy(
                                    micLevelDbfs = frame.dbfs,
                                    vadSpeechActive = !gated && segmenter.isSpeechActive,
                                    activeInputSourceLabel = frame.activeSourceLabel,
                                    zeroMicLevelWarning = frame.zeroLevelWarning,
                                    audioDevice = it.audioDevice.copy(activeInputDeviceLabel = frame.activeInputDeviceLabel)
                                )
                            }
                        }

                        if (gated) return@collect

                        // Live partial streaming for explicit EN/RU Zipformer
                        val partial = recognizer.feedStreamingFrame(frame.pcmFloat, curSettings.sourceLanguage)
                        if (partial != null && partial.text.isNotBlank()) {
                            _state.update {
                                it.copy(
                                    livePartialSource = partial.text,
                                    detectedLanguage = partial.detectedLanguage
                                )
                            }
                        }

                        val chunks = segmenter.acceptFrame(frame.pcmFloat)
                        if (chunks.isNotEmpty()) {
                            // Reset live streaming preview synchronously ONLY when VAD cuts a phrase (never mid-next-phrase!)
                            recognizer.resetStream()
                            for (chunk in chunks) {
                                vadToAsrChannel.trySend(chunk)
                            }
                        }
                    }
                }

                // Stage 2: Parallel ASR + LID + Glossary + Marian ONNX MT
                val asrMtJob = launch(Dispatchers.Default) {
                    for (chunk in vadToAsrChannel) {
                        if (_state.value.isPaused) continue
                        val curSettings = latestSettings
                        _state.update { it.copy(phase = PipelinePhase.TRANSLATING) }

                        val asrRes = recognizer.recognizeSegment(
                            samples = chunk.samples,
                            sampleRate = chunk.sampleRate,
                            languageHint = curSettings.sourceLanguage,
                            qualityMode = curSettings.qualityMode
                        )

                        if (asrRes.errorMessage != null && asrRes.text.isBlank()) {
                            _state.update {
                                it.copy(
                                    phase = PipelinePhase.LISTENING,
                                    errorMessage = asrRes.errorMessage,
                                    metrics = it.metrics.copy(vadMs = chunk.vadProcessingMs, asrMs = asrRes.asrLatencyMs)
                                )
                            }
                            continue
                        }

                        if (asrRes.text.isBlank()) {
                            _state.update { it.copy(phase = PipelinePhase.LISTENING) }
                            continue
                        }

                        // If speaker spoke Russian and target is Russian & user enabled skipWhenSourceIsRussian
                        if (curSettings.skipWhenSourceIsRussian &&
                            asrRes.detectedLanguage.equals("ru", ignoreCase = true) &&
                            curSettings.targetLanguage.equals("ru", ignoreCase = true)
                        ) {
                            val seg = SubtitleSegment(
                                id = segmentIdGen.getAndIncrement(),
                                sessionId = activeSessionId,
                                timestampMs = System.currentTimeMillis(),
                                sourceLanguage = "ru",
                                targetLanguage = "ru",
                                sourceText = asrRes.text,
                                translatedText = asrRes.text,
                                asrConfidence = asrRes.confidence,
                                isFinal = true,
                                latencyMs = chunk.vadProcessingMs + asrRes.asrLatencyMs
                            )
                            _state.update { cur ->
                                cur.copy(
                                    phase = PipelinePhase.LISTENING,
                                    detectedLanguage = "ru",
                                    livePartialSource = "",
                                    statusBanner = "Распознана русская речь (цель RU). Говорите на EN/TR или смените цель на EN/TR сверху.",
                                    subtitles = (listOf(seg) + cur.subtitles).take(120),
                                    metrics = cur.metrics.copy(vadMs = chunk.vadProcessingMs, asrMs = asrRes.asrLatencyMs, totalMs = seg.latencyMs)
                                )
                            }
                            continue
                        }

                        val clauses = splitBySentencePunctuation(asrRes.text)
                        for (clause in clauses) {
                            val mtRes = translator.translate(
                                text = clause,
                                sourceLang = asrRes.detectedLanguage,
                                targetLang = curSettings.targetLanguage,
                                enabledGlossaryDomains = curSettings.enabledGlossaryDomains,
                                qualityMode = curSettings.qualityMode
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

                            if (curSettings.keepHistory && activeSessionId > 0L) {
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
                    }
                }

                // Stage 3: Parallel Piper VITS TTS Playback with Catch-Up Queue
                val ttsJob = launch(Dispatchers.IO) {
                    for (signal in ttsWakeChannel) {
                        while (isActive) {
                            if (_state.value.isPaused) break
                            val curSettings = latestSettings
                            val task = catchUpQueue.dequeueNext(
                                policy = curSettings.catchUpPolicy,
                                thresholdMs = curSettings.catchUpThresholdMs,
                                baseSpeed = curSettings.ttsSpeed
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
                                voiceId = curSettings.ttsVoiceId,
                                speed = task.effectiveSpeed,
                                pitch = curSettings.ttsPitch,
                                volumeGain = curSettings.translationVolume,
                                outputMode = curSettings.outputMode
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

                // Stage 4: Periodic Thermal, Battery & RAM Monitor
                val healthJob = launch(Dispatchers.IO) {
                    while (isActive) {
                        val s = latestSettings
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
                logger.e("Pipeline", "Pipeline error", t)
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
                vadSpeechActive = false,
                micLevelDbfs = -60f,
                zeroMicLevelWarning = false,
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
        echoGuard.forceReset()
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
            val s = latestSettings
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
        scope.launch { settingsStore.updateSettings { it.copy(translationVolume = clamped) } }
    }

    fun setOutputMode(mode: AudioOutputMode) {
        scope.launch {
            settingsStore.updateSettings { it.copy(outputMode = mode) }
            audioRouter.applyOutputMode(mode)
        }
    }

    fun setSourceLanguage(langCode: String) {
        scope.launch { settingsStore.updateSettings { it.copy(sourceLanguage = langCode) } }
    }

    fun setTargetLanguage(langCode: String) {
        scope.launch { settingsStore.updateSettings { it.copy(targetLanguage = langCode) } }
    }

    suspend fun restoreBundledModels() {
        _state.update { it.copy(errorMessage = null, statusBanner = "Восстановление встроенных моделей...") }
        val res = packManager.unpackBundledAssetsIfNeeded(forceRestore = true)
        _state.update {
            it.copy(
                missingModelsWarning = packManager.areCoreModelsMissingOrCorrupted(),
                statusBanner = res.fold(
                    onSuccess = { c -> "Встроенные модели восстановлены ($c пакетов)" },
                    onFailure = { e -> "Ошибка восстановления: ${e.message}" }
                )
            )
        }
    }

    suspend fun translateAndSpeakManualPhrase(text: String, sourceLang: String = "auto"): SubtitleSegment? {
        val s = latestSettings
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
        echoGuard.forceReset()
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
