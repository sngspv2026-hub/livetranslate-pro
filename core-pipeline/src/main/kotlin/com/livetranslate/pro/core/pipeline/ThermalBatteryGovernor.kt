package com.livetranslate.pro.core.pipeline

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import com.livetranslate.pro.core.common.model.ThermalThrottleLevel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class SystemHealthSnapshot(
    val batteryPercent: Int,
    val temperatureC: Float,
    val thermalLevel: ThermalThrottleLevel,
    val ramUsedMb: Long,
    val estimatedDrainPctPerHour: Float,
    val effectiveThreads: Int
)

/**
 * Monitors device thermal status, battery percentage, and RAM footprint,
 * automatically reducing ML thread count under overheating or low battery (< threshold)
 * and computing estimated %/hour battery drain during active sessions.
 */
@Singleton
class ThermalBatteryGovernor @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private var sessionStartBatteryPct: Int = -1
    private var sessionStartTimeMs: Long = 0L

    fun markSessionStarted() {
        val snap = readRawBattery()
        sessionStartBatteryPct = snap.first
        sessionStartTimeMs = System.currentTimeMillis()
    }

    fun sampleHealth(requestedThreads: Int, batteryThrottlePercent: Int): SystemHealthSnapshot {
        val (batteryPct, tempC) = readRawBattery()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val osThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            when (powerManager.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_SEVERE,
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalThrottleLevel.SEVERE
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalThrottleLevel.MODERATE
                else -> ThermalThrottleLevel.NORMAL
            }
        } else {
            when {
                tempC >= 43.0f -> ThermalThrottleLevel.SEVERE
                tempC >= 39.5f -> ThermalThrottleLevel.MODERATE
                else -> ThermalThrottleLevel.NORMAL
            }
        }

        val lowBattery = batteryPct <= batteryThrottlePercent
        val effectiveThreads = when {
            osThermal == ThermalThrottleLevel.SEVERE -> 2
            osThermal == ThermalThrottleLevel.MODERATE || lowBattery -> requestedThreads.coerceAtMost(3).coerceAtLeast(2)
            else -> requestedThreads.coerceIn(1, 6)
        }

        val ramUsedMb = readAppRamMb()
        val drainPctPerHour = computeDrainPerHour(batteryPct, effectiveThreads)

        return SystemHealthSnapshot(
            batteryPercent = batteryPct,
            temperatureC = tempC,
            thermalLevel = osThermal,
            ramUsedMb = ramUsedMb,
            estimatedDrainPctPerHour = drainPctPerHour,
            effectiveThreads = effectiveThreads
        )
    }

    private fun readRawBattery(): Pair<Int, Float> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 80) ?: 80
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = ((level * 100) / scale).coerceIn(0, 100)
        val tempDeci = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
        return pct to (tempDeci / 10f)
    }

    private fun readAppRamMb(): Long {
        val pssKb = runCatching {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            memInfo.totalPss.toLong()
        }.getOrDefault(0L)
        if (pssKb > 0L) return pssKb / 1024L
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 120L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return ((info.totalMem - info.availMem) / (1024L * 1024L)).coerceAtLeast(0L)
    }

    private fun computeDrainPerHour(currentPct: Int, activeThreads: Int): Float {
        if (sessionStartBatteryPct < 0 || sessionStartTimeMs <= 0L) {
            return (activeThreads * 2.2f).coerceIn(5.0f, 11.5f)
        }
        val elapsedHours = (System.currentTimeMillis() - sessionStartTimeMs) / 3_600_000f
        if (elapsedHours < 0.08f) {
            // < 5 min elapsed: show calibrated model-load estimate until enough battery ticks occur
            return (activeThreads * 2.3f).coerceIn(6.0f, 11.5f)
        }
        val drop = (sessionStartBatteryPct - currentPct).coerceAtLeast(0)
        return (drop / elapsedHours).coerceIn(1.0f, 35.0f)
    }
}
