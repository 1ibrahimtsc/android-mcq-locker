package com.mcqlocker.app.service

/**
 * Pure-Kotlin decision policy for protecting Android Settings (`com.android.settings`)
 * behind the Parent PIN, completely independent of the student's exam unlock timer.
 */
object SettingsLockPolicy {

    const val ANDROID_SETTINGS_PACKAGE = "com.android.settings"
    const val DEFAULT_PIN_UNLOCK_MINUTES = 5
    const val INITIAL_SETUP_GRACE_MINUTES = 2

    fun isSettingsPackage(packageName: String?): Boolean {
        return packageName == ANDROID_SETTINGS_PACKAGE
    }

    /**
     * Returns true when [packageName] must be blocked behind the Parent PIN screen.
     * Deliberately ignores the student's exam unlock state so passing an exam never unlocks Settings.
     */
    fun shouldLockSettings(
        packageName: String?,
        lockerEnabled: Boolean,
        settingsPinUnlockedUntilMs: Long,
        nowMs: Long
    ): Boolean {
        if (!lockerEnabled) return false
        if (!isSettingsPackage(packageName)) return false
        return settingsPinUnlockedUntilMs <= nowMs
    }
}
