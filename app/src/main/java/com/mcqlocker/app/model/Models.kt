package com.mcqlocker.app.model

import com.google.gson.annotations.SerializedName

/**
 * Matches the JSON schema of mcq-browser-locker/questions.js so parents can import/export
 * question packs seamlessly between Chrome extension and Android app.
 */
data class Question(
    val id: String = "",
    val subject: String = "math", // bn, en, math, sci
    val q: String = "",
    val options: List<String> = emptyList(),
    val answer: Int = 0, // 0-based index into options
    val explanation: String = "",
    val typeWord: String = "",
    val speakOptions: Boolean = false,
    val tts: String? = null
)

/**
 * Per-question learning & spaced-repetition state.
 * Once [consecutiveCorrect] reaches [LockerConfig.masteryStreakThreshold] (4 or 5),
 * [mutedUntilMs] is set to now + 30 days (1 month) and [consecutiveCorrect] resets to 0.
 */
data class QuestionStat(
    val questionId: String = "",
    val subject: String = "math",
    val seen: Int = 0,
    val correctCount: Int = 0,
    val wrongCount: Int = 0,
    val consecutiveCorrect: Int = 0,
    val lastWrong: Boolean = false,
    val mutedUntilMs: Long = 0L,
    val masteredTimes: Int = 0,
    val lastAnsweredAtMs: Long = 0L
) {
    fun isMuted(nowMs: Long): Boolean = mutedUntilMs > nowMs
}

/**
 * A single materialized MCQ inside an active quiz session (options already shuffled).
 */
data class QuizQuestionItem(
    val questionId: String,
    val subject: String,
    val prompt: String,
    val shuffledOptions: List<String>,
    val correctOptionIndex: Int,
    val explanation: String,
    val isFromRetryQueue: Boolean,
    val isNewQuestion: Boolean,
    val speakText: String
)

/**
 * Active quiz session persisted so rotating screen or reopening app won't reset questions.
 */
data class ActiveQuizSession(
    val sessionId: String,
    val startedAtMs: Long,
    val items: List<QuizQuestionItem>,
    val answers: MutableList<Int> = MutableList(items.size) { -1 },
    val submittedResult: QuizResult? = null,
    val unlockClaimed: Boolean = false
)

/**
 * Full per-question review shown after submitting the quiz (both correct AND wrong answers).
 */
data class QuestionReviewItem(
    val questionId: String,
    val subject: String,
    val prompt: String,
    val options: List<String>,
    val chosenIndex: Int,
    val correctIndex: Int,
    val isCorrect: Boolean,
    val explanation: String,
    val consecutiveCorrectAfter: Int,
    val masteryTarget: Int,
    val justMasteredForMonth: Boolean,
    val isFromRetryQueue: Boolean
)

/**
 * Complete result of a 10-question MCQ exam.
 */
data class QuizResult(
    val sessionId: String,
    val completedAtMs: Long,
    val correctCount: Int,
    val wrongCount: Int,
    val totalCount: Int,
    val percent: Int,
    val passPercent: Int,
    val passed: Boolean,
    val unlockMinutesGranted: Int,
    val reviews: List<QuestionReviewItem>
)

/**
 * Compact history record for parent progress overview.
 */
data class QuizHistoryRecord(
    val timestampMs: Long,
    val correctCount: Int,
    val totalCount: Int,
    val percent: Int,
    val passed: Boolean
)

/**
 * User/parent configurable locker rules.
 */
data class LockerConfig(
    @SerializedName("quizSize")
    val quizSize: Int = 10,
    @SerializedName("passPercent")
    val passPercent: Int = 80,
    @SerializedName("unlockMinutes")
    val unlockMinutes: Int = 30,
    @SerializedName("masteryStreakThreshold")
    val masteryStreakThreshold: Int = 4, // 4 or 5 consecutive correct -> mute 1 month
    @SerializedName("masteryCooldownDays")
    val masteryCooldownDays: Int = 30, // 1 month
    @SerializedName("maxRetryPerQuiz")
    val maxRetryPerQuiz: Int = 7, // leaves at least 3 slots for new questions
    @SerializedName("minSecondsPerQuestion")
    val minSecondsPerQuestion: Int = 2,
    @SerializedName("blockYoutubeDownload")
    val blockYoutubeDownload: Boolean = true,
    @SerializedName("protectSettings")
    val protectSettings: Boolean = false,
    @SerializedName("allowStudyMode")
    val allowStudyMode: Boolean = true,
    @SerializedName("lockerEnabled")
    val lockerEnabled: Boolean = true,
    @SerializedName("parentPin")
    val parentPin: String = "1234",
    @SerializedName("examProfileId")
    val examProfileId: String? = null
)
