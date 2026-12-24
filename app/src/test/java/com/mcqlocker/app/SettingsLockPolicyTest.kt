package com.mcqlocker.app

import com.mcqlocker.app.service.SettingsLockPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLockPolicyTest {

    @Test
    fun `settings stays locked even when student exam unlock is active`() {
        val now = 10_000L
        // settingsPinUnlockedUntilMs = 0L simulates no Parent PIN entered (independent of exam unlock)
        assertTrue(
            SettingsLockPolicy.shouldLockSettings(
                packageName = "com.android.settings",
                lockerEnabled = true,
                settingsPinUnlockedUntilMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun `parent pin unlock window allows opening settings until expiration`() {
        val now = 10_000L
        val pinUnlockedUntil = now + 5 * 60_000L

        assertFalse(
            SettingsLockPolicy.shouldLockSettings(
                packageName = "com.android.settings",
                lockerEnabled = true,
                settingsPinUnlockedUntilMs = pinUnlockedUntil,
                nowMs = now + 60_000L
            )
        )

        // Immediately re-locks once the Parent PIN window expires
        assertTrue(
            SettingsLockPolicy.shouldLockSettings(
                packageName = "com.android.settings",
                lockerEnabled = true,
                settingsPinUnlockedUntilMs = pinUnlockedUntil,
                nowMs = pinUnlockedUntil
            )
        )
    }

    @Test
    fun `non-settings packages are not governed by settings pin policy`() {
        assertFalse(
            SettingsLockPolicy.shouldLockSettings(
                packageName = "com.google.android.youtube",
                lockerEnabled = true,
                settingsPinUnlockedUntilMs = 0L,
                nowMs = 10_000L
            )
        )
    }

    @Test
    fun `settings is not locked when locker is disabled by parent`() {
        assertFalse(
            SettingsLockPolicy.shouldLockSettings(
                packageName = "com.android.settings",
                lockerEnabled = false,
                settingsPinUnlockedUntilMs = 0L,
                nowMs = 10_000L
            )
        )
    }
}
