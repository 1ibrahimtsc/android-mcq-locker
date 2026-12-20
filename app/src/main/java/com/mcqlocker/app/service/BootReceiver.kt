package com.mcqlocker.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mcqlocker.app.data.LockerRepository

/**
 * Restarts monitoring and enforces locked state after device reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val repo = LockerRepository.getInstance(context)
            // Always start locked after phone reboot
            repo.forceLockNow()
            MonitorForegroundService.startOrUpdate(context)
        }
    }
}
