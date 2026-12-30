package com.mcqlocker.app.supabase

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Pure-Kotlin JSONB parser and serializer for Supabase v2 RPC payloads:
 * - get_unlock(p_app)
 * - start_exam(p_profile)
 * - submit_exam(p_attempt, p_answers)
 * - get_result(p_attempt)
 */
object ExamContentParser {

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Parses PostgreSQL `timestamptz` ISO-8601 string into epoch milliseconds.
     * Supports standard offsets (+00:00, +06:00, Z) and microsecond precision.
     */
    fun parseIsoTimestampToEpochMs(raw: String?): Long? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
        return try {
            OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(trimmed).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Parses raw JSON returned by `get_unlock(p_app)` (scalar string timestamp or JSON null).
     */
    fun parseUnlockTimestampResponse(rawJson: String): Long? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            val element = json.parseToJsonElement(trimmed)
            when (element) {
                is JsonNull -> null
                is JsonPrimitive -> parseIsoTimestampToEpochMs(element.contentOrNull)
                else -> null
            }
        } catch (_: Exception) {
            parseIsoTimestampToEpochMs(trimmed.trim('"'))
        }
    }

    /**
     * Parses raw JSON returned by `start_exam(p_profile)` into a [RemoteActiveExamSession].
     */
    fun parseStartExamResponse(
        rawJson: String,
        profileId: String,
        nowMs: Long = System.currentTimeMillis()
    ): RemoteActiveExamSession {
        val rows = json.decodeFromString<List<StartExamRowDto>>(rawJson)
        require(rows.isNotEmpty()) { "no questions" }

        val attemptId = rows.first().attemptId
        val questions = rows.map { row ->
            parseQuestionContent(
                questionId = row.questionId,
                questionType = row.questionType,
                content = row.content
            )
        }

        return RemoteActiveExamSession(
            attemptId = attemptId,
            profileId = profileId,
            startedAtMs = nowMs,
            questions = questions
        )
    }

    /**
     * Parses question JSONB content for `mcq`, `true_false`, and `fill_blank`.
     *
     * Supported shapes:
     * - mcq: {"text": "...", "options": {"a": "...", "b": "...", "c": "...", "d": "..."}}
     * - true_false: {"text": "..."}
     * - fill_blank: {"text": "...", "hint": "..."} (hint optional)
     */
    fun parseQuestionContent(
        questionId: String,
        questionType: String,
        content: JsonObject
    ): RemoteExamQuestion {
        val normalizedType = questionType.trim().lowercase()
        val text = extractTextField(content)
        val hint = content["hint"]?.let { elementToPlainString(it) }
            ?: content["placeholder"]?.let { elementToPlainString(it) }

        val options: Map<String, String> = if (normalizedType == QuestionTypes.MCQ) {
            extractOptionsMap(content["options"])
        } else {
            emptyMap()
        }

        return RemoteExamQuestion(
            questionId = questionId,
            questionType = normalizedType,
            text = text,
            options = options,
            hint = hint?.takeIf { it.isNotBlank() }
        )
    }

    /**
     * Builds the `p_answers` JSONB object expected by `submit_exam(p_attempt, p_answers)`.
     * Keyed by `question_id`:
     * - mcq -> JSON string option key (e.g. "a")
     * - true_false -> JSON boolean (true / false)
     * - fill_blank -> JSON string (trimmed text)
     */
    fun buildAnswersJson(
        questions: List<RemoteExamQuestion>,
        answers: Map<String, RemoteAnswer>
    ): JsonObject = buildJsonObject {
        for (q in questions) {
            val ans = answers[q.questionId] ?: continue
            when (q.questionType.lowercase()) {
                QuestionTypes.MCQ -> {
                    val key = ans.mcqKey?.trim()
                    if (!key.isNullOrEmpty()) {
                        put(q.questionId, JsonPrimitive(key))
                    }
                }
                QuestionTypes.TRUE_FALSE -> {
                    val boolVal = ans.booleanValue
                    if (boolVal != null) {
                        put(q.questionId, JsonPrimitive(boolVal))
                    }
                }
                QuestionTypes.FILL_BLANK -> {
                    val textVal = ans.textValue?.trim()
                    if (!textVal.isNullOrEmpty()) {
                        put(q.questionId, JsonPrimitive(textVal))
                    }
                }
                else -> {
                    val fallback = ans.textValue?.trim() ?: ans.mcqKey?.trim()
                    if (!fallback.isNullOrEmpty()) {
                        put(q.questionId, JsonPrimitive(fallback))
                    }
                }
            }
        }
    }

    /**
     * Parses raw JSON returned by `study_questions(p_chapter, p_limit, p_offset)`.
     */
    fun parseStudyQuestionsResponse(rawJson: String): List<RemoteStudyQuestion> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "[]") return emptyList()
        val rows = json.decodeFromString<List<StudyQuestionRowDto>>(trimmed)
        return rows.map { row ->
            val parsed = parseQuestionContent(
                questionId = row.questionId,
                questionType = row.questionType,
                content = row.content
            )
            RemoteStudyQuestion(
                questionId = parsed.questionId,
                questionType = parsed.questionType,
                text = parsed.text,
                options = parsed.options,
                hint = parsed.hint,
                answerDisplay = formatAnswerElement(row.answer, parsed.questionType, parsed.options),
                explanation = row.explanation?.trim().orEmpty()
            )
        }
    }

    /**
     * Parses raw JSON returned by `submit_exam` or `get_result`.
     * Optionally enriches review items with question text & options from [questions].
     */
    fun parseExamResultResponse(
        attemptId: String,
        rawJson: String,
        questions: List<RemoteExamQuestion> = emptyList()
    ): RemoteExamResult {
        val dto = json.decodeFromString<ExamResultDto>(rawJson)
        val questionById = questions.associateBy { it.questionId }

        val unlockedUntilMs = parseIsoTimestampToEpochMs(dto.unlockedUntil)
        val reviews = dto.review.orEmpty().map { item ->
            val q = questionById[item.questionId]
            val qType = q?.questionType.orEmpty()
            val options = q?.options.orEmpty()
            val marks = item.marks ?: 0.0
            val maxMarks = if (item.maxMarks > 0.0) item.maxMarks else 1.0
            val isCorrect = item.marks != null && marks >= (maxMarks * 0.6)

            RemoteExamReviewItem(
                questionId = item.questionId,
                questionType = qType,
                questionText = q?.text.orEmpty(),
                options = options,
                responseDisplay = formatAnswerElement(item.response, qType, options),
                correctAnswerDisplay = formatAnswerElement(item.answer, qType, options),
                marks = marks,
                maxMarks = maxMarks,
                isCorrect = isCorrect,
                explanation = item.explanation?.trim().orEmpty(),
                feedback = formatFeedbackElement(item.feedback)
            )
        }

        return RemoteExamResult(
            attemptId = attemptId,
            status = dto.status,
            score = dto.score ?: 0.0,
            passed = dto.passed ?: false,
            unlockedUntilIso = dto.unlockedUntil,
            unlockedUntilMs = unlockedUntilMs,
            review = reviews
        )
    }

    /**
     * Formats a JSONB response or answer key into a human-readable display string.
     */
    fun formatAnswerElement(
        element: JsonElement?,
        questionType: String,
        options: Map<String, String> = emptyMap()
    ): String {
        if (element == null || element is JsonNull) return "উত্তর দেওয়া হয়নি"

        return when (element) {
            is JsonPrimitive -> {
                val boolVal = element.booleanOrNull
                if (questionType == QuestionTypes.TRUE_FALSE || (boolVal != null && !element.isString)) {
                    when (boolVal) {
                        true -> "সত্য (True)"
                        false -> "মিথ্যা (False)"
                        null -> element.contentOrNull ?: "উত্তর দেওয়া হয়নি"
                    }
                } else {
                    val raw = element.contentOrNull?.trim().orEmpty()
                    if (raw.isEmpty()) {
                        "উত্তর দেওয়া হয়নি"
                    } else if (questionType == QuestionTypes.MCQ || options.containsKey(raw)) {
                        val optText = options[raw] ?: options[raw.lowercase()]
                        if (optText != null) "${raw.uppercase()}. $optText" else raw.uppercase()
                    } else {
                        raw
                    }
                }
            }
            is JsonArray -> {
                // fill_blank answer keys are JSONB arrays of accepted strings
                val parts = element.mapNotNull { el ->
                    (el as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (parts.isEmpty()) "উত্তর দেওয়া হয়নি" else parts.joinToString(" / ")
            }
            is JsonObject -> element.toString()
        }
    }

    private fun formatFeedbackElement(element: JsonElement?): String {
        if (element == null || element is JsonNull) return ""
        return when (element) {
            is JsonPrimitive -> element.contentOrNull?.trim().orEmpty()
            is JsonObject -> {
                element["comment"]?.let { elementToPlainString(it) }
                    ?: element["text"]?.let { elementToPlainString(it) }
                    ?: element["feedback"]?.let { elementToPlainString(it) }
                    ?: element.toString()
            }
            is JsonArray -> element.joinToString(", ") { elementToPlainString(it).orEmpty() }
        }
    }

    private fun extractTextField(content: JsonObject): String {
        val candidates = listOf("text", "question", "prompt", "statement", "q")
        for (key in candidates) {
            val value = content[key]?.let { elementToPlainString(it) }?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return ""
    }

    private fun extractOptionsMap(optionsElement: JsonElement?): Map<String, String> {
        if (optionsElement == null || optionsElement is JsonNull) return emptyMap()
        val result = LinkedHashMap<String, String>()
        when (optionsElement) {
            is JsonObject -> {
                optionsElement.entries
                    .sortedBy { it.key.lowercase() }
                    .forEach { (k, v) ->
                        val text = elementToPlainString(v)?.trim().orEmpty()
                        if (k.isNotBlank() && text.isNotEmpty()) {
                            result[k.trim()] = text
                        }
                    }
            }
            is JsonArray -> {
                val keys = listOf("a", "b", "c", "d", "e", "f")
                optionsElement.forEachIndexed { idx, el ->
                    val text = elementToPlainString(el)?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        val key = keys.getOrElse(idx) { ('a' + idx).toString() }
                        result[key] = text
                    }
                }
            }
            else -> Unit
        }
        return result
    }

    private fun elementToPlainString(element: JsonElement): String? {
        if (element is JsonNull) return null
        return try {
            element.jsonPrimitive.contentOrNull
        } catch (_: Exception) {
            try {
                element.jsonObject.toString()
            } catch (_: Exception) {
                element.toString()
            }
        }
    }
}
