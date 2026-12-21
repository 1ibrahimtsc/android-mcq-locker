package com.mcqlocker.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.ui.LockQuizActivity
import com.mcqlocker.app.ui.MainActivity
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

    companion object {
        const val ACTION_RELOCK_EXPIRED = "com.mcqlocker.app.ACTION_RELOCK_EXPIRED"

        private const val CHANNEL_ID = "mcq_locker_monitor_channel"
        private const val NOTIFICATION_ID = 1001

        private const val WATCHDOG_INTERVAL_FAST_MS = 600L
        private const val WATCHDOG_INTERVAL_UNLOCKED_MS = 1500L
        private const val WATCHDOG_INTERVAL_BACKUP_MS = 2000L
        private const val WATCHDOG_INTERVAL_SCREEN_OFF_MS = 5000L

        private const val RELOCK_ALARM_REQUEST_CODE = 2026
        private const val RELOCK_SHOW_INTENT_REQUEST_CODE = 2030

        private const val WIDE_EVENT_LOOKBACK_MS = 60L * 60L * 1000L
        private const val INCREMENTAL_OVERLAP_MS = 2000L
        private const val DAILY_FALLBACK_LOOKBACK_MS = 24L * 60L * 60L * 1000L

        private val foregroundTracker = ForegroundAppTracker()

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
         * Uses Accessibility when available, otherwise queries UsageStatsManager with a wide
         * lookback + cached state so long sessions (like 30 min of YouTube) are never missed.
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

            val now = System.currentTimeMillis()
            val lastTs = foregroundTracker.lastEventTimestampMs
            val hasRecentState = foregroundTracker.currentPackage != null &&
                lastTs > 0L &&
                now - lastTs <= 30_000L

            val queryStart = if (hasRecentState) {
                (lastTs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L)
            } else {
                (now - WIDE_EVENT_LOOKBACK_MS).coerceAtLeast(0L)
            }

            try {
                val usageEvents = usm.queryEvents(queryStart, now)
                if (usageEvents != null) {
                    val event = UsageEvents.Event()
                    val parsed = ArrayList<ForegroundAppTracker.AppEvent>()
                    while (usageEvents.hasNextEvent()) {
                        usageEvents.getNextEvent(event)
                        val isResumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                        } else {
                            @Suppress("DEPRECATION")
                            event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                        }
                        if (isResumed && !event.packageName.isNullOrBlank()) {
                            parsed.add(
                                ForegroundAppTracker.AppEvent(
                                    packageName = event.packageName,
                                    timestampMs = event.timeStamp,
                                    isResumed = true
                                )
                            )
                        }
                    }
                    foregroundTracker.onEvents(parsed)
                }
            } catch (_: Exception) {
                // Keep cached foreground package on transient UsageStatsManager error
            }

            if (foregroundTracker.currentPackage == null) {
                try {
                    val stats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY,
                        (now - DAILY_FALLBACK_LOOKBACK_MS).coerceAtLeast(0L),
                        now
                    )
                    if (!stats.isNullOrEmpty()) {
                        val candidates = stats.map { it.packageName to it.lastTimeUsed }
                        foregroundTracker.resolveFallbackFromUsageStats(candidates)
                    }
                } catch (_: Exception) {
                    // Ignore fallback errors
                }
            }

            return foregroundTracker.currentPackage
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

    override fun onCreate() {
        super.onCreate()
        repository = LockerRepository.getInstance(this)
        createNotificationChannel()
        startForegroundCompat(buildNotification())
        lastKnownUnlocked = repository.isCurrentlyUnlocked()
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
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun tickWatchdog(): Long {
        val config = repository.getConfig()
        val now = System.currentTimeMillis()
        val unlockedNow = repository.isCurrentlyUnlocked(now)
        val screenOn = isScreenInteractive()

        // Continuously track the foreground package while screen is interactive so
        // 30-minute relock expiration always knows which app is open right now.
        val fgPkg = if (screenOn) detectCurrentForegroundPackage(this) else foregroundTracker.currentPackage

        // Transition from unlocked -> locked when 30 minutes expire!
        if (lastKnownUnlocked && !unlockedNow) {
            updateNotification(force = true)
            enforceLockOnActiveApp(isRelockExpiration = true, preDetectedPackage = fgPkg)
        } else {
            updateNotification(force = false)
        }
        lastKnownUnlocked = unlockedNow

        if (config.lockerEnabled && screenOn && fgPkg != null) {
            // 1. Always block dedicated YouTube video downloader apps (even when unlocked)
            if (config.blockYoutubeDownload && repository.isYoutubeDownloaderApp(fgPkg)) {
                if (!LockQuizActivity.isVisible && now - lastDownloaderBlockCountMs > 3000L) {
                    lastDownloaderBlockCountMs = now
                    repository.incrementYoutubeDownloadBlockCount()
                }
                LockScreenLauncher.launchLockScreen(
                    context = this,
                    blockedPackage = fgPkg,
                    isDownloaderBlock = true
                )
            } else if (!unlockedNow && repository.isAppLocked(fgPkg)) {
                // 2. Primary Android Go lock enforcement via UsageStatsManager
                LockScreenLauncher.launchLockScreen(
                    context = this,
                    blockedPackage = fgPkg
                )
            } else if (fgPkg != packageName && !repository.isAppLocked(fgPkg)) {
                // User left the locked app (e.g., pressed Home) -> clear any pending lock alert
                LockScreenLauncher.cancelLockAlert(this)
            }
        }

        return nextWatchdogDelayMs(config, unlockedNow, screenOn)
    }

    private fun enforceLockOnActiveApp(
        isRelockExpiration: Boolean,
        preDetectedPackage: String? = null
    ) {
        if (!repository.getConfig().lockerEnabled) return
        if (repository.isCurrentlyUnlocked()) return

        val fgPkg = preDetectedPackage ?: detectCurrentForegroundPackage(this) ?: return
        if (repository.isAppLocked(fgPkg)) {
            LockScreenLauncher.launchLockScreen(
                context = this,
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
        if (!config.lockerEnabled) return 3000L
        if (LockerAccessibilityService.isServiceRunning) return WATCHDOG_INTERVAL_BACKUP_MS
        return if (unlockedNow) WATCHDOG_INTERVAL_UNLOCKED_MS else WATCHDOG_INTERVAL_FAST_MS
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

    private fun updateNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        val interval = if (repository.isCurrentlyUnlocked(now)) 10_000L else 30_000L
        if (!force && now - lastNotificationUpdateMs < interval) return
        lastNotificationUpdateMs = now

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val remaining = repository.getRemainingUnlockMs()
        val config = repository.getConfig()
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
