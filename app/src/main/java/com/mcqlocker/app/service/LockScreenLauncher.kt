package com.mcqlocker.app.service

import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mcqlocker.app.R
import com.mcqlocker.app.ui.LockQuizActivity
import com.mcqlocker.app.ui.MainActivity
import com.mcqlocker.app.ui.SettingsPinLockActivity
import com.mcqlocker.app.util.PermissionHelper

/**
 * Multi-layer launcher for [LockQuizActivity] designed to work reliably on both:
 * 1. Samsung Galaxy A03 Core (Android Go Edition) — WITHOUT Accessibility or Overlay
 *    using direct startActivity attempt + high-priority IMPORTANCE_HIGH / PRIORITY_MAX
 *    FullScreenIntent notification + AlarmManager.setAlarmClock activity trigger.
 * 2. Standard Android devices — instant direct startActivity when Overlay/Accessibility is enabled.
 */
object LockScreenLauncher {

    private const val LEGACY_SILENT_ALERT_CHANNEL_ID = "mcq_locker_lock_alert_channel"
    const val LOCK_ALERT_CHANNEL_ID = "mcq_locker_fullscreen_lock_v2"
    private const val LOCK_ALERT_NOTIFICATION_ID = 1002
    private const val LOCK_ALERT_PENDING_INTENT_CODE = 2028
    private const val IMMEDIATE_LOCK_ALARM_REQUEST_CODE = 2027
    private const val IMMEDIATE_SHOW_INTENT_REQUEST_CODE = 2029
    private const val SETTINGS_PIN_ALERT_PENDING_INTENT_CODE = 2031
    private const val SETTINGS_PIN_ALARM_REQUEST_CODE = 2032

    private const val MIN_LAUNCH_INTERVAL_MS = 1_200L
    private const val MIN_FULLSCREEN_RETRIGGER_MS = 5_000L
    private const val MIN_ALARM_TRIGGER_INTERVAL_MS = 2_500L

    @Volatile
    private var lastLaunchMs = 0L

    @Volatile
    private var lastAlertMs = 0L

    @Volatile
    private var lastAlertedPackage: String? = null

    @Volatile
    private var lastAlarmTriggerMs = 0L

    @Volatile
    private var lastBlockedPackage: String? = null

    fun buildLockIntent(
        context: Context,
        blockedPackage: String,
        isRelockExpiration: Boolean = false,
        isDownloaderBlock: Boolean = false
    ): Intent {
        return Intent(context, LockQuizActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
            )
            putExtra(LockQuizActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage)
            putExtra(LockQuizActivity.EXTRA_RELOCK_EXPIRED, isRelockExpiration)
            putExtra(LockQuizActivity.EXTRA_IS_DOWNLOADER_BLOCK, isDownloaderBlock)
        }
    }

    fun buildSettingsPinLockIntent(context: Context): Intent {
        return Intent(context, SettingsPinLockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
            )
        }
    }

    /**
     * Multi-layer launcher for [SettingsPinLockActivity] so `com.android.settings` is always
     * protected behind Parent PIN even on Android Go without Overlay/Accessibility.
     */
    fun launchSettingsPinLock(
        context: Context,
        blockedPackage: String = SettingsLockPolicy.ANDROID_SETTINGS_PACKAGE,
        force: Boolean = false
    ) {
        if (SettingsPinLockActivity.isVisible && !force) return

        val now = System.currentTimeMillis()
        if (!force &&
            blockedPackage == lastBlockedPackage &&
            now - lastLaunchMs < MIN_LAUNCH_INTERVAL_MS
        ) {
            return
        }
        lastLaunchMs = now
        lastBlockedPackage = blockedPackage

        val pinIntent = buildSettingsPinLockIntent(context)

        var directStarted = false
        try {
            context.startActivity(pinIntent)
            directStarted = true
        } catch (_: Exception) {
            directStarted = false
        }

        val shouldPostFullScreenAlert = force ||
            blockedPackage != lastAlertedPackage ||
            now - lastAlertMs >= MIN_FULLSCREEN_RETRIGGER_MS
        if (shouldPostFullScreenAlert) {
            postFullScreenLockNotification(
                context = context,
                lockIntent = pinIntent,
                blockedPackage = blockedPackage,
                isRelockExpiration = false,
                isDownloaderBlock = false,
                isSettingsPinLock = true
            )
            lastAlertMs = now
            lastAlertedPackage = blockedPackage
        }

        val needsAndroidGoAlarmFallback = !directStarted ||
            !PermissionHelper.hasDirectBackgroundLaunchCapability(context)
        if (needsAndroidGoAlarmFallback) {
            triggerImmediateAlarmActivityLaunch(
                context = context,
                lockIntent = pinIntent,
                force = force,
                requestCode = SETTINGS_PIN_ALARM_REQUEST_CODE
            )
        }
    }

    fun launchLockScreen(
        context: Context,
        blockedPackage: String,
        isRelockExpiration: Boolean = false,
        isDownloaderBlock: Boolean = false,
        force: Boolean = false
    ) {
        if (LockQuizActivity.isVisible && !force) return

        val now = System.currentTimeMillis()
        if (!force && !isRelockExpiration &&
            blockedPackage == lastBlockedPackage &&
            now - lastLaunchMs < MIN_LAUNCH_INTERVAL_MS
        ) {
            return
        }
        lastLaunchMs = now
        lastBlockedPackage = blockedPackage

        val lockIntent = buildLockIntent(
            context = context,
            blockedPackage = blockedPackage,
            isRelockExpiration = isRelockExpiration,
            isDownloaderBlock = isDownloaderBlock
        )

        // Layer 1: Direct activity start (instant when Overlay/Accessibility or BAL grace is active)
        var directStarted = false
        try {
            context.startActivity(lockIntent)
            directStarted = true
        } catch (_: Exception) {
            directStarted = false
        }

        // Layer 2: Always post high-priority IMPORTANCE_HIGH / PRIORITY_MAX FullScreenIntent
        // notification pointing to LockQuizActivity (essential on Android Go where background
        // startActivity() is silently blocked without throwing an exception).
        val shouldPostFullScreenAlert = force ||
            isRelockExpiration ||
            isDownloaderBlock ||
            blockedPackage != lastAlertedPackage ||
            now - lastAlertMs >= MIN_FULLSCREEN_RETRIGGER_MS
        if (shouldPostFullScreenAlert) {
            postFullScreenLockNotification(
                context = context,
                lockIntent = lockIntent,
                blockedPackage = blockedPackage,
                isRelockExpiration = isRelockExpiration,
                isDownloaderBlock = isDownloaderBlock
            )
            lastAlertMs = now
            lastAlertedPackage = blockedPackage
        }

        // Layer 3: Exact AlarmClock fallback on Android Go when Overlay & Accessibility are unavailable
        val needsAndroidGoAlarmFallback = !directStarted ||
            !PermissionHelper.hasDirectBackgroundLaunchCapability(context)
        if (needsAndroidGoAlarmFallback) {
            triggerImmediateAlarmActivityLaunch(
                context = context,
                lockIntent = lockIntent,
                force = force || isRelockExpiration
            )
        }
    }

    /**
     * Called from LockQuizActivity.onResume() so any fallback alert notification or pending
     * immediate alarm trigger is cleaned up the instant the quiz screen is visible.
     */
    fun onLockScreenVisible(context: Context) {
        cancelLockAlert(context)
    }

    fun cancelLockAlert(context: Context) {
        lastBlockedPackage = null
        lastAlertedPackage = null
        lastAlertMs = 0L

        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(LOCK_ALERT_NOTIFICATION_ID)
        } catch (_: Exception) {
            // Ignore notification cancellation errors
        }

        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            cancelPendingActivityAlarm(alarmManager, context, LockQuizActivity::class.java, IMMEDIATE_LOCK_ALARM_REQUEST_CODE)
            cancelPendingActivityAlarm(alarmManager, context, SettingsPinLockActivity::class.java, SETTINGS_PIN_ALARM_REQUEST_CODE)
        } catch (_: Exception) {
            // Ignore alarm cancellation errors
        }
    }

    private fun cancelPendingActivityAlarm(
        alarmManager: AlarmManager,
        context: Context,
        activityClass: Class<*>,
        requestCode: Int
    ) {
        val dummyIntent = Intent(context, activityClass)
        val pendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            dummyIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    private fun createActivityPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent
    ): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
            PendingIntent.getActivity(context, requestCode, intent, flags, options)
        } else {
            PendingIntent.getActivity(context, requestCode, intent, flags)
        }
    }

    private fun triggerImmediateAlarmActivityLaunch(
        context: Context,
        lockIntent: Intent,
        force: Boolean,
        requestCode: Int = IMMEDIATE_LOCK_ALARM_REQUEST_CODE
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAlarmTriggerMs < MIN_ALARM_TRIGGER_INTERVAL_MS) return

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (!PermissionHelper.canScheduleExactAlarms(context)) return

        lastAlarmTriggerMs = now

        val activityPendingIntent = createActivityPendingIntent(
            context = context,
            requestCode = requestCode,
            intent = lockIntent
        )

        val showIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val showPendingIntent = PendingIntent.getActivity(
            context,
            IMMEDIATE_SHOW_INTENT_REQUEST_CODE,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            val triggerAt = now + 80L
            val clockInfo = AlarmManager.AlarmClockInfo(triggerAt, showPendingIntent)
            alarmManager.setAlarmClock(clockInfo, activityPendingIntent)
        } catch (_: SecurityException) {
            // Exact alarm permission unavailable on Android 12+ — FullScreenIntent notification still active
        } catch (_: Exception) {
            // Ignore OEM-specific AlarmManager failures
        }
    }

    fun postFullScreenLockNotification(
        context: Context,
        lockIntent: Intent,
        blockedPackage: String,
        isRelockExpiration: Boolean,
        isDownloaderBlock: Boolean,
        isSettingsPinLock: Boolean = false
    ) {
        ensureAlertChannel(context)

        val fullScreenPendingIntent = createActivityPendingIntent(
            context = context,
            requestCode = if (isSettingsPinLock) SETTINGS_PIN_ALERT_PENDING_INTENT_CODE else LOCK_ALERT_PENDING_INTENT_CODE,
            intent = lockIntent
        )

        val appLabel = resolveAppLabel(context, blockedPackage)
        val title = when {
            isSettingsPinLock -> "🛡️ Settings অভিভাবক পিনে লক আছে"
            isDownloaderBlock -> "⛔ ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে"
            isRelockExpiration -> "⏰ ৩০ মিনিট আনলক সময় শেষ!"
            else -> "🔒 $appLabel লক করা আছে"
        }
        val body = when {
            isSettingsPinLock -> "Android Settings খুলতে অভিভাবক পিন দিন — এখানে ট্যাপ করুন"
            isDownloaderBlock -> "ইউটিউব ভিডিও ডাউনলোডার ব্যবহার বন্ধ আছে"
            isRelockExpiration -> "আবার ব্যবহার করতে MCQ কুইজ দিন — এখানে ট্যাপ করুন"
            else -> "আনলক করতে MCQ কুইজ দিতে এখানে ট্যাপ করুন"
        }
        val actionLabel = if (isSettingsPinLock) "🔐 পিন দিন" else "📝 MCQ কুইজ দিন"

        val notification = NotificationCompat.Builder(context, LOCK_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lock_status)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .addAction(R.drawable.ic_lock_status, actionLabel, fullScreenPendingIntent)
            .build()

        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            // Cancel any stale alert first so Android fires a fresh full-screen / heads-up trigger
            nm.cancel(LOCK_ALERT_NOTIFICATION_ID)
            nm.notify(LOCK_ALERT_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
            // Ignore if notifications are revoked
        }
    }

    fun ensureAlertChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        // Remove legacy silent channel so existing Android Go installs upgrade cleanly
        try {
            if (nm.getNotificationChannel(LEGACY_SILENT_ALERT_CHANNEL_ID) != null) {
                nm.deleteNotificationChannel(LEGACY_SILENT_ALERT_CHANNEL_ID)
            }
        } catch (_: Exception) {
            // Ignore cleanup errors
        }

        if (nm.getNotificationChannel(LOCK_ALERT_CHANNEL_ID) != null) return

        val alertSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channel = NotificationChannel(
            LOCK_ALERT_CHANNEL_ID,
            "MCQ লক স্ক্রিন অ্যালার্ট",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "লক করা অ্যাপ খুললে বা ৩০ মিনিট সময় শেষ হলে কুইজ স্ক্রিন দেখায়"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 150L)
            setSound(alertSoundUri, audioAttrs)
            setBypassDnd(true)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun resolveAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            "অ্যাপ"
        }
    }
}
