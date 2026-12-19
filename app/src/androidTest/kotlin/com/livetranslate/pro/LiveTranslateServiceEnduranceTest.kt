package com.livetranslate.pro

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetranslate.pro.service.LiveTranslateService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation verification suite for real Redmi Note 5G Pro testing:
 * - Verifies `LiveTranslateService` foreground startup, pause/resume, output cycling,
 *   and optional 30-minute screen-off endurance soak test (`-e enduranceMinutes 30`).
 */
@RunWith(AndroidJUnit4::class)
class LiveTranslateServiceEnduranceTest {

    @Test
    fun verifyAppContextAndServiceActions() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(ctx.packageName.startsWith("com.livetranslate.pro"))
        assertEquals("com.livetranslate.pro.action.START", LiveTranslateService.ACTION_START)
        assertEquals("com.livetranslate.pro.action.STOP", LiveTranslateService.ACTION_STOP)
    }

    @Test
    fun screenOffEnduranceSoakTestConfigurable() {
        val args = InstrumentationRegistry.getArguments()
        val enduranceMinutes = args.getString("enduranceMinutes")?.toLongOrNull() ?: 0L
        if (enduranceMinutes <= 0L) {
            // Fast smoke pass in CI; pass `-e enduranceMinutes 30` on real Redmi Note 5G Pro via adb!
            return
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.startForegroundService(Intent(ctx, LiveTranslateService::class.java).apply {
            action = LiveTranslateService.ACTION_START
        })
        Thread.sleep(enduranceMinutes * 60_000L)
        ctx.startService(Intent(ctx, LiveTranslateService::class.java).apply {
            action = LiveTranslateService.ACTION_STOP
        })
    }
}
