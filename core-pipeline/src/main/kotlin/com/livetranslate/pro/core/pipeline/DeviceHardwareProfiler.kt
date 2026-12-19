package com.livetranslate.pro.core.pipeline

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.livetranslate.pro.core.asr.Recognizer
import com.livetranslate.pro.core.audio.AudioRouter
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.DeviceProfile
import com.livetranslate.pro.core.mt.Translator
import com.livetranslate.pro.core.tts.Synthesizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Inspects SoC, CPU big/little core topology, RAM, Android & Xiaomi HyperOS/MIUI version,
 * and benchmarks on-device thread counts (typically 3–4 threads on performance cores) + NNAPI stability.
 */
@Singleton
class DeviceHardwareProfiler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: AppSettingsStore,
    private val audioRouter: AudioRouter,
    private val recognizer: Recognizer,
    private val translator: Translator,
    private val synthesizer: Synthesizer,
    private val logger: AppLogger
) {
    fun detectHardwareProfile(): DeviceProfile {
        val totalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val perfCores = detectPerformanceCoreCount(totalCores)
        val ramMb = readTotalRamMb()
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            Build.HARDWARE
        }
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val isXiaomi = manufacturer.equals("Xiaomi", ignoreCase = true) ||
            manufacturer.equals("Redmi", ignoreCase = true) ||
            manufacturer.equals("POCO", ignoreCase = true)

        val hyperOs = readSystemProperty("ro.mi.os.version.name")
        val miuiVer = readSystemProperty("ro.miui.ui.version.name")
        val skinVersion = when {
            hyperOs.isNotBlank() -> "HyperOS $hyperOs"
            miuiVer.isNotBlank() -> "MIUI $miuiVer"
            else -> "Android ${Build.VERSION.RELEASE}"
        }

        // Optimal ARM mid-range rule: match performance cores (typically 3–4 threads) to avoid cache thrashing on LITTLE cores
        val recThreads = perfCores.coerceIn(2, 4)

        return DeviceProfile(
            manufacturer = manufacturer,
            model = Build.MODEL.orEmpty(),
            socHardware = soc,
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            sdkInt = Build.VERSION.SDK_INT,
            osSkinVersion = skinVersion,
            isXiaomiFamily = isXiaomi,
            totalCores = totalCores,
            performanceCores = perfCores,
            totalRamMb = ramMb,
            recommendedThreads = recThreads,
            useNnapi = false,
            unprocessedAudioSupported = audioRouter.isUnprocessedSupported()
        )
    }

    /**
     * Runs first-launch / on-demand model benchmark across candidate thread counts (3 vs 4 threads)
     * and persists the fastest stable configuration into `AppSettingsStore`.
     */
    suspend fun runStartupBenchmarkAndSave(): DeviceProfile = withContext(Dispatchers.IO) {
        val base = detectHardwareProfile()
        val candidateThreads = listOf(base.recommendedThreads, 4, 3).distinct().filter { it <= base.totalCores }

        var bestThreads = base.recommendedThreads
        var bestTotalMs = Long.MAX_VALUE
        var bestAsrMs = 0L
        var bestMtMs = 0L
        var bestTtsMs = 0L

        for (threads in candidateThreads.take(2)) {
            val asrMs = recognizer.warmUp(numThreads = threads, useNnapi = false)
            val mtMs = translator.warmUp(numThreads = threads, useNnapi = false)
            val ttsMs = synthesizer.warmUp(numThreads = threads.coerceAtMost(3))
            val total = asrMs + mtMs + ttsMs
            if (total < bestTotalMs) {
                bestTotalMs = total
                bestThreads = threads
                bestAsrMs = asrMs
                bestMtMs = mtMs
                bestTtsMs = ttsMs
            }
        }

        // NNAPI stays OFF by default on mid-range Dimensity/Snapdragon unless explicitly verified stable & faster
        val completed = base.copy(
            recommendedThreads = bestThreads,
            useNnapi = false,
            benchmarkCompleted = true,
            benchmarkAsrMs = bestAsrMs,
            benchmarkMtMs = bestMtMs,
            benchmarkTtsMs = bestTtsMs
        )
        settingsStore.saveDeviceProfile(completed)
        val currentSettings = settingsStore.settingsFlow.first()
        if (!currentSettings.onboardingCompleted) {
            settingsStore.updateSettings {
                it.copy(threadCount = bestThreads, enableNnapi = false)
            }
        }
        logger.i(
            "DeviceProfiler",
            "Benchmark saved: ${completed.manufacturer} ${completed.model} (${completed.socHardware}, ${completed.osSkinVersion}, ${completed.totalRamMb}MB) -> optimalThreads=$bestThreads (ASR=${bestAsrMs}ms, MT=${bestMtMs}ms, TTS=${bestTtsMs}ms)"
        )
        completed
    }

    private fun detectPerformanceCoreCount(totalCores: Int): Int {
        val freqs = (0 until totalCores).mapNotNull { cpuIdx ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpuIdx/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrNull()
        }
        if (freqs.isEmpty()) return minOf(4, totalCores)
        val maxFreq = freqs.maxOrNull() ?: return minOf(4, totalCores)
        val bigCores = freqs.count { it >= (maxFreq * 0.80).toLong() }
        return if (bigCores in 2..4) bigCores else minOf(4, totalCores)
    }

    private fun readTotalRamMb(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 4096L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
    }

    private fun readSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String).orEmpty()
    }.getOrDefault("")
}
