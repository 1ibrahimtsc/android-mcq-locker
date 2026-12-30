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
import androidx.lifecycle.lifecycleScope
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityMainBinding
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.service.SettingsLockPolicy
import com.mcqlocker.app.supabase.SupabaseManager
import com.mcqlocker.app.util.PermissionHelper
import kotlinx.coroutines.launch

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
        MonitorForegroundService.markForegroundPackage(packageName)
        MonitorForegroundService.startOrUpdate(this)
        refreshAll()
        syncSupabaseSessionAndUnlock()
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

        binding.btnParentDashboard.setOnClickListener {
            promptParentPin(
                message = "অভিভাবক ড্যাশবোর্ড (শ্রেণি, বিষয়, অধ্যায় ও ওভাররাইড) খুলতে পিন দিন।"
            ) {
                startActivity(Intent(this, ParentDashboardActivity::class.java))
            }
        }

        binding.btnStudentAuthAction.setOnClickListener {
            startActivity(Intent(this, StudentLoginActivity::class.java))
        }

        binding.btnLastExamResult.setOnClickListener {
            val attemptId = repository.getLastCompletedAttemptId() ?: return@setOnClickListener
            val intent = Intent(this, LockQuizActivity::class.java).apply {
                putExtra(LockQuizActivity.EXTRA_VIEW_RESULT_ATTEMPT_ID, attemptId)
            }
            startActivity(intent)
        }

        binding.btnPermAccessibility.setOnClickListener {
            runWithSettingsAccess {
                if (PermissionHelper.isAndroidGoOrLowRam(this) &&
                    !PermissionHelper.isAccessibilityEnabled(this)
                ) {
                    Toast.makeText(
                        this,
                        "Android Go ফোনে Accessibility বাধ্যতামূলক নয় — Usage Data Access দিয়েই অ্যাপ লক কাজ করবে।",
                        Toast.LENGTH_LONG
                    ).show()
                }
                if (!PermissionHelper.openAccessibilitySettings(this)) {
                    Toast.makeText(this, "এই ফোনে Accessibility সেটিংস পাওয়া যায়নি (ঐচ্ছিক)।", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnPermOverlay.setOnClickListener {
            runWithSettingsAccess {
                if (PermissionHelper.isAndroidGoOrLowRam(this) &&
                    !PermissionHelper.isOverlayPermissionGranted(this)
                ) {
                    Toast.makeText(
                        this,
                        "Android Go ফোনে Overlay বাধ্যতামূলক নয় — Usage Data Access ও Foreground Service দিয়েই লক কাজ করবে।",
                        Toast.LENGTH_LONG
                    ).show()
                }
                if (!PermissionHelper.openOverlaySettings(this)) {
                    Toast.makeText(this, "এই ফোনে Overlay ফিচার সাপোর্ট করে না (ঐচ্ছিক)।", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnPermUsage.setOnClickListener {
            runWithSettingsAccess {
                if (!PermissionHelper.openUsageAccessSettings(this)) {
                    Toast.makeText(this, "Settings থেকে Usage Data Access চালু করুন", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnPermBattery.setOnClickListener {
            runWithSettingsAccess {
                PermissionHelper.requestIgnoreBatteryOptimization(this)
            }
        }

        binding.btnPermNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !PermissionHelper.isNotificationPermissionGranted(this)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                runWithSettingsAccess {
                    PermissionHelper.openNotificationSettings(this)
                }
            }
        }

        binding.btnPermAdmin.setOnClickListener {
            runWithSettingsAccess {
                deviceAdminLauncher.launch(PermissionHelper.createDeviceAdminIntent(this))
            }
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
        binding.btnLastExamResult.visibility =
            if (repository.getLastCompletedAttemptId() != null) View.VISIBLE else View.GONE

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
            "নির্বাচিত লক অ্যাপ: ${repository.getLockedPackages().size}টি · Settings পিন লক · $ytText"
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
        val usageGranted = PermissionHelper.isUsageStatsGranted(this)
        val batteryGranted = PermissionHelper.isBatteryOptimizationIgnored(this)
        val notifGranted = PermissionHelper.isNotificationPermissionGranted(this)
        val adminActive = PermissionHelper.isDeviceAdminActive(this)
        val accEnabled = PermissionHelper.isAccessibilityEnabled(this)
        val overlayGranted = PermissionHelper.isOverlayPermissionGranted(this)
        val coreReady = PermissionHelper.isCoreSetupReady(this)

        if (coreReady && accEnabled && overlayGranted) {
            binding.tvSetupSummary.text = "✅ সম্পূর্ণ সুরক্ষা প্রস্তুত (Accessibility + Overlay + Usage Access চালু)"
            binding.tvSetupSummary.setBackgroundResource(R.drawable.bg_badge_correct)
            binding.tvSetupSummary.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else if (coreReady) {
            binding.tvSetupSummary.text =
                "✅ Android Go মোড প্রস্তুত! Usage Data Access ও Foreground Service দিয়ে অ্যাপ লক এবং ৩০ মিনিট রিলক চালু আছে।"
            binding.tvSetupSummary.setBackgroundResource(R.drawable.bg_badge_correct)
            binding.tvSetupSummary.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvSetupSummary.text =
                "⚠️ অ্যাপ লক চালু রাখতে ১–৩ নম্বর অনুমতি (Usage Data Access, Battery Unrestricted, Notification) চালু করুন।"
            binding.tvSetupSummary.setBackgroundResource(R.drawable.bg_badge_mastered)
            binding.tvSetupSummary.setTextColor(ContextCompat.getColor(this, R.color.warning))
        }

        updateRequiredPermRow(usageGranted, binding.btnPermUsage)
        updateRequiredPermRow(batteryGranted, binding.btnPermBattery)
        updateRequiredPermRow(notifGranted, binding.btnPermNotification)
        updateOptionalPermRow(adminActive, binding.btnPermAdmin, "ঐচ্ছিক")
        updateOptionalPermRow(accEnabled, binding.btnPermAccessibility, "Android Go / ঐচ্ছিক")
        updateOptionalPermRow(overlayGranted, binding.btnPermOverlay, "Android Go / ঐচ্ছিক")
    }

    private fun updateRequiredPermRow(
        granted: Boolean,
        button: com.google.android.material.button.MaterialButton
    ) {
        if (granted) {
            button.text = "✅ চালু"
            button.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            button.text = "চালু করুন"
            button.setTextColor(ContextCompat.getColor(this, R.color.danger))
        }
    }

    private fun updateOptionalPermRow(
        granted: Boolean,
        button: com.google.android.material.button.MaterialButton,
        optionalLabel: String
    ) {
        if (granted) {
            button.text = "✅ চালু"
            button.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            button.text = optionalLabel
            button.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun syncSupabaseSessionAndUnlock() {
        if (!SupabaseManager.isConfigured()) {
            binding.tvStudentAuthStatus.text = "⚠️ local.properties-এ Supabase কনফিগার করা নেই"
            binding.btnStudentAuthAction.text = "সেটআপ"
            return
        }

        lifecycleScope.launch {
            val loggedIn = SupabaseManager.awaitSessionReady(this@MainActivity)
            val email = SupabaseManager.currentUserEmail(this@MainActivity)

            if (loggedIn) {
                binding.tvStudentAuthStatus.text = "✅ লগইন আছে: ${email ?: "Student"}"
                binding.tvStudentAuthStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.success)
                )
                binding.btnStudentAuthAction.text = "অ্যাকাউন্ট"

                val studyCtxResult = SupabaseManager.loadStudentStudyContext(this@MainActivity)
                if (studyCtxResult.isSuccess) {
                    val ctx = studyCtxResult.getOrThrow()
                    val assignedNote = if (ctx.assignedChapterIds.isNotEmpty()) {
                        "\n🎯 নির্বাচিত অধ্যায়: ${ctx.assignedChapterIds.size}টি"
                    } else {
                        "\n🌐 সব অধ্যায় (ডিফল্ট)"
                    }
                    binding.tvStudentAuthStatus.text =
                        "✅ ${ctx.student.fullName} (${ctx.className}) · ${email ?: "Student"}$assignedNote"
                } else {
                    val errMsg = (studyCtxResult.exceptionOrNull()?.message ?: "").lowercase()
                    if (errMsg.contains("student not found")) {
                        binding.tvStudentAuthStatus.text =
                            "⚠️ ${email ?: "Student"} — কোনো শিক্ষার্থী প্রোফাইলে যুক্ত নেই (লিংক কোড দিন)"
                        binding.tvStudentAuthStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.warning)
                        )
                    }
                }

                val unlockResult = SupabaseManager.getUnlock(this@MainActivity)
                if (unlockResult.isSuccess) {
                    val syncedUntilMs = repository.syncUnlockedUntilMs(unlockResult.getOrNull())
                    if (syncedUntilMs > System.currentTimeMillis()) {
                        MonitorForegroundService.scheduleRelockAlarm(
                            this@MainActivity,
                            syncedUntilMs
                        )
                    } else {
                        MonitorForegroundService.cancelRelockAlarm(this@MainActivity)
                    }
                    MonitorForegroundService.startOrUpdate(this@MainActivity)
                    refreshStatusCard()
                }
            } else {
                binding.tvStudentAuthStatus.text = "⚠️ এক্সাম দিতে শিক্ষার্থী লগইন করুন"
                binding.tvStudentAuthStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.danger)
                )
                binding.btnStudentAuthAction.text = "লগইন"
            }
        }
    }

    /**
     * Allows frictionless Settings navigation during first-time setup before core permissions
     * are granted; once core setup is complete, requires Parent PIN so students cannot open
     * Android Settings through the setup checklist buttons.
     */
    private fun runWithSettingsAccess(openSettingsAction: () -> Unit) {
        if (!PermissionHelper.isCoreSetupReady(this)) {
            repository.grantSettingsPinUnlock(SettingsLockPolicy.INITIAL_SETUP_GRACE_MINUTES)
            openSettingsAction()
            return
        }
        if (repository.isSettingsPinUnlocked()) {
            openSettingsAction()
            return
        }
        promptParentPin(
            message = "Android Settings খুলতে অভিভাবক পিন দিন (৫ মিনিটের জন্য আনলক হবে)।"
        ) {
            repository.grantSettingsPinUnlock(SettingsLockPolicy.DEFAULT_PIN_UNLOCK_MINUTES)
            openSettingsAction()
        }
    }

    private fun promptParentPin(
        message: String = "সেটিংস, অ্যাপ নির্বাচন ও প্রশ্ন ব্যাংক পরিবর্তন করতে পিন দিন।",
        onVerified: () -> Unit = {
            startActivity(Intent(this, ParentSettingsActivity::class.java))
        }
    ) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "পিন লিখুন (ডিফল্ট: 1234)"
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("🔐 অভিভাবক পিন দিন")
            .setMessage(message)
            .setView(input)
            .setPositiveButton("খুলুন") { _, _ ->
                val entered = input.text.toString().trim()
                val expected = repository.getConfig().parentPin
                if (entered == expected) {
                    onVerified()
                } else {
                    Toast.makeText(this, "❌ ভুল পিন!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }
}
