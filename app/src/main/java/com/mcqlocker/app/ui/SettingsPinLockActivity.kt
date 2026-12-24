package com.mcqlocker.app.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivitySettingsPinLockBinding
import com.mcqlocker.app.service.LockScreenLauncher
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.service.SettingsLockPolicy

/**
 * Lightweight Parent-PIN-only lock screen for `com.android.settings`.
 * Completely independent of the student's exam unlock timer so students cannot
 * tamper with Usage Access, Battery Unrestricted, Notifications, or Device Admin.
 */
class SettingsPinLockActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var isVisible: Boolean = false
            private set
    }

    private lateinit var binding: ActivitySettingsPinLockBinding
    private lateinit var repository: LockerRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        binding = ActivitySettingsPinLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = LockerRepository.getInstance(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goToHomeLauncher()
            }
        })

        binding.btnUnlockSettings.setOnClickListener {
            verifyPinAndUnlock()
        }

        binding.etSettingsParentPin.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                verifyPinAndUnlock()
                true
            } else {
                false
            }
        }

        binding.btnSettingsGoHome.setOnClickListener {
            goToHomeLauncher()
        }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        MonitorForegroundService.markForegroundPackage(packageName)
        LockScreenLauncher.onLockScreenVisible(this)

        if (repository.isSettingsPinUnlocked()) {
            finish()
        }
    }

    override fun onPause() {
        isVisible = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        LockScreenLauncher.onLockScreenVisible(this)
        binding.etSettingsParentPin.setText("")
        binding.tvPinError.visibility = View.GONE
    }

    private fun verifyPinAndUnlock() {
        val entered = binding.etSettingsParentPin.text?.toString()?.trim().orEmpty()
        val expected = repository.getConfig().parentPin

        if (entered != expected) {
            binding.tvPinError.text = "❌ ভুল অভিভাবক পিন! আবার চেষ্টা করুন।"
            binding.tvPinError.visibility = View.VISIBLE
            binding.etSettingsParentPin.setText("")
            return
        }

        hideSoftKeyboard()
        binding.tvPinError.visibility = View.GONE

        repository.grantSettingsPinUnlock(SettingsLockPolicy.DEFAULT_PIN_UNLOCK_MINUTES)
        LockScreenLauncher.cancelLockAlert(this)

        Toast.makeText(
            this,
            "🔓 Settings ${SettingsLockPolicy.DEFAULT_PIN_UNLOCK_MINUTES} মিনিটের জন্য আনলক হয়েছে",
            Toast.LENGTH_SHORT
        ).show()

        try {
            val settingsIntent = packageManager
                .getLaunchIntentForPackage(SettingsLockPolicy.ANDROID_SETTINGS_PACKAGE)
                ?: Intent(Settings.ACTION_SETTINGS)
            settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(settingsIntent)
        } catch (_: Exception) {
            // If Settings launcher fails, user can open Settings within the 5-minute window
        }
        finish()
    }

    private fun goToHomeLauncher() {
        hideSoftKeyboard()
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(homeIntent)
        finish()
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
        } catch (_: Exception) {
            // Ignore keyboard cleanup errors
        }
    }
}
