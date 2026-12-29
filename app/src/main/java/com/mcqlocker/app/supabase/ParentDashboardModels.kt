package com.mcqlocker.app.supabase

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Data models and pure-Kotlin helpers for the Parent Dashboard
 * (Class -> Subject -> Chapter assignment & per-student app overrides).
 */

@Serializable
data class ParentProfileDto(
    @SerialName("id")
    val id: String,
    @SerialName("full_name")
    val fullName: String = "",
    @SerialName("email")
    val email: String? = null,
    @SerialName("role")
    val role: String = "parent"
)

@Serializable
data class SchoolClassDto(
    @SerialName("id")
    val id: String,
    @SerialName("name")
    val name: String,
    @SerialName("display_order")
    val displayOrder: Int = 0
)

@Serializable
data class SubjectDto(
    @SerialName("id")
    val id: String,
    @SerialName("class_id")
    val classId: String,
    @SerialName("name")
    val name: String,
    @SerialName("code")
    val code: String = ""
)

@Serializable
data class ChapterDto(
    @SerialName("id")
    val id: String,
    @SerialName("subject_id")
    val subjectId: String,
    @SerialName("chapter_number")
    val chapterNumber: Int = 0,
    @SerialName("title")
    val title: String
)

@Serializable
data class StudentProfileDto(
    @SerialName("id")
    val id: String,
    @SerialName("parent_id")
    val parentId: String? = null,
    @SerialName("class_id")
    val classId: String? = null,
    @SerialName("auth_user_id")
    val authUserId: String? = null,
    @SerialName("full_name")
    val fullName: String,
    @SerialName("roll_or_code")
    val rollOrCode: String = "",
    @SerialName("link_code")
    val linkCode: String? = null,
    @SerialName("is_blocked")
    val isBlocked: Boolean = false
)

@Serializable
data class LockerAppDto(
    @SerialName("id")
    val id: String,
    @SerialName("code")
    val code: String,
    @SerialName("name")
    val name: String
)

@Serializable
data class AssignedChapterDto(
    @SerialName("student_id")
    val studentId: String,
    @SerialName("chapter_id")
    val chapterId: String,
    @SerialName("is_active")
    val isActive: Boolean = true
)

@Serializable
data class StudentOverrideDto(
    @SerialName("student_id")
    val studentId: String,
    @SerialName("app_id")
    val appId: String,
    @SerialName("pass_percentage")
    val passPercentage: Int? = null,
    @SerialName("unlock_minutes")
    val unlockMinutes: Int? = null,
    @SerialName("daily_limit_minutes")
    val dailyLimitMinutes: Int? = null,
    @SerialName("is_locker_enabled")
    val isLockerEnabled: Boolean = true
)

data class ParentDashboardSnapshot(
    val parent: ParentProfileDto,
    val students: List<StudentProfileDto>,
    val classes: List<SchoolClassDto>,
    val subjects: List<SubjectDto>,
    val chapters: List<ChapterDto>,
    val apps: List<LockerAppDto>,
    val assignedByStudent: Map<String, Set<String>>,
    val overridesByStudentAndApp: Map<Pair<String, String>, StudentOverrideDto>
)

data class ChapterSyncDiff(
    val toUpsert: List<String>,
    val toDelete: List<String>,
    val clearAllForStudent: Boolean
)

data class OverrideValidationResult(
    val isValid: Boolean,
    val passPercentage: Int? = null,
    val unlockMinutes: Int? = null,
    val dailyLimitMinutes: Int? = null,
    val errorMessage: String? = null
)

object ParentDashboardHelper {

    fun parseParentProfiles(rawJson: String): List<ParentProfileDto> =
        decodeListSafe(rawJson)

    fun parseClasses(rawJson: String): List<SchoolClassDto> =
        decodeListSafe<SchoolClassDto>(rawJson).sortedBy { it.displayOrder }

    fun parseSubjects(rawJson: String): List<SubjectDto> =
        decodeListSafe<SubjectDto>(rawJson).sortedBy { it.name.lowercase() }

    fun parseChapters(rawJson: String): List<ChapterDto> =
        decodeListSafe<ChapterDto>(rawJson).sortedWith(
            compareBy<ChapterDto> { it.chapterNumber }.thenBy { it.title }
        )

    fun parseStudents(rawJson: String): List<StudentProfileDto> =
        decodeListSafe<StudentProfileDto>(rawJson).sortedBy { it.fullName.lowercase() }

    fun parseApps(rawJson: String): List<LockerAppDto> =
        decodeListSafe<LockerAppDto>(rawJson).sortedBy { appSortRank(it.code) }

    fun parseAssignedChapters(rawJson: String): List<AssignedChapterDto> =
        decodeListSafe(rawJson)

    fun parseStudentOverrides(rawJson: String): List<StudentOverrideDto> =
        decodeListSafe(rawJson)

    private inline fun <reified T> decodeListSafe(rawJson: String): List<T> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "[]") return emptyList()
        return ExamContentParser.json.decodeFromString(trimmed)
    }

    private fun appSortRank(code: String): Int = when (code) {
        SupabaseManager.APP_CODE_ANDROID_LOCKER -> 0
        "chrome_locker" -> 1
        "web" -> 2
        else -> 3
    }

    /**
     * Filters apps that support locker overrides (Android Locker & Chrome Locker first).
     */
    fun lockerAppsOnly(apps: List<LockerAppDto>): List<LockerAppDto> {
        val locker = apps.filter { it.code != "web" }
        return locker.ifEmpty { apps }
    }

    /**
     * Computes which chapter assignments need to be upserted or deleted for a student.
     * When [desiredIds] is empty, [clearAllForStudent] is true so the server falls back to
     * picking questions across all subjects and chapters of the student's class.
     */
    fun computeChapterDiff(
        previouslyActiveIds: Set<String>,
        desiredIds: Set<String>
    ): ChapterSyncDiff {
        if (desiredIds.isEmpty()) {
            return ChapterSyncDiff(
                toUpsert = emptyList(),
                toDelete = previouslyActiveIds.toList(),
                clearAllForStudent = true
            )
        }
        val toDelete = previouslyActiveIds.filter { it !in desiredIds }
        val toUpsert = desiredIds.toList()
        return ChapterSyncDiff(
            toUpsert = toUpsert,
            toDelete = toDelete,
            clearAllForStudent = false
        )
    }

    /**
     * Builds explicit JSON rows for upserting `student_assigned_chapters`.
     */
    fun buildAssignedChaptersUpsertPayload(
        studentId: String,
        chapterIds: List<String>
    ): List<JsonObject> = chapterIds.map { chapterId ->
        buildJsonObject {
            put("student_id", studentId)
            put("chapter_id", chapterId)
            put("is_active", true)
        }
    }

    /**
     * Builds explicit JSON object for upserting a `student_overrides` row.
     * Explicit nulls ensure cleared numeric fields reset to server defaults in Postgres.
     */
    fun buildStudentOverrideUpsertPayload(
        studentId: String,
        appId: String,
        passPercentage: Int?,
        unlockMinutes: Int?,
        dailyLimitMinutes: Int?,
        isLockerEnabled: Boolean
    ): JsonObject = buildJsonObject {
        put("student_id", studentId)
        put("app_id", appId)
        put("pass_percentage", passPercentage)
        put("unlock_minutes", unlockMinutes)
        put("daily_limit_minutes", dailyLimitMinutes)
        put("is_locker_enabled", isLockerEnabled)
    }

    /**
     * Builds JSON object for inserting a new child row into `public.students`
     * (allowed by RLS policy `parent_add`: `parent_id = my_parent_id() AND auth_user_id IS NULL`).
     */
    fun buildNewStudentInsertPayload(
        parentId: String,
        fullName: String,
        classId: String
    ): JsonObject = buildJsonObject {
        put("parent_id", parentId)
        put("full_name", fullName.trim())
        put("class_id", classId)
    }

    /**
     * Validates optional numeric override fields entered by a parent.
     * Blank strings are valid and map to `null` (server profile default).
     */
    fun validateOverrideInput(
        passText: String,
        unlockText: String,
        dailyLimitText: String
    ): OverrideValidationResult {
        val pass = parseOptionalInt(passText)
            ?: if (passText.trim().isNotEmpty()) {
                return OverrideValidationResult(false, errorMessage = "পাস নম্বর অবশ্যই সংখ্যায় লিখুন (১–১০০)।")
            } else null

        val unlock = parseOptionalInt(unlockText)
            ?: if (unlockText.trim().isNotEmpty()) {
                return OverrideValidationResult(false, errorMessage = "আনলক সময় অবশ্যই সংখ্যায় লিখুন (১–২৪০ মিনিট)।")
            } else null

        val daily = parseOptionalInt(dailyLimitText)
            ?: if (dailyLimitText.trim().isNotEmpty()) {
                return OverrideValidationResult(false, errorMessage = "দৈনিক সীমা অবশ্যই সংখ্যায় লিখুন (৫–৬০০ মিনিট)।")
            } else null

        if (pass != null && pass !in 1..100) {
            return OverrideValidationResult(false, errorMessage = "পাস নম্বর ১% থেকে ১০০%-এর মধ্যে হতে হবে।")
        }
        if (unlock != null && unlock !in 1..240) {
            return OverrideValidationResult(false, errorMessage = "আনলক সময় ১ থেকে ২৪০ মিনিটের মধ্যে হতে হবে।")
        }
        if (daily != null && daily !in 5..600) {
            return OverrideValidationResult(false, errorMessage = "দৈনিক সীমা ৫ থেকে ৬০০ মিনিটের মধ্যে হতে হবে।")
        }

        return OverrideValidationResult(
            isValid = true,
            passPercentage = pass,
            unlockMinutes = unlock,
            dailyLimitMinutes = daily
        )
    }

    private fun parseOptionalInt(raw: String): Int? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.toIntOrNull()
    }

    /**
     * Counts how many chapters are selected per subject ID.
     */
    fun countSelectedBySubject(
        selectedChapterIds: Set<String>,
        chapters: List<ChapterDto>
    ): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        for (ch in chapters) {
            if (ch.id in selectedChapterIds) {
                counts[ch.subjectId] = (counts[ch.subjectId] ?: 0) + 1
            }
        }
        return counts
    }

    /**
     * Builds a clear Bengali summary banner describing which chapters are currently active
     * for the selected student's locker exams.
     */
    fun buildSelectionSummaryText(
        enrolledClassName: String,
        selectedChapterIds: Set<String>,
        chapters: List<ChapterDto>
    ): String {
        if (selectedChapterIds.isEmpty()) {
            return "🌐 ডিফল্ট মোড: $enrolledClassName-এর সব বিষয় ও সব অধ্যায় থেকে মিলিয়ে প্রশ্ন আসবে"
        }
        val subjectIds = chapters
            .asSequence()
            .filter { it.id in selectedChapterIds }
            .map { it.subjectId }
            .toSet()
        return "🎯 নির্বাচিত পরীক্ষা: মোট ${selectedChapterIds.size}টি অধ্যায় (${subjectIds.size}টি বিষয়) — লকার এক্সামে শুধু এগুলো থেকেই প্রশ্ন আসবে"
    }
}
