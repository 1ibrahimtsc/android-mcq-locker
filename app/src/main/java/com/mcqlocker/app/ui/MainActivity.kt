package com.mcqlocker.app.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityMainBinding
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.util.PermissionHelper

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LockerRepository
    private val uiHandler = Handler(Looper.getMainLooper())

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshAll() }

    private val deviceAdminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshAll() }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatusCard()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "🔐 MCQ App Locker"

        repository = LockerRepository.getInstance(this)
        MonitorForegroundService.startOrUpdate(this)

        setupButtons()
    }

    override fun onResume() {
        super.onResume()
        MonitorForegroundService.startOrUpdate(this)
        refreshAll()
        uiHandler.post(ticker)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun setupButtons() {
        binding.btnTakeExam.setOnClickListener {
            startActivity(Intent(this, LockQuizActivity::class.java))
        }

        binding.btnStudyMode.setOnClickListener {
            if (!repository.getConfig().allowStudyMode) {
                Toast.makeText(this, "অভিভাবক পড়ার মোড বন্ধ রেখেছেন", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startActivity(Intent(this, StudyActivity::class.java))
        }

        binding.btnParentSettings.setOnClickListener {
            promptParentPin()
        }

        binding.btnPermAccessibility.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(this)
        }

        binding.btnPermOverlay.setOnClickListener {
            PermissionHelper.openOverlaySettings(this)
        }

        binding.btnPermUsage.setOnClickListener {
            PermissionHelper.openUsageAccessSettings(this)
        }

        binding.btnPermBattery.setOnClickListener {
            PermissionHelper.requestIgnoreBatteryOptimization(this)
        }

        binding.btnPermNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnPermAdmin.setOnClickListener {
            deviceAdminLauncher.launch(PermissionHelper.createDeviceAdminIntent(this))
        }
    }

    private fun refreshAll() {
        refreshStatusCard()
        refreshStatsCard()
        refreshPermissionsCard()
    }

    private fun refreshStatusCard() {
        val config = repository.getConfig()
        val remainingMs = repository.getRemainingUnlockMs()

        binding.btnStudyMode.visibility = if (config.allowStudyMode) View.VISIBLE else View.GONE

        if (!config.lockerEnabled) {
            binding.tvStatusBadge.text = "⏸️ লকার বন্ধ আছে"
            binding.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_mastered)
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.warning))
            binding.tvTimerHeadline.text = "অভিভাবক সেটিংস থেকে অ্যাপ লকার চালু করুন"
        } else if (remainingMs > 0L) {
            binding.tvStatusBadge.text = "🔓 আনলক আছে"
            binding.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_correct)
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.tvTimerHeadline.text =
                "বাকি সময়: ${MonitorForegroundService.formatRemainingTime(remainingMs)}"
        } else {
            binding.tvStatusBadge.text = "🔒 লক করা আছে"
            binding.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.danger))
            binding.tvTimerHeadline.text =
                "${config.quizSize}টি MCQ-তে ${config.passPercent}% পেলে ${config.unlockMinutes} মিনিট আনলক"
        }

        val ytText = if (config.blockYoutubeDownload) {
            "ইউটিউব ভিডিও ডাউনলোড বন্ধ"
        } else {
            "ইউটিউব ডাউনলোড ব্লক বন্ধ আছে"
        }
        binding.tvRuleSummary.text =
            "নির্বাচিত লক অ্যাপ: ${repository.getLockedPackages().size}টি · $ytText · " +
                "পরপর ${config.masteryStreakThreshold} বার সঠিক = ১ মাস আসবে না"
    }

    private fun refreshStatsCard() {
        val now = System.currentTimeMillis()
        val allQuestions = repository.getAllQuestions()
        val stats = repository.getQuestionStats()
        val retryQueue = repository.getRetryQueue()
        val history = repository.getHistory()

        val masteredForMonthCount = stats.values.count { it.isMuted(now) }
        val unseenCount = allQuestions.count { (stats[it.id]?.seen ?: 0) == 0 }
        val passedExams = history.count { it.passed }
        val passRate = if (history.isNotEmpty()) (passedExams * 100) / history.size else 0
        val ytBlocks = repository.getYoutubeDownloadBlockCount()

        binding.tvStatsBody.text = buildString {
            appendLine("• মোট প্রশ্ন ব্যাংক: ${allQuestions.size}টি (নতুন বাকি: ${unseenCount}টি)")
            appendLine("• 🏆 ১ মাসের জন্য মাস্টার্ড প্রশ্ন: ${masteredForMonthCount}টি")
            appendLine("• 🔁 ভুল করা প্রশ্ন (পরের এক্সামে আসবে): ${retryQueue.size}টি")
            appendLine("• 📝 মোট এক্সাম দিয়েছে: ${history.size}টি (পাস: ${passedExams}টি · ${passRate}%)")
            append("• ⛔ ইউটিউব ডাউনলোড আটকানো হয়েছে: ${ytBlocks} বার")
        }
    }

    private fun refreshPermissionsCard() {
        updatePermRow(
            PermissionHelper.isAccessibilityEnabled(this),
            binding.btnPermAccessibility
        )
        updatePermRow(
            PermissionHelper.isOverlayPermissionGranted(this),
            binding.btnPermOverlay
        )
        updatePermRow(
            PermissionHelper.isUsageStatsGranted(this),
            binding.btnPermUsage
        )
        updatePermRow(
            PermissionHelper.isBatteryOptimizationIgnored(this),
            binding.btnPermBattery
        )
        updatePermRow(
            PermissionHelper.isNotificationPermissionGranted(this),
            binding.btnPermNotification
        )
        updatePermRow(
            PermissionHelper.isDeviceAdminActive(this),
            binding.btnPermAdmin
        )
    }

    private fun updatePermRow(granted: Boolean, button: com.google.android.material.button.MaterialButton) {
        if (granted) {
            button.text = "✅ চালু"
            button.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            button.text = "চালু করুন"
            button.setTextColor(ContextCompat.getColor(this, R.color.danger))
        }
    }

    private fun promptParentPin() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "পিন লিখুন (ডিফল্ট: 1234)"
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("🔐 অভিভাবক পিন দিন")
            .setMessage("সেটিংস, অ্যাপ নির্বাচন ও প্রশ্ন ব্যাংক পরিবর্তন করতে পিন দিন।")
            .setView(input)
            .setPositiveButton("খুলুন") { _, _ ->
                val entered = input.text.toString().trim()
                val expected = repository.getConfig().parentPin
                if (entered == expected) {
                    startActivity(Intent(this, ParentSettingsActivity::class.java))
                } else {
                    Toast.makeText(this, "❌ ভুল পিন!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }
}
