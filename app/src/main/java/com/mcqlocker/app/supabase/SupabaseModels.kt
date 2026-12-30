package com.mcqlocker.app.supabase

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

object QuestionTypes {
    const val MCQ = "mcq"
    const val TRUE_FALSE = "true_false"
    const val FILL_BLANK = "fill_blank"
}

/**
 * Raw row returned by PostgreSQL RPC `start_exam(p_profile uuid)`.
 */
@Serializable
data class StartExamRowDto(
    @SerialName("attempt_id")
    val attemptId: String,
    @SerialName("question_id")
    val questionId: String,
    @SerialName("question_type")
    val questionType: String,
    @SerialName("content")
    val content: JsonObject
)

/**
 * Raw JSONB review element returned inside `submit_exam` / `get_result`.
 */
@Serializable
data class ReviewItemDto(
    @SerialName("question_id")
    val questionId: String,
    @SerialName("response")
    val response: JsonElement? = null,
    @SerialName("marks")
    val marks: Double? = null,
    @SerialName("max_marks")
    val maxMarks: Double = 1.0,
    @SerialName("answer")
    val answer: JsonElement? = null,
    @SerialName("explanation")
    val explanation: String? = null,
    @SerialName("feedback")
    val feedback: JsonElement? = null
)

/**
 * Raw JSONB object returned by `submit_exam` and `get_result`.
 */
@Serializable
data class ExamResultDto(
    @SerialName("status")
    val status: String = "",
    @SerialName("score")
    val score: Double? = null,
    @SerialName("passed")
    val passed: Boolean? = null,
    @SerialName("unlocked_until")
    val unlockedUntil: String? = null,
    @SerialName("review")
    val review: List<ReviewItemDto>? = null
)

/**
 * Parsed question item ready for rendering in LockQuizActivity.
 */
@Serializable
data class RemoteExamQuestion(
    val questionId: String,
    val questionType: String,
    val text: String,
    val options: Map<String, String> = emptyMap(),
    val hint: String? = null
)

/**
 * Student's draft or submitted answer for a single remote question.
 */
@Serializable
data class RemoteAnswer(
    val mcqKey: String? = null,
    val booleanValue: Boolean? = null,
    val textValue: String? = null
) {
    fun isAnswered(questionType: String): Boolean = when (questionType.lowercase()) {
        QuestionTypes.MCQ -> !mcqKey.isNullOrBlank()
        QuestionTypes.TRUE_FALSE -> booleanValue != null
        QuestionTypes.FILL_BLANK -> !textValue.isNullOrBlank()
        else -> !textValue.isNullOrBlank() || !mcqKey.isNullOrBlank() || booleanValue != null
    }
}

/**
 * Active remote exam persisted locally so screen rotation or relock won't lose answers.
 */
@Serializable
data class RemoteActiveExamSession(
    val attemptId: String,
    val profileId: String,
    val startedAtMs: Long,
    val questions: List<RemoteExamQuestion>,
    val answers: MutableMap<String, RemoteAnswer> = mutableMapOf(),
    val submittedResult: RemoteExamResult? = null
)

/**
 * Domain review item produced by server-side grading (`submit_exam` / `get_result`).
 */
@Serializable
data class RemoteExamReviewItem(
    val questionId: String,
    val questionType: String = "",
    val questionText: String = "",
    val options: Map<String, String> = emptyMap(),
    val responseDisplay: String,
    val correctAnswerDisplay: String,
    val marks: Double,
    val maxMarks: Double,
    val isCorrect: Boolean,
    val explanation: String = "",
    val feedback: String = ""
)

/**
 * Domain result object for `submit_exam` and `get_result`.
 */
@Serializable
data class RemoteExamResult(
    val attemptId: String,
    val status: String,
    val score: Double,
    val passed: Boolean,
    val unlockedUntilIso: String? = null,
    val unlockedUntilMs: Long? = null,
    val review: List<RemoteExamReviewItem> = emptyList()
)

/**
 * Raw row returned by PostgreSQL RPC `study_questions(p_chapter uuid, p_limit int, p_offset int)`.
 */
@Serializable
data class StudyQuestionRowDto(
    @SerialName("question_id")
    val questionId: String,
    @SerialName("question_type")
    val questionType: String,
    @SerialName("content")
    val content: JsonObject,
    @SerialName("answer")
    val answer: JsonElement? = null,
    @SerialName("explanation")
    val explanation: String? = null
)

/**
 * Parsed study card item ready for rendering in StudyActivity.
 */
data class RemoteStudyQuestion(
    val questionId: String,
    val questionType: String,
    val text: String,
    val options: Map<String, String> = emptyMap(),
    val hint: String? = null,
    val answerDisplay: String = "",
    val explanation: String = ""
)

/**
 * Signed-in student's class, subjects, chapters, and parent-assigned chapters for Study Mode & Home badge.
 */
data class StudentStudyContext(
    val student: StudentProfileDto,
    val className: String,
    val subjects: List<SubjectDto>,
    val chapters: List<ChapterDto>,
    val assignedChapterIds: Set<String>
)
