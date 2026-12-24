package com.mcqlocker.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.ui.LockQuizActivity
import com.mcqlocker.app.ui.MainActivity
import com.mcqlocker.app.ui.SettingsPinLockActivity
import com.mcqlocker.app.util.PermissionHelper

/**
 * Primary app-lock watchdog & 30-minute countdown foreground service.
 *
 * Designed specifically to work on Samsung Galaxy A03 Core (Android Go Edition)
 * WITHOUT Accessibility or Overlay permissions, relying only on:
 * - UsageStatsManager (Usage Data Access)
 * - Persistent Foreground Service (Battery Unrestricted)
 * - Exact AlarmManager (setAlarmClock) + FullScreenIntent notifications
 */
class MonitorForegroundService : Service() {

    private lateinit var repository: LockerRepository
    private val handler = Handler(Looper.getMainLooper())
    private var lastKnownUnlocked = false
    private var lastNotificationUpdateMs = 0L
    private var lastDownloaderBlockCountMs = 0L
    private var lastNotificationTitle: String? = null
    private var lastNotificationBody: String? = null
    private var screenReceiverRegistered = false
    private var lastLockEnforcementMs = 0L
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasBlockingAudioFocus = false

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        hasBlockingAudioFocus = focusChange == AudioManager.AUDIOFOCUS_GAIN ||
            focusChange == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT ||
            focusChange == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
    }

    companion object {
        const val ACTION_RELOCK_EXPIRED = "com.mcqlocker.app.ACTION_RELOCK_EXPIRED"

        private const val CHANNEL_ID = "mcq_locker_monitor_channel"
        private const val NOTIFICATION_ID = 1001

        // Tuned for Samsung Galaxy A03 Core (Android Go, 2GB RAM) to minimize CPU/memory pressure
        private const val WATCHDOG_INTERVAL_SCREEN_ON_MS = 3_000L
        private const val WATCHDOG_INTERVAL_UNLOCKED_MS = 3_000L
        private const val WATCHDOG_INTERVAL_BACKUP_MS = 5_000L
        private const val WATCHDOG_INTERVAL_DISABLED_MS = 10_000L
        private const val WATCHDOG_INTERVAL_SCREEN_OFF_MS = 10_000L
        private const val SCREEN_ON_RESUME_DELAY_MS = 300L
        private const val LOCK_ALERT_GRACE_AFTER_HOME_MS = 30_000L

        private const val RELOCK_ALARM_REQUEST_CODE = 2026
        private const val RELOCK_SHOW_INTENT_REQUEST_CODE = 2030

        private const val EVENT_LOOKBACK_MS = ForegroundAppTracker.DEFAULT_EVENT_LOOKBACK_MS
        private const val INCREMENTAL_OVERLAP_MS = ForegroundAppTracker.DEFAULT_INCREMENTAL_OVERLAP_MS
        private const val DAILY_FALLBACK_LOOKBACK_MS = 24L * 60L * 60L * 1000L
        private const val FALLBACK_QUERY_COOLDOWN_MS = 30_000L

        private val foregroundTracker = ForegroundAppTracker()
        private val usageQueryLock = Any()
        private var usageEventBuffer: UsageEvents.Event? = null
        private var lastFallbackQueryMs = 0L

        fun markForegroundPackage(packageName: String) {
            foregroundTracker.markForegroundPackage(packageName)
        }

        fun startOrUpdate(context: Context, action: String? = null) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                if (!action.isNullOrBlank()) {
                    this.action = action
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Ignore if background FGS start is temporarily restricted prior to user opening app
            }
        }

        /**
         * Schedules an exact relock alarm at [triggerAtMs] using setAlarmClock so Doze mode
         * and Samsung / Android Go battery policies do not defer the 30-minute relock.
         */
        fun scheduleRelockAlarm(context: Context, triggerAtMs: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val broadcastIntent = Intent(context, RelockAlarmReceiver::class.java).apply {
                action = ACTION_RELOCK_EXPIRED
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RELOCK_ALARM_REQUEST_CODE,
                broadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val showIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val showPendingIntent = PendingIntent.getActivity(
                context,
                RELOCK_SHOW_INTENT_REQUEST_CODE,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            try {
                if (PermissionHelper.canScheduleExactAlarms(context)) {
                    val clockInfo = AlarmManager.AlarmClockInfo(triggerAtMs, showPendingIntent)
                    alarmManager.setAlarmClock(clockInfo, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            } catch (_: SecurityException) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                } catch (_: SecurityException) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            }
        }

        fun cancelRelockAlarm(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, RelockAlarmReceiver::class.java).apply {
                action = ACTION_RELOCK_EXPIRED
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RELOCK_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pendingIntent)
        }

        /**
         * Detects the currently visible foreground app package without requiring Accessibility.
         * Uses Accessibility when available, otherwise queries UsageStatsManager with a capped
         * 2-minute lookback + incremental window and in-memory cached state so long sessions
         * (like 30 min of continuous YouTube) are remembered without querying 60 minutes of history.
         */
        fun detectCurrentForegroundPackage(context: Context): String? {
            if (LockerAccessibilityService.isServiceRunning) {
                val accPkg = LockerAccessibilityService.currentForegroundPackage
                if (!accPkg.isNullOrBlank()) {
                    foregroundTracker.markForegroundPackage(accPkg)
                    return accPkg
                }
            }
            return queryForegroundFromUsageStats(context)
        }

        private fun queryForegroundFromUsageStats(context: Context): String? {
            if (!PermissionHelper.isUsageStatsGranted(context)) {
                return foregroundTracker.currentPackage
            }
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return foregroundTracker.currentPackage

            synchronized(usageQueryLock) {
                val now = System.currentTimeMillis()
                val queryStart = foregroundTracker.computeQueryStartMs(
                    nowMs = now,
                    maxLookbackMs = EVENT_LOOKBACK_MS,
                    incrementalOverlapMs = INCREMENTAL_OVERLAP_MS
                )

                try {
                    val usageEvents = usm.queryEvents(queryStart, now)
                    if (usageEvents != null) {
                        val event = usageEventBuffer ?: UsageEvents.Event().also {
                            usageEventBuffer = it
                        }
                        while (usageEvents.hasNextEvent()) {
                            usageEvents.getNextEvent(event)
                            val isResumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                            } else {
                                @Suppress("DEPRECATION")
                                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                            }
                            if (isResumed) {
                                val pkg = event.packageName
                                if (!pkg.isNullOrBlank()) {
                                    foregroundTracker.onEvent(
                                        packageName = pkg,
                                        timestampMs = event.timeStamp,
                                        isResumed = true
                                    )
                                }
                            }
                        }
                        foregroundTracker.markQueryCompleted(now)
                    }
                } catch (_: Exception) {
                    // Keep cached foreground package on transient UsageStatsManager error
                }

                if (foregroundTracker.currentPackage == null &&
                    now - lastFallbackQueryMs >= FALLBACK_QUERY_COOLDOWN_MS
                ) {
                    lastFallbackQueryMs = now
                    try {
                        val stats = usm.queryUsageStats(
                            UsageStatsManager.INTERVAL_DAILY,
                            (now - DAILY_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L),
                            now
                        )
                        if (!stats.isNullOrEmpty()) {
                            var bestPkg: String? = null
                            var bestLastUsed = 0L
                            for (stat in stats) {
                                val pkg = stat.packageName ?: continue
                                val lastUsed = stat.lastTimeUsed
                                if (lastUsed > bestLastUsed &&
                                    pkg.isNotBlank() &&
                                    !ForegroundAppTracker.isTransientOverlayPackage(pkg)
                                ) {
                                    bestPkg = pkg
                                    bestLastUsed = lastUsed
                                }
                            }
                            if (bestPkg != null) {
                                foregroundTracker.applyFallbackIfUnset(bestPkg, bestLastUsed)
                                foregroundTracker.markQueryCompleted(now)
                            }
                        }
                    } catch (_: Exception) {
                        // Ignore fallback errors
                    }
                }

                return foregroundTracker.currentPackage
            }
        }

        fun formatRemainingTime(ms: Long): String {
            val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
            val mins = totalSeconds / 60L
            val secs = totalSeconds % 60L
            return String.format("%02d মি. %02d সে.", mins, secs)
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val delay = tickWatchdog()
            handler.postDelayed(this, delay)
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    handler.removeCallbacks(watchdogRunnable)
                    handler.postDelayed(watchdogRunnable, SCREEN_ON_RESUME_DELAY_MS)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(watchdogRunnable)
                    handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_SCREEN_OFF_MS)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = LockerRepository.getInstance(this)
        createNotificationChannel()
        LockScreenLauncher.ensureAlertChannel(this)
        val now = System.currentTimeMillis()
        val initialConfig = repository.getConfig()
        val (title, body) = resolveNotificationText(initialConfig, now)
        lastNotificationTitle = title
        lastNotificationBody = body
        startForegroundCompat(buildNotification(title, body))
        lastKnownUnlocked = repository.isCurrentlyUnlocked(now)
        registerScreenStateReceiver()
        handler.post(watchdogRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateNotification(force = true)

        val unlockUntil = repository.getUnlockedUntilMs()
        if (unlockUntil > System.currentTimeMillis()) {
            scheduleRelockAlarm(this, unlockUntil)
        }

        if (intent?.action == ACTION_RELOCK_EXPIRED) {
            lastKnownUnlocked = false
            enforceLockOnActiveApp(isRelockExpiration = true)
        }

        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdogRunnable)
        unregisterScreenStateReceiver()
        abandonBlockingAudioFocus()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        } catch (_: Exception) {
            screenReceiverRegistered = false
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        }
    }

    private fun tickWatchdog(): Long {
        val config = repository.getConfig()
        val now = System.currentTimeMillis()
        val unlockedNow = repository.isCurrentlyUnlocked(now)
        val screenOn = isScreenInteractive()

        // Only poll UsageStatsManager when the screen is interactive and monitoring is active.
        // While screen is off, keep the last known foreground package remembered in memory.
        val shouldPollForeground = screenOn && (config.lockerEnabled || lastKnownUnlocked)
        val fgPkg = if (shouldPollForeground) {
            detectCurrentForegroundPackage(this)
        } else {
            foregroundTracker.currentPackage
        }

        // Transition from unlocked -> locked when 30 minutes expire!
        if (lastKnownUnlocked && !unlockedNow) {
            updateNotification(force = true, config = config, nowMs = now, unlockedNow = false)
            enforceLockOnActiveApp(isRelockExpiration = true, preDetectedPackage = fgPkg)
        } else if (screenOn) {
            updateNotification(force = false, config = config, nowMs = now, unlockedNow = unlockedNow)
        }
        lastKnownUnlocked = unlockedNow

        if (!config.lockerEnabled) {
            abandonBlockingAudioFocus()
        }

        if (config.lockerEnabled && screenOn && fgPkg != null) {
            // 1. Always block dedicated YouTube video downloader apps (even when unlocked)
            if (config.blockYoutubeDownload && repository.isYoutubeDownloaderApp(fgPkg)) {
                if (!LockQuizActivity.isVisible && now - lastDownloaderBlockCountMs > 3000L) {
                    lastDownloaderBlockCountMs = now
                    repository.incrementYoutubeDownloadBlockCount()
                }
                triggerLockQuizOverlayOrFullScreenAlert(
                    blockedPackage = fgPkg,
                    isDownloaderBlock = true
                )
            } else if (repository.shouldEnforceSettingsPinLock(fgPkg, now)) {
                // 2. Always lock com.android.settings behind Parent PIN — independent of student exam unlock
                triggerSettingsPinLockOverlayOrFullScreenAlert(blockedPackage = fgPkg)
            } else if (!unlockedNow && repository.isAppLocked(fgPkg)) {
                // 3. Primary Android Go lock enforcement via UsageStatsManager:
                //    AudioFocus pause + Home screen redirect + startActivity +
                //    IMPORTANCE_HIGH / PRIORITY_MAX FullScreenIntent alert
                triggerLockQuizOverlayOrFullScreenAlert(blockedPackage = fgPkg)
            } else {
                // User is no longer in a locked app (e.g., redirected to Home, in lock screen, or unlocked)
                abandonBlockingAudioFocus()
                if (unlockedNow && !repository.isSettingsPackage(fgPkg)) {
                    LockScreenLauncher.cancelLockAlert(this)
                } else if (fgPkg != packageName &&
                    !repository.isAppLocked(fgPkg) &&
                    !repository.isSettingsPackage(fgPkg) &&
                    now - lastLockEnforcementMs > LOCK_ALERT_GRACE_AFTER_HOME_MS
                ) {
                    // Keep the full-screen/heads-up notification visible briefly after sending to Home
                    // so the user can tap it to open the lock screen; clear once stale.
                    LockScreenLauncher.cancelLockAlert(this)
                }
            }
        }

        return nextWatchdogDelayMs(config, unlockedNow, screenOn)
    }

    private fun triggerSettingsPinLockOverlayOrFullScreenAlert(
        blockedPackage: String,
        force: Boolean = false
    ) {
        if (SettingsPinLockActivity.isVisible && !force) return

        if (!SettingsPinLockActivity.isVisible) {
            sendUserToHomeScreen()
        }

        LockScreenLauncher.launchSettingsPinLock(
            context = this,
            blockedPackage = blockedPackage,
            force = force
        )
    }

    private fun triggerLockQuizOverlayOrFullScreenAlert(
        blockedPackage: String,
        isRelockExpiration: Boolean = false,
        isDownloaderBlock: Boolean = false,
        force: Boolean = false
    ) {
        if (LockQuizActivity.isVisible && !force) return

        if (!LockQuizActivity.isVisible) {
            // 1. Grab transient exclusive AudioFocus so YouTube / Shorts / games pause immediately
            requestBlockingAudioFocus()

            // 2. Send user to the Home screen so Android Go cannot keep the locked app open
            //    even when background startActivity() for LockQuizActivity is restricted.
            sendUserToHomeScreen()
        }

        // 3. Also attempt startActivity(LockQuizActivity) + post IMPORTANCE_HIGH / PRIORITY_MAX
        //    FullScreenIntent notification so the user can tap it to take the quiz.
        LockScreenLauncher.launchLockScreen(
            context = this,
            blockedPackage = blockedPackage,
            isRelockExpiration = isRelockExpiration,
            isDownloaderBlock = isDownloaderBlock,
            force = force
        )
    }

    private fun sendUserToHomeScreen() {
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(homeIntent)
            lastLockEnforcementMs = System.currentTimeMillis()
        } catch (_: Exception) {
            // Ignore if OEM blocks Home intent in background
        }
    }

    private fun requestBlockingAudioFocus() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = audioFocusRequest ?: AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .build()
                    .also { audioFocusRequest = it }

                val result = audioManager.requestAudioFocus(request)
                hasBlockingAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                val result = audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
                hasBlockingAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {
            // Ignore transient AudioManager errors
        }
    }

    private fun abandonBlockingAudioFocus() {
        if (!hasBlockingAudioFocus) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { request ->
                    audioManager.abandonAudioFocusRequest(request)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (_: Exception) {
            // Ignore AudioManager cleanup errors
        } finally {
            hasBlockingAudioFocus = false
        }
    }

    private fun enforceLockOnActiveApp(
        isRelockExpiration: Boolean,
        preDetectedPackage: String? = null
    ) {
        if (!repository.getConfig().lockerEnabled) return
        if (repository.isCurrentlyUnlocked()) return

        val fgPkg = preDetectedPackage ?: detectCurrentForegroundPackage(this) ?: return
        if (repository.isAppLocked(fgPkg)) {
            triggerLockQuizOverlayOrFullScreenAlert(
                blockedPackage = fgPkg,
                isRelockExpiration = isRelockExpiration,
                force = isRelockExpiration
            )
        }
    }

    private fun nextWatchdogDelayMs(
        config: LockerConfig,
        unlockedNow: Boolean,
        screenOn: Boolean
    ): Long {
        if (!screenOn) return WATCHDOG_INTERVAL_SCREEN_OFF_MS
        if (!config.lockerEnabled) return WATCHDOG_INTERVAL_DISABLED_MS
        if (LockerAccessibilityService.isServiceRunning) return WATCHDOG_INTERVAL_BACKUP_MS
        return if (unlockedNow) WATCHDOG_INTERVAL_UNLOCKED_MS else WATCHDOG_INTERVAL_SCREEN_ON_MS
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(
        force: Boolean,
        config: LockerConfig = repository.getConfig(),
        nowMs: Long = System.currentTimeMillis(),
        unlockedNow: Boolean = repository.isCurrentlyUnlocked(nowMs)
    ) {
        val interval = if (unlockedNow) 15_000L else 60_000L
        if (!force && nowMs - lastNotificationUpdateMs < interval) return
        lastNotificationUpdateMs = nowMs

        val (title, body) = resolveNotificationText(config, nowMs)
        if (!force && title == lastNotificationTitle && body == lastNotificationBody) return
        lastNotificationTitle = title
        lastNotificationBody = body

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, body))
    }

    private fun resolveNotificationText(config: LockerConfig, nowMs: Long): Pair<String, String> {
        val remaining = repository.getRemainingUnlockMs(nowMs)
        val hasDetector = PermissionHelper.isUsageStatsGranted(this) ||
            LockerAccessibilityService.isServiceRunning
        val isUsageOnlyMode = !LockerAccessibilityService.isServiceRunning &&
            PermissionHelper.isUsageStatsGranted(this)

        val title: String
        val body: String

        if (!config.lockerEnabled) {
            title = "⏸️ MCQ অ্যাপ লকার বিরতিতে আছে"
            body = "অ্যাপ লক চালু করতে এখানে ট্যাপ করুন"
        } else if (!hasDetector) {
            title = "⚠️ Usage Data Access চালু করুন"
            body = "Chrome, YouTube ও গেইম লক করতে এখানে ট্যাপ করে অনুমতি দিন"
        } else if (remaining > 0L) {
            title = "🔓 আনলক আছে: ${formatRemainingTime(remaining)} বাকি"
            body = "সময় শেষ হলে চলমান অ্যাপের ওপর আবার ${config.quizSize}টি MCQ আসবে"
        } else {
            title = if (isUsageOnlyMode) {
                "🔒 MCQ অ্যাপ লকার সক্রিয় (Android Go)"
            } else {
                "🔒 MCQ অ্যাপ লকার সক্রিয়"
            }
            body = "${config.quizSize}টি MCQ-তে ${config.passPercent}% পেলে ${config.unlockMinutes} মিনিট আনলক"
        }
        return title to body
    }

    private fun buildNotification(title: String, body: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lock_status)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MCQ অ্যাপ লকার স্ট্যাটাস",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "৩০ মিনিটের আনলক টাইমার এবং লক স্ট্যাটাস দেখায়"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }
}
