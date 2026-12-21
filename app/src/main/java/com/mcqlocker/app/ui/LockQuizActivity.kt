package com.mcqlocker.app.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityLockQuizBinding
import com.mcqlocker.app.databinding.ItemReviewCardBinding
import com.mcqlocker.app.engine.QuizEngine
import com.mcqlocker.app.model.ActiveQuizSession
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.model.QuestionReviewItem
import com.mcqlocker.app.model.QuizHistoryRecord
import com.mcqlocker.app.model.QuizResult
import com.mcqlocker.app.service.LockScreenLauncher
import com.mcqlocker.app.service.MonitorForegroundService
import java.util.Locale
import kotlin.math.ceil

/**
 * Full-screen MCQ exam & complete correct/wrong result review screen.
 * Locks Chrome, YouTube, Games, etc. until the user scores >= 80% on 10 MCQs.
 */
class LockQuizActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
        const val EXTRA_RELOCK_EXPIRED = "extra_relock_expired"
        const val EXTRA_IS_DOWNLOADER_BLOCK = "extra_is_downloader_block"
        private const val FILTER_ALL = 0
        private const val FILTER_WRONG = 1
        private const val FILTER_CORRECT = 2

        @Volatile
        var isVisible: Boolean = false
            private set
    }

    private lateinit var binding: ActivityLockQuizBinding
    private lateinit var repository: LockerRepository
    private val quizEngine = QuizEngine()

    private var config: LockerConfig = LockerConfig()
    private var blockedPackage: String? = null
    private var isRelockExpired = false
    private var isDownloaderBlock = false
    private var session: ActiveQuizSession? = null
    private var currentIndex = 0
    private var selectedOptionIndex = -1
    private var questionShownAtMs = 0L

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
    private var currentResult: QuizResult? = null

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
        tts = TextToSpeech(this, this)

        binding.rvResultReviews.layoutManager = LinearLayoutManager(this)
        binding.rvResultReviews.adapter = reviewAdapter

        // Prevent bypassing lock screen with Back button -> go to Android Home instead
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goToHomeLauncher()
            }
        })

        setupHeader()
        setupListeners()
        loadOrCreateSession(forceFresh = false)
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        MonitorForegroundService.markForegroundPackage(packageName)
        LockScreenLauncher.onLockScreenVisible(this)

        // If user tapped a stale alert notification after already unlocking, close cleanly
        if (!blockedPackage.isNullOrBlank() && !isDownloaderBlock && repository.isCurrentlyUnlocked()) {
            finish()
            return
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
            isDownloaderBlock -> "⛔ ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে"
            isRelockExpired && !appLabel.isNullOrBlank() -> "⏰ সময় শেষ! $appLabel লক করা হয়েছে"
            !appLabel.isNullOrBlank() -> "🔒 $appLabel লক করা আছে"
            else -> "🔐 MCQ এক্সাম লকার"
        }

        binding.tvLockHeaderSubtitle.text = if (isDownloaderBlock) {
            "ইউটিউব ভিডিও ডাউনলোডার অ্যাপ ব্যবহার নিষিদ্ধ · হোম স্ক্রিনে ফিরে যান"
        } else {
            "${config.quizSize}টি প্রশ্নে ${config.passPercent}% সঠিক উত্তর দিলে ${config.unlockMinutes} মিনিট আনলক হবে"
        }
    }

    private fun setupListeners() {
        binding.btnNextQuestion.setOnClickListener {
            onNextOrSubmitClicked()
        }

        binding.btnGoHomeFromQuiz.setOnClickListener {
            goToHomeLauncher()
        }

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
            if (res.passed) {
                claimUnlockAndOpenApp()
            } else {
                // Start a fresh quiz: wrong answers from this exam + new questions!
                repository.saveActiveSession(null)
                loadOrCreateSession(forceFresh = true)
            }
        }
    }

    private fun loadOrCreateSession(forceFresh: Boolean) {
        handler.removeCallbacks(waitTicker)
        config = repository.getConfig()

        val existing = if (!forceFresh) repository.getActiveSession() else null
        if (existing != null && !existing.unlockClaimed) {
            session = existing
            if (existing.submittedResult != null) {
                showResultView(existing.submittedResult)
                return
            }
            // Resume at first unanswered question
            val firstUnanswered = existing.answers.indexOfFirst { it < 0 }
            currentIndex = if (firstUnanswered >= 0) firstUnanswered else 0
            showQuizView()
            renderCurrentQuestion()
            return
        }

        val allQuestions = repository.getAllQuestions()
        if (allQuestions.isEmpty()) {
            Toast.makeText(this, "প্রশ্ন ব্যাংকে কোনো প্রশ্ন পাওয়া যায়নি!", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val newSession = quizEngine.createQuizSession(
            allQuestions = allQuestions,
            stats = repository.getQuestionStats(),
            retryQueue = repository.getRetryQueue(),
            config = config
        )
        session = newSession
        repository.saveActiveSession(newSession)
        currentIndex = 0
        showQuizView()
        renderCurrentQuestion()
    }

    private fun showQuizView() {
        binding.quizContainer.visibility = View.VISIBLE
        binding.resultContainer.visibility = View.GONE
    }

    private fun renderCurrentQuestion() {
        val s = session ?: return
        val item = s.items.getOrNull(currentIndex) ?: return

        selectedOptionIndex = s.answers.getOrElse(currentIndex) { -1 }
        val total = s.items.size

        binding.progressQuiz.progress = (((currentIndex + 1) * 100) / total.coerceAtLeast(1))
        val subjectLabel = QuizEngine.subjectDisplayName(item.subject)
        binding.tvQuestionMeta.text = "$subjectLabel · প্রশ্ন ${currentIndex + 1}/$total"

        when {
            item.isFromRetryQueue -> {
                binding.tvQuestionSourceTag.visibility = View.VISIBLE
                binding.tvQuestionSourceTag.text = "🔁 আগের ভুল প্রশ্ন"
                binding.tvQuestionSourceTag.setBackgroundResource(R.drawable.bg_badge_wrong)
                binding.tvQuestionSourceTag.setTextColor(ContextCompat.getColor(this, R.color.danger))
            }
            item.isNewQuestion -> {
                binding.tvQuestionSourceTag.visibility = View.VISIBLE
                binding.tvQuestionSourceTag.text = "✨ নতুন প্রশ্ন"
                binding.tvQuestionSourceTag.setBackgroundResource(R.drawable.bg_badge_retry)
                binding.tvQuestionSourceTag.setTextColor(ContextCompat.getColor(this, R.color.purple))
            }
            else -> {
                binding.tvQuestionSourceTag.visibility = View.VISIBLE
                binding.tvQuestionSourceTag.text = "📘 অনুশীলন"
                binding.tvQuestionSourceTag.setBackgroundResource(R.drawable.bg_badge_correct)
                binding.tvQuestionSourceTag.setTextColor(ContextCompat.getColor(this, R.color.success))
            }
        }

        binding.tvQuestionPrompt.text = item.prompt

        if (item.speakText.isNotBlank()) {
            binding.btnSpeakQuestion.visibility = View.VISIBLE
            binding.btnSpeakQuestion.setOnClickListener {
                if (ttsReady) {
                    tts?.speak(item.speakText, TextToSpeech.QUEUE_FLUSH, null, "q_$currentIndex")
                }
            }
        } else {
            binding.btnSpeakQuestion.visibility = View.GONE
        }

        renderOptionButtons(item.shuffledOptions)

        binding.btnNextQuestion.text =
            if (currentIndex == total - 1) "✅ উত্তর জমা দিন" else "পরবর্তী ➡️"

        questionShownAtMs = System.currentTimeMillis()
        updateNextButtonState()
        handler.removeCallbacks(waitTicker)
        handler.post(waitTicker)
    }

    private fun renderOptionButtons(options: List<String>) {
        binding.optionsContainer.removeAllViews()
        val labels = listOf("১", "২", "৩", "৪", "৫", "৬")
        val density = resources.displayMetrics.density

        options.forEachIndexed { idx, optText ->
            val tv = TextView(this).apply {
                text = "${labels.getOrElse(idx) { "${idx + 1}" }}.  $optText"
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
                    if (idx == selectedOptionIndex) R.drawable.bg_option_selected else R.drawable.bg_option_default
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * density).toInt()
                }
                setOnClickListener {
                    selectedOptionIndex = idx
                    updateOptionSelectionHighlights()
                    updateNextButtonState()
                }
            }
            binding.optionsContainer.addView(tv)
        }
    }

    private fun updateOptionSelectionHighlights() {
        for (i in 0 until binding.optionsContainer.childCount) {
            val child = binding.optionsContainer.getChildAt(i)
            child.background = ContextCompat.getDrawable(
                this,
                if (i == selectedOptionIndex) R.drawable.bg_option_selected else R.drawable.bg_option_default
            )
        }
    }

    private fun updateNextButtonState() {
        val elapsedSec = (System.currentTimeMillis() - questionShownAtMs) / 1000.0
        val waitLeft = ceil(config.minSecondsPerQuestion - elapsedSec).toInt().coerceAtLeast(0)

        binding.btnNextQuestion.isEnabled = (selectedOptionIndex >= 0 && waitLeft == 0)

        binding.tvWaitNote.text = when {
            waitLeft > 0 -> "⏱️ প্রশ্নটি মন দিয়ে পড়ুন ($waitLeft সেকেন্ড)"
            selectedOptionIndex < 0 -> "সঠিক উত্তরটি ট্যাপ করে বেছে নিন"
            else -> "প্রস্তুত! নিচের বাটনে ট্যাপ করুন"
        }
    }

    private fun onNextOrSubmitClicked() {
        val s = session ?: return
        if (selectedOptionIndex < 0) return

        s.answers[currentIndex] = selectedOptionIndex
        repository.saveActiveSession(s)

        if (currentIndex < s.items.size - 1) {
            currentIndex++
            renderCurrentQuestion()
        } else {
            submitQuizAndShowReview()
        }
    }

    private fun submitQuizAndShowReview() {
        handler.removeCallbacks(waitTicker)
        val s = session ?: return

        val outcome = quizEngine.evaluateSubmission(
            session = s,
            submittedAnswers = s.answers,
            existingStats = repository.getQuestionStats(),
            existingRetryQueue = repository.getRetryQueue(),
            config = config
        )

        repository.saveQuestionStats(outcome.updatedStats)
        repository.saveRetryQueue(outcome.updatedRetryQueue)
        repository.appendHistory(
            QuizHistoryRecord(
                timestampMs = outcome.result.completedAtMs,
                correctCount = outcome.result.correctCount,
                totalCount = outcome.result.totalCount,
                percent = outcome.result.percent,
                passed = outcome.result.passed
            )
        )

        val updatedSession = s.copy(submittedResult = outcome.result)
        session = updatedSession
        repository.saveActiveSession(updatedSession)

        showResultView(outcome.result)
    }

    private fun showResultView(res: QuizResult) {
        currentResult = res
        binding.quizContainer.visibility = View.GONE
        binding.resultContainer.visibility = View.VISIBLE

        if (res.passed) {
            binding.tvResultHeadline.text = "🎉 অভিনন্দন! আপনি পাস করেছেন"
            binding.tvResultHeadline.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.btnResultAction.text =
                "🔓 ${res.unlockMinutesGranted} মিনিটের জন্য আনলক করুন"
            binding.btnResultAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvResultHeadline.text = "❌ পাস হয়নি (পাস করতে ${res.passPercent}% লাগবে)"
            binding.tvResultHeadline.setTextColor(ContextCompat.getColor(this, R.color.danger))
            binding.btnResultAction.text = "🔁 আবার এক্সাম দিন (ভুল + নতুন প্রশ্ন)"
            binding.btnResultAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        }

        binding.tvResultScore.text =
            "স্কোর: ${res.correctCount}/${res.totalCount} (${res.percent}%)  ·  ✅ সঠিক: ${res.correctCount}টি  ·  ❌ ভুল: ${res.wrongCount}টি"

        val masteredNow = res.reviews.count { it.justMasteredForMonth }
        val subNotes = mutableListOf<String>()
        if (masteredNow > 0) {
            subNotes.add("🏆 ${masteredNow}টি প্রশ্ন পরপর ${config.masteryStreakThreshold} বার সঠিক হওয়ায় ১ মাসের জন্য আসবে না!")
        }
        if (res.wrongCount > 0) {
            subNotes.add("🔁 ভুল ${res.wrongCount}টি প্রশ্নের সাথে পরের এক্সামে নতুন প্রশ্ন যুক্ত হবে।")
        } else {
            subNotes.add("🌟 সবগুলো উত্তর সঠিক হয়েছে!")
        }
        binding.tvResultSubNote.text = subNotes.joinToString("\n")

        binding.btnFilterAll.text = "সব (${res.totalCount})"
        binding.btnFilterWrong.text = "❌ ভুল (${res.wrongCount})"
        binding.btnFilterCorrect.text = "✅ সঠিক (${res.correctCount})"

        // Default to showing ALL (both correct AND wrong answers)
        activeReviewFilter = FILTER_ALL
        applyReviewFilter()
    }

    private fun applyReviewFilter() {
        val res = currentResult ?: return
        val filtered = when (activeReviewFilter) {
            FILTER_WRONG -> res.reviews.filter { !it.isCorrect }
            FILTER_CORRECT -> res.reviews.filter { it.isCorrect }
            else -> res.reviews.sortedBy { it.isCorrect } // Wrong first, then Correct, all visible!
        }
        reviewAdapter.submitList(filtered)
        binding.rvResultReviews.scrollToPosition(0)
    }

    private fun claimUnlockAndOpenApp() {
        val s = session ?: return
        val res = s.submittedResult ?: return
        if (!res.passed) return

        val untilMs = repository.grantUnlock(config.unlockMinutes)
        repository.saveActiveSession(null)

        MonitorForegroundService.startOrUpdate(this)
        MonitorForegroundService.scheduleRelockAlarm(this, untilMs)
        LockScreenLauncher.cancelLockAlert(this)

        Toast.makeText(
            this,
            "🔓 ${config.unlockMinutes} মিনিটের জন্য আনলক হয়েছে!",
            Toast.LENGTH_LONG
        ).show()

        if (isDownloaderBlock) {
            goToHomeLauncher()
            return
        }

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
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(homeIntent)
        finish()
    }

    // ---------- RecyclerView Adapter for BOTH Correct & Wrong Answers ----------

    private class ReviewAdapter : RecyclerView.Adapter<ReviewAdapter.VH>() {

        private val items = mutableListOf<QuestionReviewItem>()

        fun submitList(newItems: List<QuestionReviewItem>) {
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

            val subject = QuizEngine.subjectDisplayName(item.subject)
            b.tvReviewQuestion.text = "${position + 1}. [$subject] ${item.prompt}"

            val chosenText = item.options.getOrNull(item.chosenIndex) ?: "উত্তর দেওয়া হয়নি"
            val correctText = item.options.getOrNull(item.correctIndex) ?: ""

            if (item.isCorrect) {
                b.tvReviewStatusBadge.text = "✅ সঠিক"
                b.tvReviewStatusBadge.setBackgroundResource(R.drawable.bg_badge_correct)
                b.tvReviewStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.success))

                if (item.justMasteredForMonth) {
                    b.tvReviewExtraBadge.visibility = View.VISIBLE
                    b.tvReviewExtraBadge.text = "🏆 ১ মাস আর আসবে না!"
                    b.tvReviewExtraBadge.setBackgroundResource(R.drawable.bg_badge_mastered)
                    b.tvReviewExtraBadge.setTextColor(ContextCompat.getColor(ctx, R.color.warning))
                } else {
                    b.tvReviewExtraBadge.visibility = View.VISIBLE
                    b.tvReviewExtraBadge.text =
                        "🔥 পরপর ${item.consecutiveCorrectAfter}/${item.masteryTarget} বার সঠিক"
                    b.tvReviewExtraBadge.setBackgroundResource(R.drawable.bg_badge_correct)
                    b.tvReviewExtraBadge.setTextColor(ContextCompat.getColor(ctx, R.color.success))
                }

                b.tvReviewUserAnswer.text = "✅ আপনার উত্তর: $chosenText"
                b.tvReviewUserAnswer.setTextColor(ContextCompat.getColor(ctx, R.color.success))
                b.tvReviewCorrectAnswer.visibility = View.GONE
            } else {
                b.tvReviewStatusBadge.text = "❌ ভুল"
                b.tvReviewStatusBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
                b.tvReviewStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.danger))

                b.tvReviewExtraBadge.visibility = View.VISIBLE
                b.tvReviewExtraBadge.text = "🔁 পরের এক্সামে আবার আসবে"
                b.tvReviewExtraBadge.setBackgroundResource(R.drawable.bg_badge_retry)
                b.tvReviewExtraBadge.setTextColor(ContextCompat.getColor(ctx, R.color.purple))

                b.tvReviewUserAnswer.text = "❌ আপনার উত্তর: $chosenText"
                b.tvReviewUserAnswer.setTextColor(ContextCompat.getColor(ctx, R.color.danger))
                b.tvReviewCorrectAnswer.visibility = View.VISIBLE
                b.tvReviewCorrectAnswer.text = "✅ সঠিক উত্তর: $correctText"
            }

            if (item.explanation.isNotBlank()) {
                b.tvReviewExplanation.visibility = View.VISIBLE
                b.tvReviewExplanation.text = "💡 ব্যাখ্যা: ${item.explanation}"
            } else {
                b.tvReviewExplanation.visibility = View.GONE
            }
        }
    }
}
