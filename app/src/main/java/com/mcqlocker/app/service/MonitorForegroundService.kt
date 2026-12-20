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
import androidx.core.app.NotificationCompat
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.ui.MainActivity

/**
 * Persistent foreground service keeping the 30-minute unlock countdown accurate on
 * Samsung Galaxy A03 (One UI Core) and acting as a UsageStatsManager backup watchdog.
 */
class MonitorForegroundService : Service() {

    private lateinit var repository: LockerRepository
    private val handler = Handler(Looper.getMainLooper())
    private var lastKnownUnlocked = false
    private var lastNotificationUpdateMs = 0L

    companion object {
        private const val CHANNEL_ID = "mcq_locker_monitor_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WATCHDOG_INTERVAL_MS = 2000L
        private const val RELOCK_ALARM_REQUEST_CODE = 2026

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Ignore if background start restricted prior to user opening app
            }
        }

        fun scheduleRelockAlarm(context: Context, triggerAtMs: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, RelockAlarmReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RELOCK_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                } else {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            } catch (_: SecurityException) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            }
        }

        fun cancelRelockAlarm(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, RelockAlarmReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RELOCK_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pendingIntent)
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
            tickWatchdog()
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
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
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdogRunnable)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun tickWatchdog() {
        val config = repository.getConfig()
        val now = System.currentTimeMillis()
        val unlockedNow = repository.isCurrentlyUnlocked(now)

        // Transition from unlocked -> locked when 30 minutes expire!
        if (lastKnownUnlocked && !unlockedNow) {
            updateNotification(force = true)
            enforceLockOnActiveApp()
        } else {
            updateNotification(force = false)
        }
        lastKnownUnlocked = unlockedNow

        // Backup foreground check when locked (covers cases where Accessibility didn't fire an event)
        if (config.lockerEnabled && !unlockedNow) {
            val fgPkg = detectForegroundPackage()
            if (fgPkg != null && repository.isAppLocked(fgPkg)) {
                LockerAccessibilityService.launchLockScreen(this, fgPkg)
            }
        }
    }

    private fun enforceLockOnActiveApp() {
        if (!repository.getConfig().lockerEnabled) return
        val fgPkg = detectForegroundPackage() ?: return
        if (repository.isAppLocked(fgPkg)) {
            LockerAccessibilityService.launchLockScreen(this, fgPkg)
        }
    }

    private fun detectForegroundPackage(): String? {
        if (LockerAccessibilityService.isServiceRunning) {
            LockerAccessibilityService.currentForegroundPackage?.let { return it }
        }
        return queryTopPackageFromUsageStats()
    }

    private fun queryTopPackageFromUsageStats(): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val end = System.currentTimeMillis()
        val start = end - 10_000L
        return try {
            val events = usm.queryEvents(start, end)
            val event = UsageEvents.Event()
            var lastResumedPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val isResumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (isResumed) {
                    lastResumedPkg = event.packageName
                }
            }
            lastResumedPkg
        } catch (_: Exception) {
            null
        }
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
        val title: String
        val body: String

        if (!config.lockerEnabled) {
            title = "⏸️ MCQ অ্যাপ লকার বিরতিতে আছে"
            body = "অ্যাপ লক চালু করতে এখানে ট্যাপ করুন"
        } else if (remaining > 0L) {
            title = "🔓 আনলক আছে: ${formatRemainingTime(remaining)} বাকি"
            body = "সময় শেষ হলে আবার ${config.quizSize}টি MCQ দিতে হবে · ইউটিউব ডাউনলোড বন্ধ"
        } else {
            title = "🔒 MCQ অ্যাপ লকার সক্রিয়"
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
