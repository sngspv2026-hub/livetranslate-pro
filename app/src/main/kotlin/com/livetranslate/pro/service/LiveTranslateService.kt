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
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.KeyEvent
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
 * - **Bluetooth Headset MediaSession Controls (`v2.2.0`)**:
 *   - Single press Play/Pause / Headset Hook -> Pause / Resume translation without unlocking the phone!
 *   - Next Track / Double press -> Repeat the last translated phrase directly into headphones!
 *   - Stop button -> Stop service cleanly.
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
    private var mediaSession: MediaSession? = null
    private var lastHeadsetHookMs: Long = 0L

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
                updateMediaSessionState(pipeline.state.value)
                updateNotification(pipeline.state.value)
                return START_STICKY
            }
            ACTION_REPEAT_LAST -> {
                pipeline.repeatLastPhrase()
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
        setupMediaSession()
        acquireRenewableWakeLock()
        observePipelineForNotification()
        pipeline.startPipeline()

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logger.i("LiveService", "onDestroy -> releasing mediaSession, wake lock and stopping pipeline")
        notificationObserverJob?.cancel()
        releaseMediaSession()
        releaseWakeLock()
        pipeline.stopPipeline()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopTranslationAndSelf() {
        notificationObserverJob?.cancel()
        pipeline.stopPipeline()
        releaseMediaSession()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun setupMediaSession() {
        if (mediaSession != null) return
        runCatching {
            val session = MediaSession(this, "LiveTranslateProMediaSession").apply {
                setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() {
                        if (pipeline.state.value.isPaused) {
                            logger.i("LiveService", "BT MediaSession: onPlay -> resume")
                            pipeline.togglePause()
                        }
                    }

                    override fun onPause() {
                        if (!pipeline.state.value.isPaused) {
                            logger.i("LiveService", "BT MediaSession: onPause -> pause")
                            pipeline.togglePause()
                        }
                    }

                    override fun onSkipToNext() {
                        logger.i("LiveService", "BT MediaSession: onSkipToNext -> repeat last phrase")
                        pipeline.repeatLastPhrase()
                    }

                    override fun onSkipToPrevious() {
                        logger.i("LiveService", "BT MediaSession: onSkipToPrevious -> repeat last phrase")
                        pipeline.repeatLastPhrase()
                    }

                    override fun onStop() {
                        logger.i("LiveService", "BT MediaSession: onStop -> stop service")
                        stopTranslationAndSelf()
                    }

                    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                        val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        } ?: return super.onMediaButtonEvent(mediaButtonIntent)

                        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
                            return true
                        }
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                val now = System.currentTimeMillis()
                                if (now - lastHeadsetHookMs in 50L..550L) {
                                    // Double-tap headset button -> replay last phrase
                                    lastHeadsetHookMs = 0L
                                    logger.i("LiveService", "BT Headset double-tap -> repeat last phrase")
                                    pipeline.repeatLastPhrase()
                                } else {
                                    lastHeadsetHookMs = now
                                    logger.i("LiveService", "BT Headset single-tap -> toggle pause")
                                    pipeline.togglePause()
                                }
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT,
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                logger.i("LiveService", "BT Headset next/prev -> repeat last phrase")
                                pipeline.repeatLastPhrase()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_STOP -> {
                                stopTranslationAndSelf()
                                return true
                            }
                        }
                        return super.onMediaButtonEvent(mediaButtonIntent)
                    }
                })
                isActive = true
            }
            mediaSession = session
            updateMediaSessionState(pipeline.state.value)
            logger.i("LiveService", "Bluetooth MediaSession active (Play/Pause + Double-Tap Repeat)")
        }.onFailure { err ->
            logger.w("LiveService", "MediaSession init non-fatal error: ${err.message}")
        }
    }

    private fun updateMediaSessionState(state: PipelineState) {
        val session = mediaSession ?: return
        runCatching {
            val pbState = when {
                !state.isRunning -> PlaybackState.STATE_STOPPED
                state.isPaused -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_PLAYING
            }
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_STOP
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(pbState, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                    .build()
            )
        }
    }

    private fun releaseMediaSession() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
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
                    updateMediaSessionState(state)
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
            .setStyle(NotificationCompat.BigTextStyle().bigText("$bodyText\n[$volLabel | ${state.metrics.totalMs} мс | BT кнопка: Пауза / 2× Повтор]"))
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
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Офлайн-переводчик (постоянный режим)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Управляет непрерывным офлайн-переводом при выключенном экране и кнопками Bluetooth-гарнитуры"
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
        const val ACTION_REPEAT_LAST = "com.livetranslate.pro.action.REPEAT_LAST"
        const val ACTION_CYCLE_OUTPUT = "com.livetranslate.pro.action.CYCLE_OUTPUT"
        const val ACTION_CYCLE_VOLUME = "com.livetranslate.pro.action.CYCLE_VOLUME"

        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 20L * 60L * 1000L
    }
}
