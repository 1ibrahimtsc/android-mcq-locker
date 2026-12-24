package com.mcqlocker.app.ui

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityStudentLoginBinding
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.supabase.SupabaseManager
import kotlinx.coroutines.launch

/**
 * Student Email/Password authentication activity powered by Supabase Auth.
 * Persists the user's session across app restarts so `auth.uid()` is available for all RPC calls.
 */
class StudentLoginActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FINISH_ON_SUCCESS = "extra_finish_on_success"
    }

    private lateinit var binding: ActivityStudentLoginBinding
    private lateinit var repository: LockerRepository
    private var finishOnSuccess = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStudentLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "👤 শিক্ষার্থী লগইন"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        repository = LockerRepository.getInstance(this)
        finishOnSuccess = intent.getBooleanExtra(EXTRA_FINISH_ON_SUCCESS, false)

        setupListeners()
        refreshSessionState()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun setupListeners() {
        binding.btnStudentSignIn.setOnClickListener {
            val email = binding.etStudentEmail.text?.toString()?.trim().orEmpty()
            val password = binding.etStudentPassword.text?.toString().orEmpty()

            if (email.isEmpty() || !email.contains("@")) {
                showMessage("সঠিক ইমেইল লিখুন।", isError = true)
                return@setOnClickListener
            }
            if (password.length < 6) {
                showMessage("পাসওয়ার্ড কমপক্ষে ৬ অক্ষরের হতে হবে।", isError = true)
                return@setOnClickListener
            }
            if (!SupabaseManager.isConfigured()) {
                showMessage(
                    "local.properties-এ SUPABASE_URL এবং SUPABASE_ANON_KEY সেট করা নেই।",
                    isError = true
                )
                return@setOnClickListener
            }

            setBusy(true)
            showMessage("লগইন হচ্ছে...", isError = false)

            lifecycleScope.launch {
                val result = SupabaseManager.signInStudent(this@StudentLoginActivity, email, password)
                if (result.isSuccess) {
                    binding.etStudentPassword.setText("")
                    syncUnlockFromServer()
                    setBusy(false)
                    Toast.makeText(
                        this@StudentLoginActivity,
                        "✅ শিক্ষার্থী লগইন সফল হয়েছে!",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (finishOnSuccess) {
                        setResult(Activity.RESULT_OK)
                        finish()
                    } else {
                        refreshSessionState()
                        showMessage("✅ লগইন সফল! সেশন সংরক্ষিত হয়েছে।", isError = false)
                    }
                } else {
                    setBusy(false)
                    val err = result.exceptionOrNull()
                    showMessage(
                        err?.let { SupabaseManager.friendlyErrorMessage(it) }
                            ?: "লগইন ব্যর্থ হয়েছে।",
                        isError = true
                    )
                }
            }
        }

        binding.btnSyncUnlockNow.setOnClickListener {
            setBusy(true)
            lifecycleScope.launch {
                val synced = syncUnlockFromServer()
                setBusy(false)
                if (synced.isSuccess) {
                    val untilMs = synced.getOrNull()
                    val msg = if (untilMs != null && untilMs > System.currentTimeMillis()) {
                        val rem = MonitorForegroundService.formatRemainingTime(untilMs - System.currentTimeMillis())
                        "🔓 সার্ভার থেকে আনলক পাওয়া গেছে ($rem বাকি)।"
                    } else {
                        "🔒 সার্ভারে বর্তমানে কোনো সক্রিয় আনলক নেই (লক অবস্থায় আছে)।"
                    }
                    showMessage(msg, isError = false)
                } else {
                    val err = synced.exceptionOrNull()
                    showMessage(
                        err?.let { SupabaseManager.friendlyErrorMessage(it) }
                            ?: "সিঙ্ক করা যায়নি।",
                        isError = true
                    )
                }
            }
        }

        binding.btnClaimStudent.setOnClickListener {
            val code = binding.etLinkCode.text?.toString()?.trim().orEmpty()
            if (code.isEmpty()) {
                showMessage("অভিভাবকের দেওয়া লিংক কোড লিখুন।", isError = true)
                return@setOnClickListener
            }
            setBusy(true)
            lifecycleScope.launch {
                val res = SupabaseManager.claimStudent(this@StudentLoginActivity, code)
                setBusy(false)
                if (res.isSuccess) {
                    binding.etLinkCode.setText("")
                    showMessage("✅ শিক্ষার্থী প্রোফাইল সফলভাবে যুক্ত হয়েছে!", isError = false)
                } else {
                    val err = res.exceptionOrNull()
                    showMessage(
                        err?.let { SupabaseManager.friendlyErrorMessage(it) }
                            ?: "লিংক কোড কাজ করেনি।",
                        isError = true
                    )
                }
            }
        }

        binding.btnStudentSignOut.setOnClickListener {
            setBusy(true)
            lifecycleScope.launch {
                SupabaseManager.signOut(this@StudentLoginActivity)
                repository.clearRemoteExamCache()
                repository.forceLockNow()
                MonitorForegroundService.cancelRelockAlarm(this@StudentLoginActivity)
                MonitorForegroundService.startOrUpdate(this@StudentLoginActivity)
                setBusy(false)
                refreshSessionState()
                showMessage("সাইন আউট সম্পন্ন হয়েছে।", isError = false)
            }
        }
    }

    private fun refreshSessionState() {
        if (!SupabaseManager.isConfigured()) {
            binding.tvLoginStatusBadge.text = "⚠️ কনফিগার করা নেই"
            binding.tvLoginStatusBadge.setBackgroundResource(R.drawable.bg_badge_mastered)
            binding.tvLoginStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.warning))
            binding.loginFormGroup.visibility = View.VISIBLE
            binding.signedInActionsGroup.visibility = View.GONE
            showMessage("local.properties ফাইলে Supabase credentials যোগ করুন।", isError = true)
            return
        }

        setBusy(true)
        lifecycleScope.launch {
            val loggedIn = SupabaseManager.awaitSessionReady(this@StudentLoginActivity)
            val email = SupabaseManager.currentUserEmail(this@StudentLoginActivity)
            val uid = SupabaseManager.currentUserId(this@StudentLoginActivity)
            setBusy(false)

            if (loggedIn && !uid.isNullOrBlank()) {
                binding.tvLoginStatusBadge.text = "✅ লগইন করা আছে"
                binding.tvLoginStatusBadge.setBackgroundResource(R.drawable.bg_badge_correct)
                binding.tvLoginStatusBadge.setTextColor(
                    ContextCompat.getColor(this@StudentLoginActivity, R.color.success)
                )
                val shortUid = if (uid.length > 8) "${uid.take(8)}…" else uid
                binding.tvLoggedInInfo.text = buildString {
                    appendLine("ইমেইল: ${email ?: "Student"}")
                    append("User ID: $shortUid · Profile: ${repository.getEffectiveExamProfileId().take(8)}…")
                }
                binding.loginFormGroup.visibility = View.GONE
                binding.signedInActionsGroup.visibility = View.VISIBLE
            } else {
                binding.tvLoginStatusBadge.text = "🔒 লগইন করা নেই"
                binding.tvLoginStatusBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
                binding.tvLoginStatusBadge.setTextColor(
                    ContextCompat.getColor(this@StudentLoginActivity, R.color.danger)
                )
                binding.tvLoggedInInfo.text =
                    "শিক্ষার্থীর ইমেইল ও পাসওয়ার্ড দিয়ে লগইন করুন। একবার লগইন করলে অ্যাপ রিস্টার্ট হলেও সেশন সংরক্ষিত থাকবে।"
                binding.loginFormGroup.visibility = View.VISIBLE
                binding.signedInActionsGroup.visibility = View.GONE
            }
        }
    }

    private suspend fun syncUnlockFromServer(): Result<Long?> {
        val unlockResult = SupabaseManager.getUnlock(this)
        if (unlockResult.isSuccess) {
            val syncedMs = repository.syncUnlockedUntilMs(unlockResult.getOrNull())
            if (syncedMs > System.currentTimeMillis()) {
                MonitorForegroundService.scheduleRelockAlarm(this, syncedMs)
            } else {
                MonitorForegroundService.cancelRelockAlarm(this)
            }
            MonitorForegroundService.startOrUpdate(this)
        }
        return unlockResult
    }

    private fun setBusy(busy: Boolean) {
        binding.progressLogin.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnStudentSignIn.isEnabled = !busy
        binding.btnSyncUnlockNow.isEnabled = !busy
        binding.btnClaimStudent.isEnabled = !busy
        binding.btnStudentSignOut.isEnabled = !busy
    }

    private fun showMessage(text: String, isError: Boolean) {
        binding.tvLoginMessage.visibility = View.VISIBLE
        binding.tvLoginMessage.text = text
        binding.tvLoginMessage.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.danger else R.color.success)
        )
    }
}
