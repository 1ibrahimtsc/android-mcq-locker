package com.mcqlocker.app.service

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Optional Device Admin receiver to protect MCQ App Locker from casual uninstallation by kids.
 */
class LockerDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Toast.makeText(context, "✅ আনইনস্টল সুরক্ষা চালু হয়েছে", Toast.LENGTH_SHORT).show()
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Toast.makeText(context, "⚠️ আনইনস্টল সুরক্ষা বন্ধ করা হয়েছে", Toast.LENGTH_SHORT).show()
    }
}
