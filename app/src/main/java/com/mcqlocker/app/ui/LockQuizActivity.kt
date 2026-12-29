package com.mcqlocker.app.ui

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityLockQuizBinding
import com.mcqlocker.app.databinding.ItemReviewCardBinding
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.model.QuizHistoryRecord
import com.mcqlocker.app.service.LockScreenLauncher
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.supabase.QuestionTypes
import com.mcqlocker.app.supabase.RemoteActiveExamSession
import com.mcqlocker.app.supabase.RemoteAnswer
import com.mcqlocker.app.supabase.RemoteExamQuestion
import com.mcqlocker.app.supabase.RemoteExamResult
import com.mcqlocker.app.supabase.RemoteExamReviewItem
import com.mcqlocker.app.supabase.SupabaseManager
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Full-screen RPC-powered Exam & Server-Graded Result Review screen.
 *
 * Connects to Supabase production v2 RPCs (no direct table access for students):
 * - get_unlock("android_locker")
 * - start_exam(p_profile)
 * - submit_exam(p_attempt, p_answers)
 * - get_result(p_attempt)
 *
 * Supports `mcq`, `true_false`, and `fill_blank` JSONB question formats.
 */
class LockQuizActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
        const val EXTRA_RELOCK_EXPIRED = "extra_relock_expired"
        const val EXTRA_IS_DOWNLOADER_BLOCK = "extra_is_downloader_block"
        const val EXTRA_VIEW_RESULT_ATTEMPT_ID = "extra_view_result_attempt_id"

        private const val FILTER_ALL = 0
        private const val FILTER_WRONG = 1
        private const val FILTER_CORRECT = 2

        @Volatile
        var isVisible: Boolean = false
            private set
    }

    private lateinit var binding: ActivityLockQuizBinding
    private lateinit var repository: LockerRepository

    private var config: LockerConfig = LockerConfig()
    private var blockedPackage: String? = null
    private var isRelockExpired = false
    private var isDownloaderBlock = false
    private var viewResultAttemptId: String? = null

    private var session: RemoteActiveExamSession? = null
    private var currentIndex = 0
    private var questionShownAtMs = 0L
    private var isUpdatingFillBlankProgrammatically = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val waitTicker = object : Runnable {
        override fun run() {
            updateNextButtonState()
            handler.postDelayed(this, 250L)
        }
    }

    private val reviewAdapter = ReviewAdapter()
    private var activeReviewFilter = FILTER_ALL
    private var currentResult: RemoteExamResult? = null

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            beginExamFlow()
        } else {
            showAuthRequiredState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure lock quiz screen appears cleanly even when screen is dimming/locked (Android Go)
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

        binding = ActivityLockQuizBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = LockerRepository.getInstance(this)
        config = repository.getConfig()
        blockedPackage = intent.getStringExtra(EXTRA_BLOCKED_PACKAGE)
        isRelockExpired = intent.getBooleanExtra(EXTRA_RELOCK_EXPIRED, false)
        isDownloaderBlock = intent.getBooleanExtra(EXTRA_IS_DOWNLOADER_BLOCK, false)
        viewResultAttemptId = intent.getStringExtra(EXTRA_VIEW_RESULT_ATTEMPT_ID)

        tts = TextToSpeech(this, this)

        binding.rvResultReviews.layoutManager = LinearLayoutManager(this)
        binding.rvResultReviews.adapter = reviewAdapter

        // Prevent bypassing lock screen with Back button -> go to Android Home instead
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!viewResultAttemptId.isNullOrBlank()) {
                    finish()
                } else {
                    goToHomeLauncher()
                }
            }
        })

        setupHeader()
        setupListeners()

        val attemptToView = viewResultAttemptId
        if (!attemptToView.isNullOrBlank()) {
            loadResultFromServer(attemptToView)
        } else {
            beginExamFlow()
        }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        MonitorForegroundService.markForegroundPackage(packageName)
        LockScreenLauncher.onLockScreenVisible(this)

        // If user tapped a stale alert notification after already unlocking, close cleanly
        if (viewResultAttemptId.isNullOrBlank() &&
            !blockedPackage.isNullOrBlank() &&
            !isDownloaderBlock &&
            currentResult == null &&
            repository.isCurrentlyUnlocked()
        ) {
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
        val pkg = intent.getStringExtra(EXTRA_BLOCKED_PACKAGE)
        isRelockExpired = intent.getBooleanExtra(EXTRA_RELOCK_EXPIRED, false)
        isDownloaderBlock = intent.getBooleanExtra(EXTRA_IS_DOWNLOADER_BLOCK, false)
        if (!pkg.isNullOrBlank()) {
            blockedPackage = pkg
            setupHeader()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(waitTicker)
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            tts?.setSpeechRate(0.85f)
            ttsReady = true
        }
    }

    private fun setupHeader() {
        config = repository.getConfig()
        val appLabel = blockedPackage?.let { pkg ->
            try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                null
            }
        }

        binding.tvLockHeaderTitle.text = when {
            !viewResultAttemptId.isNullOrBlank() -> "📋 পরীক্ষার ফলাফল ও রিভিউ"
            isDownloaderBlock -> "⛔ ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে"
            isRelockExpired && !appLabel.isNullOrBlank() -> "⏰ সময় শেষ! $appLabel লক করা হয়েছে"
            !appLabel.isNullOrBlank() -> "🔒 $appLabel লক করা আছে"
            else -> "🔐 MCQ এক্সাম লকার"
        }

        binding.tvLockHeaderSubtitle.text = when {
            !viewResultAttemptId.isNullOrBlank() -> "সার্ভার-যাচাইকৃত স্কোর এবং প্রতিটি প্রশ্নের ব্যাখ্যা"
            isDownloaderBlock -> "ইউটিউব ভিডিও ডাউনলোডার অ্যাপ ব্যবহার নিষিদ্ধ · হোম স্ক্রিনে ফিরে যান"
            else -> "সার্ভারের পরীক্ষায় পাস করলে স্বয়ংক্রিয়ভাবে আনলক সময় পাওয়া যাবে"
        }
    }

    private fun setupListeners() {
        binding.btnPrevQuestion.setOnClickListener {
            if (currentIndex > 0) {
                hideSoftKeyboard()
                currentIndex--
                renderCurrentQuestion()
            }
        }

        binding.btnNextQuestion.setOnClickListener {
            onNextOrSubmitClicked()
        }

        binding.btnGoHomeFromQuiz.setOnClickListener {
            goToHomeLauncher()
        }

        binding.btnStatusGoHome.setOnClickListener {
            if (!viewResultAttemptId.isNullOrBlank()) {
                finish()
            } else {
                goToHomeLauncher()
            }
        }

        binding.etFillBlankAnswer.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isUpdatingFillBlankProgrammatically) return
                val q = currentQuestion() ?: return
                if (q.questionType == QuestionTypes.FILL_BLANK) {
                    val sSession = session ?: return
                    sSession.answers[q.questionId] = RemoteAnswer(textValue = s?.toString().orEmpty())
                    updateNextButtonState()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnFilterAll.setOnClickListener {
            activeReviewFilter = FILTER_ALL
            applyReviewFilter()
        }
        binding.btnFilterWrong.setOnClickListener {
            activeReviewFilter = FILTER_WRONG
            applyReviewFilter()
        }
        binding.btnFilterCorrect.setOnClickListener {
            activeReviewFilter = FILTER_CORRECT
            applyReviewFilter()
        }

        binding.btnResultAction.setOnClickListener {
            val res = currentResult ?: return@setOnClickListener
            if (!viewResultAttemptId.isNullOrBlank()) {
                finish()
                return@setOnClickListener
            }
            if (res.status != "completed") {
                loadResultFromServer(res.attemptId)
                return@setOnClickListener
            }
            val now = System.currentTimeMillis()
            val unlockedUntilMs = res.unlockedUntilMs
            if (res.passed && unlockedUntilMs != null && unlockedUntilMs > now) {
                openUnlockedAppAndFinish()
            } else if (res.passed) {
                // Passed, but server returned null unlocked_until (e.g. daily limit reached)
                goToHomeLauncher()
            } else {
                // Failed -> try starting a new exam (server enforces cooldown if configured)
                currentResult = null
                repository.saveRemoteActiveSession(null)
                beginExamFlow()
            }
        }
    }

    // ---------- Remote Supabase Exam Flow ----------

    private fun beginExamFlow() {
        handler.removeCallbacks(waitTicker)
        config = repository.getConfig()

        if (isDownloaderBlock) {
            showStatusView(
                loading = false,
                title = "⛔ ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে",
                message = "ইউটিউব ভিডিও ডাউনলোডার অ্যাপ ব্যবহার নিষিদ্ধ। হোম স্ক্রিনে ফিরে যান।",
                actionText = null,
                action = null
            )
            return
        }

        if (!SupabaseManager.isConfigured()) {
            showStatusView(
                loading = false,
                title = "⚠️ সার্ভার কনফিগার করা নেই",
                message = "local.properties ফাইলে SUPABASE_URL এবং SUPABASE_ANON_KEY যোগ করে বিল্ড করুন।",
                actionText = null,
                action = null
            )
            return
        }

        showStatusView(
            loading = true,
            title = "প্রশ্ন লোড হচ্ছে...",
            message = "সার্ভার থেকে আনলক স্ট্যাটাস ও পরীক্ষা যাচাই করা হচ্ছে।",
            actionText = null,
            action = null
        )

        lifecycleScope.launch {
            val loggedIn = SupabaseManager.awaitSessionReady(this@LockQuizActivity)
            if (!loggedIn) {
                showAuthRequiredState()
                return@launch
            }

            // 1. Check authoritative server unlock via get_unlock("android_locker")
            val unlockCheck = SupabaseManager.getUnlock(this@LockQuizActivity)
            if (unlockCheck.isSuccess) {
                val syncedMs = repository.syncUnlockedUntilMs(unlockCheck.getOrNull())
                if (syncedMs > System.currentTimeMillis()) {
                    MonitorForegroundService.scheduleRelockAlarm(this@LockQuizActivity, syncedMs)
                    MonitorForegroundService.startOrUpdate(this@LockQuizActivity)
                    LockScreenLauncher.cancelLockAlert(this@LockQuizActivity)
                    if (!blockedPackage.isNullOrBlank()) {
                        openUnlockedAppAndFinish()
                        return@launch
                    }
                } else {
                    MonitorForegroundService.cancelRelockAlarm(this@LockQuizActivity)
                    MonitorForegroundService.startOrUpdate(this@LockQuizActivity)
                }
            }

            // 2. Start or resume active exam via start_exam(p_profile)
            val profileId = repository.getEffectiveExamProfileId()
            val startResult = SupabaseManager.startExam(this@LockQuizActivity, profileId)
            if (startResult.isFailure) {
                val err = startResult.exceptionOrNull()
                val friendly = err?.let { SupabaseManager.friendlyErrorMessage(it) }
                    ?: "পরীক্ষা শুরু করা যায়নি।"
                val needsLoginLink = (err?.message ?: "").lowercase().contains("student not found")

                showStatusView(
                    loading = false,
                    title = "⚠️ পরীক্ষা শুরু করা যায়নি",
                    message = friendly,
                    actionText = if (needsLoginLink) "👤 শিক্ষার্থী অ্যাকাউন্ট / লিংক কোড" else "🔄 আবার চেষ্টা করুন",
                    action = {
                        if (needsLoginLink) {
                            openStudentLogin()
                        } else {
                            beginExamFlow()
                        }
                    }
                )
                return@launch
            }

            val serverSession = startResult.getOrThrow()
            // Restore locally saved draft answers if resuming the exact same attempt_id
            val localDraft = repository.getRemoteActiveSession()
            if (localDraft != null && localDraft.attemptId == serverSession.attemptId) {
                serverSession.answers.putAll(localDraft.answers)
            }

            session = serverSession
            repository.saveRemoteActiveSession(serverSession)

            val firstUnanswered = serverSession.questions.indexOfFirst { q ->
                val ans = serverSession.answers[q.questionId]
                ans == null || !ans.isAnswered(q.questionType)
            }
            currentIndex = if (firstUnanswered >= 0) firstUnanswered else 0
            showQuizView()
            renderCurrentQuestion()
        }
    }

    private fun submitCurrentExam() {
        val activeSession = session ?: return
        handler.removeCallbacks(waitTicker)
        hideSoftKeyboard()
        repository.saveRemoteActiveSession(activeSession)

        showStatusView(
            loading = true,
            title = "উত্তর যাচাই করা হচ্ছে...",
            message = "সার্ভারে আপনার উত্তর জমা দেওয়া হচ্ছে। অনুগ্রহ করে অপেক্ষা করুন।",
            actionText = null,
            action = null
        )

        lifecycleScope.launch {
            val submitResult = SupabaseManager.submitExam(
                context = this@LockQuizActivity,
                attemptId = activeSession.attemptId,
                questions = activeSession.questions,
                answers = activeSession.answers
            )

            if (submitResult.isFailure) {
                val err = submitResult.exceptionOrNull()
                val friendly = err?.let { SupabaseManager.friendlyErrorMessage(it) }
                    ?: "উত্তর জমা দেওয়া যায়নি।"
                showStatusView(
                    loading = false,
                    title = "❌ উত্তর জমা দেওয়া যায়নি",
                    message = friendly,
                    actionText = "🔄 আবার জমা দিন",
                    action = { submitCurrentExam() }
                )
                return@launch
            }

            val examResult = submitResult.getOrThrow()
            handleCompletedExamResult(activeSession, examResult)
        }
    }

    private fun handleCompletedExamResult(
        activeSession: RemoteActiveExamSession,
        result: RemoteExamResult
    ) {
        repository.saveLastCompletedAttempt(activeSession.attemptId, activeSession.questions)
        repository.saveRemoteActiveSession(null)

        val correctCount = result.review.count { it.isCorrect }
        val totalCount = result.review.size.coerceAtLeast(activeSession.questions.size)
        if (result.status == "completed") {
            repository.appendHistory(
                QuizHistoryRecord(
                    timestampMs = System.currentTimeMillis(),
                    correctCount = correctCount,
                    totalCount = totalCount,
                    percent = result.score.roundToInt(),
                    passed = result.passed
                )
            )
        }

        // Sync server-granted unlock timestamp immediately into LockerRepository & AlarmManager
        val now = System.currentTimeMillis()
        val serverUnlockedUntil = result.unlockedUntilMs
        if (result.passed && serverUnlockedUntil != null && serverUnlockedUntil > now) {
            repository.syncUnlockedUntilMs(serverUnlockedUntil, now)
            MonitorForegroundService.scheduleRelockAlarm(this, serverUnlockedUntil)
            MonitorForegroundService.startOrUpdate(this)
            LockScreenLauncher.cancelLockAlert(this)
        }

        showResultView(result)
    }

    private fun loadResultFromServer(attemptId: String) {
        handler.removeCallbacks(waitTicker)
        showStatusView(
            loading = true,
            title = "ফলাফল লোড হচ্ছে...",
            message = "সার্ভার থেকে পরীক্ষার ফলাফল ও রিভিউ আনা হচ্ছে।",
            actionText = null,
            action = null
        )

        lifecycleScope.launch {
            val loggedIn = SupabaseManager.awaitSessionReady(this@LockQuizActivity)
            if (!loggedIn) {
                showAuthRequiredState()
                return@launch
            }

            val cachedQuestions = session?.takeIf { it.attemptId == attemptId }?.questions
                ?: repository.getCachedQuestionsForAttempt(attemptId)

            val res = SupabaseManager.getResult(
                context = this@LockQuizActivity,
                attemptId = attemptId,
                questions = cachedQuestions
            )

            if (res.isFailure) {
                val err = res.exceptionOrNull()
                showStatusView(
                    loading = false,
                    title = "⚠️ ফলাফল পাওয়া যায়নি",
                    message = err?.let { SupabaseManager.friendlyErrorMessage(it) }
                        ?: "ফলাফল লোড করা যায়নি।",
                    actionText = "🔄 আবার চেষ্টা করুন",
                    action = { loadResultFromServer(attemptId) }
                )
                return@launch
            }

            showResultView(res.getOrThrow())
        }
    }

    // ---------- View State Helpers ----------

    private fun showStatusView(
        loading: Boolean,
        title: String,
        message: String,
        actionText: String?,
        action: (() -> Unit)?
    ) {
        binding.statusStateContainer.visibility = View.VISIBLE
        binding.quizContainer.visibility = View.GONE
        binding.resultContainer.visibility = View.GONE

        binding.progressExamLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.tvStatusStateTitle.text = title
        binding.tvStatusStateMessage.text = message

        if (!actionText.isNullOrBlank() && action != null) {
            binding.btnStatusPrimaryAction.visibility = View.VISIBLE
            binding.btnStatusPrimaryAction.text = actionText
            binding.btnStatusPrimaryAction.setOnClickListener { action() }
        } else {
            binding.btnStatusPrimaryAction.visibility = View.GONE
        }
    }

    private fun showAuthRequiredState() {
        showStatusView(
            loading = false,
            title = "🔐 শিক্ষার্থী লগইন প্রয়োজন",
            message = "পরীক্ষা শুরু করতে প্রথমে শিক্ষার্থীর Supabase অ্যাকাউন্টে ইমেইল ও পাসওয়ার্ড দিয়ে লগইন করুন।",
            actionText = "👤 শিক্ষার্থী লগইন করুন",
            action = { openStudentLogin() }
        )
    }

    private fun openStudentLogin() {
        val intent = Intent(this, StudentLoginActivity::class.java).apply {
            putExtra(StudentLoginActivity.EXTRA_FINISH_ON_SUCCESS, true)
        }
        loginLauncher.launch(intent)
    }

    private fun showQuizView() {
        binding.statusStateContainer.visibility = View.GONE
        binding.quizContainer.visibility = View.VISIBLE
        binding.resultContainer.visibility = View.GONE
    }

    // ---------- Question Rendering (MCQ, True/False, Fill-in-the-Blank) ----------

    private fun currentQuestion(): RemoteExamQuestion? {
        return session?.questions?.getOrNull(currentIndex)
    }

    private fun renderCurrentQuestion() {
        val s = session ?: return
        val item = s.questions.getOrNull(currentIndex) ?: return
        val total = s.questions.size
        val existingAnswer = s.answers[item.questionId]

        binding.progressQuiz.progress = (((currentIndex + 1) * 100) / total.coerceAtLeast(1))
        binding.tvQuestionMeta.text = "প্রশ্ন ${currentIndex + 1}/$total"

        val typeBadge = when (item.questionType) {
            QuestionTypes.MCQ -> "📝 MCQ"
            QuestionTypes.TRUE_FALSE -> "✅ সত্য / মিথ্যা"
            QuestionTypes.FILL_BLANK -> "✍️ শূন্যস্থান পূরণ"
            else -> item.questionType.uppercase()
        }
        binding.tvQuestionSourceTag.visibility = View.VISIBLE
        binding.tvQuestionSourceTag.text = typeBadge
        binding.tvQuestionSourceTag.setBackgroundResource(
            when (item.questionType) {
                QuestionTypes.TRUE_FALSE -> R.drawable.bg_badge_correct
                QuestionTypes.FILL_BLANK -> R.drawable.bg_badge_mastered
                else -> R.drawable.bg_badge_retry
            }
        )
        binding.tvQuestionSourceTag.setTextColor(
            ContextCompat.getColor(
                this,
                when (item.questionType) {
                    QuestionTypes.TRUE_FALSE -> R.color.success
                    QuestionTypes.FILL_BLANK -> R.color.warning
                    else -> R.color.purple
                }
            )
        )

        // Enable TTS for English prompts before measuring prompt text width
        val hasBengali = item.text.any { it in '\u0980'..'\u09FF' }
        if (!hasBengali && item.text.isNotBlank()) {
            binding.btnSpeakQuestion.visibility = View.VISIBLE
            binding.btnSpeakQuestion.setOnClickListener {
                if (ttsReady) {
                    val speakable = item.text.replace(Regex("_{2,}"), " blank ")
                    tts?.speak(speakable, TextToSpeech.QUEUE_FLUSH, null, "q_$currentIndex")
                }
            }
        } else {
            binding.btnSpeakQuestion.visibility = View.GONE
        }

        binding.tvQuestionPrompt.text = item.text
        binding.tvQuestionPrompt.requestLayout()
        binding.quizContainer.scrollTo(0, 0)

        when (item.questionType) {
            QuestionTypes.MCQ -> {
                binding.optionsContainer.visibility = View.VISIBLE
                binding.fillBlankLayout.visibility = View.GONE
                renderMcqOptions(item, existingAnswer?.mcqKey)
            }
            QuestionTypes.TRUE_FALSE -> {
                binding.optionsContainer.visibility = View.VISIBLE
                binding.fillBlankLayout.visibility = View.GONE
                renderTrueFalseOptions(item, existingAnswer?.booleanValue)
            }
            QuestionTypes.FILL_BLANK -> {
                binding.optionsContainer.visibility = View.GONE
                binding.optionsContainer.removeAllViews()
                binding.fillBlankLayout.visibility = View.VISIBLE
                binding.fillBlankLayout.hint = item.hint ?: "সঠিক উত্তর লিখুন"
                isUpdatingFillBlankProgrammatically = true
                binding.etFillBlankAnswer.setText(existingAnswer?.textValue.orEmpty())
                binding.etFillBlankAnswer.setSelection(binding.etFillBlankAnswer.text?.length ?: 0)
                isUpdatingFillBlankProgrammatically = false
            }
            else -> {
                binding.optionsContainer.visibility = View.GONE
                binding.fillBlankLayout.visibility = View.VISIBLE
                isUpdatingFillBlankProgrammatically = true
                binding.etFillBlankAnswer.setText(existingAnswer?.textValue.orEmpty())
                isUpdatingFillBlankProgrammatically = false
            }
        }

        binding.btnPrevQuestion.visibility = if (currentIndex > 0) View.VISIBLE else View.GONE
        binding.btnNextQuestion.text =
            if (currentIndex == total - 1) "✅ উত্তর জমা দিন" else "পরবর্তী ➡️"

        questionShownAtMs = System.currentTimeMillis()
        updateNextButtonState()
        handler.removeCallbacks(waitTicker)
        handler.post(waitTicker)
    }

    private fun renderMcqOptions(question: RemoteExamQuestion, selectedKey: String?) {
        binding.optionsContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val entries = question.options.entries.toList()

        entries.forEach { (key, value) ->
            val tv = TextView(this).apply {
                text = "${key.uppercase()}.  $value"
                tag = key
                textSize = 16f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(
                    (16 * density).toInt(),
                    (15 * density).toInt(),
                    (16 * density).toInt(),
                    (15 * density).toInt()
                )
                background = ContextCompat.getDrawable(
                    context,
                    if (key == selectedKey) R.drawable.bg_option_selected else R.drawable.bg_option_default
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * density).toInt()
                }
                setOnClickListener {
                    session?.answers?.set(question.questionId, RemoteAnswer(mcqKey = key))
                    updateOptionSelectionHighlights(selectedTag = key)
                    updateNextButtonState()
                }
            }
            binding.optionsContainer.addView(tv)
        }
    }

    private fun renderTrueFalseOptions(question: RemoteExamQuestion, selectedBool: Boolean?) {
        binding.optionsContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val choices = listOf(
            true to "✅  সত্য (True)",
            false to "❌  মিথ্যা (False)"
        )

        choices.forEach { (boolVal, label) ->
            val tv = TextView(this).apply {
                text = label
                tag = boolVal
                textSize = 17f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(
                    (18 * density).toInt(),
                    (16 * density).toInt(),
                    (18 * density).toInt(),
                    (16 * density).toInt()
                )
                background = ContextCompat.getDrawable(
                    context,
                    if (boolVal == selectedBool) R.drawable.bg_option_selected else R.drawable.bg_option_default
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (12 * density).toInt()
                }
                setOnClickListener {
                    session?.answers?.set(question.questionId, RemoteAnswer(booleanValue = boolVal))
                    updateOptionSelectionHighlights(selectedTag = boolVal)
                    updateNextButtonState()
                }
            }
            binding.optionsContainer.addView(tv)
        }
    }

    private fun updateOptionSelectionHighlights(selectedTag: Any) {
        for (i in 0 until binding.optionsContainer.childCount) {
            val child = binding.optionsContainer.getChildAt(i)
            child.background = ContextCompat.getDrawable(
                this,
                if (child.tag == selectedTag) R.drawable.bg_option_selected else R.drawable.bg_option_default
            )
        }
    }

    private fun updateNextButtonState() {
        val q = currentQuestion() ?: return
        val answer = session?.answers?.get(q.questionId)
        val answered = answer != null && answer.isAnswered(q.questionType)

        val elapsedSec = (System.currentTimeMillis() - questionShownAtMs) / 1000.0
        val waitLeft = ceil(config.minSecondsPerQuestion - elapsedSec).toInt().coerceAtLeast(0)

        binding.btnNextQuestion.isEnabled = (answered && waitLeft == 0)

        binding.tvWaitNote.text = when {
            waitLeft > 0 -> "⏱️ প্রশ্নটি মন দিয়ে পড়ুন ($waitLeft সেকেন্ড)"
            !answered && q.questionType == QuestionTypes.FILL_BLANK -> "বক্সে সঠিক উত্তর লিখুন"
            !answered -> "সঠিক উত্তরটি ট্যাপ করে বেছে নিন"
            else -> "প্রস্তুত! নিচের বাটনে ট্যাপ করুন"
        }
    }

    private fun onNextOrSubmitClicked() {
        val s = session ?: return
        val q = currentQuestion() ?: return
        val ans = s.answers[q.questionId]
        if (ans == null || !ans.isAnswered(q.questionType)) return

        repository.saveRemoteActiveSession(s)
        hideSoftKeyboard()

        if (currentIndex < s.questions.size - 1) {
            currentIndex++
            renderCurrentQuestion()
        } else {
            submitCurrentExam()
        }
    }

    // ---------- Server-Graded Result View ----------

    private fun showResultView(res: RemoteExamResult) {
        currentResult = res
        binding.statusStateContainer.visibility = View.GONE
        binding.quizContainer.visibility = View.GONE
        binding.resultContainer.visibility = View.VISIBLE

        val total = res.review.size
        val correctCount = res.review.count { it.isCorrect }
        val wrongCount = total - correctCount
        val percentRounded = res.score.roundToInt()
        val now = System.currentTimeMillis()
        val unlockedUntilMs = res.unlockedUntilMs

        if (res.status != "completed") {
            binding.tvResultHeadline.text = "⏳ ফলাফল প্রক্রিয়াধীন (${res.status})"
            binding.tvResultHeadline.setTextColor(ContextCompat.getColor(this, R.color.warning))
            binding.tvResultScore.text = "মূল্যায়ন শেষ হলে রিফ্রেশ করে ফলাফল দেখুন।"
            binding.tvResultSubNote.text = ""
            binding.btnResultAction.text = "🔄 ফলাফল রিফ্রেশ করুন"
            binding.btnResultAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        } else if (res.passed) {
            binding.tvResultHeadline.text = "🎉 অভিনন্দন! আপনি পাস করেছেন"
            binding.tvResultHeadline.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.tvResultScore.text =
                "স্কোর: $percentRounded%  ·  ✅ সঠিক: ${correctCount}টি  ·  ❌ ভুল: ${wrongCount}টি"

            if (!viewResultAttemptId.isNullOrBlank()) {
                binding.tvResultSubNote.text = "শেষ পরীক্ষার সার্ভার-যাচাইকৃত ফলাফল।"
                binding.btnResultAction.text = "⬅️ ড্যাশবোর্ডে ফিরুন"
                binding.btnResultAction.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
            } else if (unlockedUntilMs != null && unlockedUntilMs > now) {
                val remText = MonitorForegroundService.formatRemainingTime(unlockedUntilMs - now)
                binding.tvResultSubNote.text = "🔓 সার্ভার থেকে $remText আনলক সময় পাওয়া গেছে!"
                binding.btnResultAction.text = "🔓 আনলক করে অ্যাপে ফিরুন"
                binding.btnResultAction.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.success))
            } else {
                binding.tvResultSubNote.text =
                    "⚠️ আজকের দৈনিক আনলক সময়সীমা শেষ হয়ে গেছে, তাই নতুন আনলক সময় যোগ হয়নি।"
                binding.btnResultAction.text = "🏠 হোম স্ক্রিনে ফিরে যান"
                binding.btnResultAction.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.warning))
            }
        } else {
            binding.tvResultHeadline.text = "❌ পাস হয়নি"
            binding.tvResultHeadline.setTextColor(ContextCompat.getColor(this, R.color.danger))
            binding.tvResultScore.text =
                "স্কোর: $percentRounded%  ·  ✅ সঠিক: ${correctCount}টি  ·  ❌ ভুল: ${wrongCount}টি"
            binding.tvResultSubNote.text =
                "নিচে ভুল ও সঠিক উত্তর দেখে নিয়ে আবার পরীক্ষা দিন।"

            if (!viewResultAttemptId.isNullOrBlank()) {
                binding.btnResultAction.text = "⬅️ ড্যাশবোর্ডে ফিরুন"
            } else {
                binding.btnResultAction.text = "🔁 আবার এক্সাম দিন"
            }
            binding.btnResultAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        }

        binding.btnFilterAll.text = "সব ($total)"
        binding.btnFilterWrong.text = "❌ ভুল ($wrongCount)"
        binding.btnFilterCorrect.text = "✅ সঠিক ($correctCount)"

        activeReviewFilter = FILTER_ALL
        applyReviewFilter()
    }

    private fun applyReviewFilter() {
        val res = currentResult ?: return
        val filtered = when (activeReviewFilter) {
            FILTER_WRONG -> res.review.filter { !it.isCorrect }
            FILTER_CORRECT -> res.review.filter { it.isCorrect }
            else -> res.review.sortedBy { it.isCorrect } // Wrong first, then Correct
        }
        reviewAdapter.submitList(filtered)
        binding.rvResultReviews.scrollToPosition(0)
    }

    private fun openUnlockedAppAndFinish() {
        Toast.makeText(this, "🔓 অ্যাপ আনলক হয়েছে!", Toast.LENGTH_SHORT).show()

        val pkg = blockedPackage
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            }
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
            // Ignore keyboard errors
        }
    }

    // ---------- RecyclerView Adapter for Server-Graded Review ----------

    private class ReviewAdapter : RecyclerView.Adapter<ReviewAdapter.VH>() {

        private val items = mutableListOf<RemoteExamReviewItem>()

        fun submitList(newItems: List<RemoteExamReviewItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        class VH(val binding: ItemReviewCardBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemReviewCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context
            val b = holder.binding

            val typeLabel = when (item.questionType) {
                QuestionTypes.MCQ -> "MCQ"
                QuestionTypes.TRUE_FALSE -> "সত্য/মিথ্যা"
                QuestionTypes.FILL_BLANK -> "শূন্যস্থান"
                else -> "প্রশ্ন"
            }
            val titleText = item.questionText.ifBlank { "প্রশ্ন #${position + 1}" }
            b.tvReviewQuestion.text = "${position + 1}. [$typeLabel] $titleText"

            val marksText = "${formatScore(item.marks)}/${formatScore(item.maxMarks)}"

            if (item.isCorrect) {
                b.tvReviewStatusBadge.text = "✅ সঠিক"
                b.tvReviewStatusBadge.setBackgroundResource(R.drawable.bg_badge_correct)
                b.tvReviewStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.success))

                b.tvReviewExtraBadge.visibility = View.VISIBLE
                b.tvReviewExtraBadge.text = "নম্বর: $marksText"
                b.tvReviewExtraBadge.setBackgroundResource(R.drawable.bg_badge_correct)
                b.tvReviewExtraBadge.setTextColor(ContextCompat.getColor(ctx, R.color.success))

                b.tvReviewUserAnswer.text = "✅ আপনার উত্তর: ${item.responseDisplay}"
                b.tvReviewUserAnswer.setTextColor(ContextCompat.getColor(ctx, R.color.success))
                b.tvReviewCorrectAnswer.visibility = View.GONE
            } else {
                b.tvReviewStatusBadge.text = "❌ ভুল"
                b.tvReviewStatusBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
                b.tvReviewStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.danger))

                b.tvReviewExtraBadge.visibility = View.VISIBLE
                b.tvReviewExtraBadge.text = "নম্বর: $marksText"
                b.tvReviewExtraBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
                b.tvReviewExtraBadge.setTextColor(ContextCompat.getColor(ctx, R.color.danger))

                b.tvReviewUserAnswer.text = "❌ আপনার উত্তর: ${item.responseDisplay}"
                b.tvReviewUserAnswer.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                b.tvReviewCorrectAnswer.visibility = View.VISIBLE
                b.tvReviewCorrectAnswer.text = "✅ সঠিক উত্তর: ${item.correctAnswerDisplay}"
            }

            val extraNotes = listOf(item.explanation, item.feedback).filter { it.isNotBlank() }
            if (extraNotes.isNotEmpty()) {
                b.tvReviewExplanation.visibility = View.VISIBLE
                b.tvReviewExplanation.text = "💡 ব্যাখ্যা: ${extraNotes.joinToString("\n")}"
            } else {
                b.tvReviewExplanation.visibility = View.GONE
            }
        }

        private fun formatScore(value: Double): String {
            return if (value == value.toLong().toDouble()) {
                value.toLong().toString()
            } else {
                String.format(Locale.US, "%.1f", value)
            }
        }
    }
}
