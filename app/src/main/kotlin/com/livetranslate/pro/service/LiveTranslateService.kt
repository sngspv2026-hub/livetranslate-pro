package com.livetranslate.pro.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.livetranslate.pro.MainActivity
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.common.model.AudioOutputMode
import com.livetranslate.pro.core.common.model.PipelineState
import com.livetranslate.pro.core.pipeline.LiveTranslationPipeline
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Authoritative Foreground Service owning `LiveTranslationPipeline`:
 * - Types: `microphone | mediaPlayback` (Android 14/15 compliant; started while UI is visible).
 * - Holds a bounded `PARTIAL_WAKE_LOCK` (30 min window renewed every 20 min; NO WifiLock) so translation
 *   runs uninterrupted for hours with the screen turned off.
 * - Persistent notification with: Pause/Resume, Output Mode cycle, Volume cycle, Stop, and last translated phrase.
 * - Returns `START_STICKY` to restore an active session if the OS restarts the process.
 */
@AndroidEntryPoint
class LiveTranslateService : Service() {

    @Inject lateinit var pipeline: LiveTranslationPipeline
    @Inject lateinit var logger: AppLogger

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewalJob: Job? = null
    private var notificationObserverJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        logger.i("LiveService", "onStartCommand action=${action ?: "START_STICKY_RESTORE"}")

        when (action) {
            ACTION_STOP -> {
                stopTranslationAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                pipeline.togglePause()
                updateNotification(pipeline.state.value)
                return START_STICKY
            }
            ACTION_CYCLE_OUTPUT -> {
                val next = when (pipeline.state.value.outputMode) {
                    AudioOutputMode.HEADSET_ONLY -> AudioOutputMode.SPEAKER_ONLY
                    AudioOutputMode.SPEAKER_ONLY -> AudioOutputMode.HEADSET_AND_SPEAKER
                    AudioOutputMode.HEADSET_AND_SPEAKER -> AudioOutputMode.HEADSET_ONLY
                }
                pipeline.setOutputMode(next)
                updateNotification(pipeline.state.value)
                return START_STICKY
            }
            ACTION_CYCLE_VOLUME -> {
                val cur = pipeline.state.value.volumeGain
                val next = when {
                    cur < 0.7f -> 1.0f
                    cur < 1.2f -> 1.4f
                    else -> 0.6f
                }
                pipeline.setVolumeGain(next)
                updateNotification(pipeline.state.value)
                return START_STICKY
            }
        }

        // Verify RECORD_AUDIO before promoting to microphone FGS (Android 14/15 requirement)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            logger.e("LiveService", "Cannot start microphone Foreground Service without RECORD_AUDIO")
            stopSelf()
            return START_NOT_STICKY
        }

        promoteToForeground(pipeline.state.value)
        acquireRenewableWakeLock()
        observePipelineForNotification()
        pipeline.startPipeline()

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logger.i("LiveService", "onDestroy -> releasing wake lock and stopping pipeline")
        notificationObserverJob?.cancel()
        releaseWakeLock()
        pipeline.stopPipeline()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopTranslationAndSelf() {
        notificationObserverJob?.cancel()
        pipeline.stopPipeline()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(state: PipelineState) {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun observePipelineForNotification() {
        notificationObserverJob?.cancel()
        notificationObserverJob = serviceScope.launch {
            pipeline.state.collect { state ->
                if (state.isRunning) {
                    updateNotification(state)
                }
            }
        }
    }

    private fun acquireRenewableWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveTranslatePro::OfflinePipelineWakeLock").apply {
                setReferenceCounted(false)
            }
        }
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(WAKELOCK_RENEW_INTERVAL_MS)
                if (pipeline.state.value.isRunning) {
                    runCatching { wakeLock?.acquire(WAKELOCK_TIMEOUT_MS) }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun updateNotification(state: PipelineState) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: PipelineState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseLabel = if (state.isPaused) "Продолжить" else "Пауза"
        val outLabel = when (state.outputMode) {
            AudioOutputMode.HEADSET_ONLY -> "Наушники"
            AudioOutputMode.SPEAKER_ONLY -> "Динамик"
            AudioOutputMode.HEADSET_AND_SPEAKER -> "Оба"
        }
        val volLabel = "Громк. ${(state.volumeGain * 100).toInt()}%"
        val bodyText = state.lastFinalTranslation.ifBlank {
            "Слушаю (${state.sourceLanguageSetting.uppercase()} → ${state.targetLanguage.uppercase()}) • Вывод: $outLabel • $volLabel"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (state.isPaused) "LiveTranslate Pro — Пауза" else "LiveTranslate Pro — Офлайн ($outLabel)")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$bodyText\n[$volLabel | ${state.metrics.totalMs} мс]"))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, pauseLabel, actionPendingIntent(ACTION_TOGGLE_PAUSE, 1))
            .addAction(0, outLabel, actionPendingIntent(ACTION_CYCLE_OUTPUT, 2))
            .addAction(0, volLabel, actionPendingIntent(ACTION_CYCLE_VOLUME, 3))
            .addAction(0, "Стоп", actionPendingIntent(ACTION_STOP, 4))
            .build()
    }

    private fun actionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val i = Intent(this, LiveTranslateService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            reqCode,
            i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Офлайн-переводчик (постоянный режим)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Управляет непрерывным офлайн-переводом при выключенном экране"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        const val CHANNEL_ID = "livetranslate_pro_fgs_channel"
        const val NOTIFICATION_ID = 2001
        const val ACTION_START = "com.livetranslate.pro.action.START"
        const val ACTION_STOP = "com.livetranslate.pro.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.livetranslate.pro.action.TOGGLE_PAUSE"
        const val ACTION_CYCLE_OUTPUT = "com.livetranslate.pro.action.CYCLE_OUTPUT"
        const val ACTION_CYCLE_VOLUME = "com.livetranslate.pro.action.CYCLE_VOLUME"

        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L // 30 minutes
        private const val WAKELOCK_RENEW_INTERVAL_MS = 20L * 60L * 1000L // Renew every 20 minutes
    }
}
