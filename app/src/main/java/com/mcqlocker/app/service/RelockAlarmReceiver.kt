package com.mcqlocker.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.mcqlocker.app.data.LockerRepository

/**
 * Triggered by AlarmManager the exact moment the 30-minute unlock window expires.
 * Works on Samsung Galaxy A03 Core (Android Go Edition) WITHOUT Accessibility or Overlay
 * by detecting the active app via UsageStatsManager and launching LockQuizActivity over it.
 */
class RelockAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mcqlocker:relock_alarm")?.apply {
                acquire(5_000L)
            }
        } catch (_: Exception) {
            null
        }

        try {
            // Wake/update foreground service immediately so countdown resets to Locked
            MonitorForegroundService.startOrUpdate(
                context,
                MonitorForegroundService.ACTION_RELOCK_EXPIRED
            )

            val repo = LockerRepository.getInstance(context)
            val config = repo.getConfig()
            if (!config.lockerEnabled || repo.isCurrentlyUnlocked()) return

            // Detect currently running app via Accessibility (if present) OR UsageStatsManager (Android Go)
            val fgPkg = MonitorForegroundService.detectCurrentForegroundPackage(context)
            if (fgPkg != null && repo.isAppLocked(fgPkg)) {
                LockScreenLauncher.launchLockScreen(
                    context = context,
                    blockedPackage = fgPkg,
                    isRelockExpiration = true,
                    force = true
                )
            }
        } finally {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (_: Exception) {
                // Ignore wake lock release errors
            }
        }
    }
}
