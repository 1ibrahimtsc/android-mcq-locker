package com.mcqlocker.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Triggered by AlarmManager the exact moment the 30-minute unlock window expires.
 */
class RelockAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        MonitorForegroundService.startOrUpdate(context)
        LockerAccessibilityService.enforceLockNowIfForegroundLocked(context)
    }
}
