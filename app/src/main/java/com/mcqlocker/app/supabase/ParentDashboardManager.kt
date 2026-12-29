package com.mcqlocker.app.supabase

import android.content.Context
import com.mcqlocker.app.BuildConfig
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import io.ktor.client.engine.android.Android
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Isolated Supabase client for Parent Dashboard authentication and management.
 *
 * Uses its own SharedPreferences session store (`supabase_parent_auth_session_prefs`)
 * so a parent signing in or out on the child's device NEVER disturbs or signs out
 * the student's active locker session in [SupabaseManager].
 */
object ParentDashboardManager {

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var parentClient: SupabaseClient? = null

    private val lock = Any()

    fun init(context: Context) {
        if (appContext == null) {
            synchronized(lock) {
                if (appContext == null) {
                    appContext = context.applicationContext
                }
            }
        }
    }

    fun requireClient(context: Context? = null): SupabaseClient {
        context?.let { init(it) }
        val existing = parentClient
        if (existing != null) return existing

        return synchronized(lock) {
            parentClient ?: buildParentClient().also { parentClient = it }
        }
    }

    private fun buildParentClient(): SupabaseClient {
        val ctx = checkNotNull(appContext) {
            "ParentDashboardManager.init(context) must be called first"
        }
        check(SupabaseManager.isConfigured()) {
            "Supabase credentials are missing in local.properties (SUPABASE_URL / SUPABASE_ANON_KEY)"
        }

        val sessionStorage = ParentPrefsSessionManager(ctx, ExamContentParser.json)

        return createSupabaseClient(
            supabaseUrl = BuildConfig.SUPABASE_URL.trim(),
            supabaseKey = BuildConfig.SUPABASE_ANON_KEY.trim()
        ) {
            httpEngine = Android.create {
                connectTimeout = 15_000
                socketTimeout = 20_000
            }
            install(Auth) {
                sessionManager = sessionStorage
                autoLoadFromStorage = true
                autoSaveToStorage = true
                alwaysAutoRefresh = true
            }
            install(Postgrest)
        }
    }

    // ---------- Isolated Parent Auth ----------

    suspend fun awaitParentSessionReady(context: Context? = null): Boolean =
        withContext(Dispatchers.IO) {
            if (!SupabaseManager.isConfigured()) return@withContext false
            val client = requireClient(context)
            client.auth.awaitInitialization()
            client.auth.currentSessionOrNull() != null
        }

    suspend fun currentParentEmail(context: Context? = null): String? =
        withContext(Dispatchers.IO) {
            if (!SupabaseManager.isConfigured()) return@withContext null
            val client = requireClient(context)
            client.auth.awaitInitialization()
            client.auth.currentUserOrNull()?.email
                ?: client.auth.currentSessionOrNull()?.user?.email
        }

    suspend fun signInParent(
        context: Context,
        email: String,
        password: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            client.auth.signInWith(Email) {
                this.email = email.trim()
                this.password = password
            }
            val uid = client.auth.currentUserOrNull()?.id
                ?: client.auth.currentSessionOrNull()?.user?.id
                ?: error("Signed in but user ID was not returned")

            // Verify this auth user actually belongs to a Parent row
            val parentsRaw = client.postgrest.from("parents").select {
                filter { eq("auth_user_id", uid) }
            }.data
            val parentRows = ParentDashboardHelper.parseParentProfiles(parentsRaw)
            if (parentRows.isEmpty()) {
                runCatching { client.auth.signOut() }
                error("not a parent account")
            }
            uid
        }
    }

    suspend fun signOutParent(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            client.auth.signOut()
        }
    }

    // ---------- Dashboard Data Queries & Writes ----------

    suspend fun loadDashboardSnapshot(context: Context): Result<ParentDashboardSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = requireClient(context)
                client.auth.awaitInitialization()
                val uid = client.auth.currentUserOrNull()?.id
                    ?: client.auth.currentSessionOrNull()?.user?.id
                    ?: error("parent not signed in")

                val parentsRaw = client.postgrest.from("parents").select {
                    filter { eq("auth_user_id", uid) }
                }.data
                val parent = ParentDashboardHelper.parseParentProfiles(parentsRaw).firstOrNull()
                    ?: error("not a parent account")

                val studentsRaw = client.postgrest.from("students").select {
                    filter { eq("parent_id", parent.id) }
                }.data
                val students = ParentDashboardHelper.parseStudents(studentsRaw)

                val classesRaw = client.postgrest.from("classes").select {
                    order(column = "display_order", order = Order.ASCENDING)
                }.data
                val classes = ParentDashboardHelper.parseClasses(classesRaw)

                val subjectsRaw = client.postgrest.from("subjects").select {
                    order(column = "name", order = Order.ASCENDING)
                }.data
                val subjects = ParentDashboardHelper.parseSubjects(subjectsRaw)

                val chaptersRaw = client.postgrest.from("chapters").select {
                    order(column = "chapter_number", order = Order.ASCENDING)
                }.data
                val chapters = ParentDashboardHelper.parseChapters(chaptersRaw)

                val appsRaw = client.postgrest.from("apps").select().data
                val apps = ParentDashboardHelper.parseApps(appsRaw)

                val studentIds = students.map { it.id }
                val assignedList = if (studentIds.isNotEmpty()) {
                    val raw = client.postgrest.from("student_assigned_chapters").select {
                        filter {
                            isIn("student_id", studentIds)
                            eq("is_active", true)
                        }
                    }.data
                    ParentDashboardHelper.parseAssignedChapters(raw)
                } else {
                    emptyList()
                }

                val overridesList = if (studentIds.isNotEmpty()) {
                    val raw = client.postgrest.from("student_overrides").select {
                        filter {
                            isIn("student_id", studentIds)
                        }
                    }.data
                    ParentDashboardHelper.parseStudentOverrides(raw)
                } else {
                    emptyList()
                }

                val assignedByStudent = assignedList
                    .filter { it.isActive }
                    .groupBy { it.studentId }
                    .mapValues { (_, list) -> list.map { it.chapterId }.toSet() }

                val overridesByKey = overridesList.associateBy { it.studentId to it.appId }

                ParentDashboardSnapshot(
                    parent = parent,
                    students = students,
                    classes = classes,
                    subjects = subjects,
                    chapters = chapters,
                    apps = apps,
                    assignedByStudent = assignedByStudent,
                    overridesByStudentAndApp = overridesByKey
                )
            }
        }

    /**
     * Synchronizes `student_assigned_chapters` for a single student.
     * - If [desiredIds] is empty: deletes all rows for [studentId], so locker exams pull from
     *   all subjects & chapters of the student's enrolled class.
     * - Otherwise: deletes removed rows and upserts selected rows with `is_active = true`.
     */
    suspend fun saveAssignedChapters(
        context: Context,
        studentId: String,
        previouslyActiveIds: Set<String>,
        desiredIds: Set<String>
    ): Result<Set<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "parent not signed in" }

            val diff = ParentDashboardHelper.computeChapterDiff(previouslyActiveIds, desiredIds)

            if (diff.clearAllForStudent) {
                client.postgrest.from("student_assigned_chapters").delete {
                    filter {
                        eq("student_id", studentId)
                    }
                }
            } else {
                if (diff.toDelete.isNotEmpty()) {
                    client.postgrest.from("student_assigned_chapters").delete {
                        filter {
                            eq("student_id", studentId)
                            isIn("chapter_id", diff.toDelete)
                        }
                    }
                }
                if (diff.toUpsert.isNotEmpty()) {
                    val payload = ParentDashboardHelper.buildAssignedChaptersUpsertPayload(
                        studentId = studentId,
                        chapterIds = diff.toUpsert
                    )
                    client.postgrest.from("student_assigned_chapters").upsert(payload) {
                        onConflict = "student_id,chapter_id"
                    }
                }
            }

            desiredIds.toSet()
        }
    }

    /**
     * Upserts per-student, per-app exam rules into `public.student_overrides`.
     */
    suspend fun saveStudentOverride(
        context: Context,
        studentId: String,
        appId: String,
        passPercentage: Int?,
        unlockMinutes: Int?,
        dailyLimitMinutes: Int?,
        isLockerEnabled: Boolean
    ): Result<StudentOverrideDto> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "parent not signed in" }

            val payload = ParentDashboardHelper.buildStudentOverrideUpsertPayload(
                studentId = studentId,
                appId = appId,
                passPercentage = passPercentage,
                unlockMinutes = unlockMinutes,
                dailyLimitMinutes = dailyLimitMinutes,
                isLockerEnabled = isLockerEnabled
            )
            client.postgrest.from("student_overrides").upsert(payload) {
                onConflict = "student_id,app_id"
            }

            StudentOverrideDto(
                studentId = studentId,
                appId = appId,
                passPercentage = passPercentage,
                unlockMinutes = unlockMinutes,
                dailyLimitMinutes = dailyLimitMinutes,
                isLockerEnabled = isLockerEnabled
            )
        }
    }

    /**
     * Removes a student's override row for an app so default server `exam_profiles` rules apply.
     */
    suspend fun deleteStudentOverride(
        context: Context,
        studentId: String,
        appId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "parent not signed in" }

            client.postgrest.from("student_overrides").delete {
                filter {
                    eq("student_id", studentId)
                    eq("app_id", appId)
                }
            }
            Unit
        }
    }

    /**
     * Creates a new child student profile under this parent (`students.parent_add` RLS policy).
     */
    suspend fun addStudent(
        context: Context,
        parentId: String,
        fullName: String,
        classId: String
    ): Result<StudentProfileDto> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "parent not signed in" }

            val payload = ParentDashboardHelper.buildNewStudentInsertPayload(
                parentId = parentId,
                fullName = fullName,
                classId = classId
            )
            val raw = client.postgrest.from("students").insert(payload) {
                select()
            }.data
            ParentDashboardHelper.parseStudents(raw).firstOrNull()
                ?: error("Student created but row was not returned")
        }
    }

    fun friendlyErrorMessage(error: Throwable): String {
        val msg = (error.message ?: "").lowercase()
        return when {
            msg.contains("not a parent account") ->
                "এই ইমেইলটি অভিভাবক (Parent) অ্যাকাউন্ট হিসেবে নিবন্ধিত নয়। অনুগ্রহ করে অভিভাবকের ইমেইল দিয়ে লগইন করুন।"
            msg.contains("parent not signed in") ->
                "প্রথমে অভিভাবক (Parent) অ্যাকাউন্টে লগইন করুন।"
            msg.contains("invalid login credentials") ->
                "অভিভাবকের ইমেইল বা পাসওয়ার্ড ভুল হয়েছে। আবার চেষ্টা করুন।"
            msg.contains("row-level security") || msg.contains("permission denied") ->
                "এই পরিবর্তন করার অনুমতি নেই। সঠিক অভিভাবক অ্যাকাউন্টে লগইন আছে কিনা যাচাই করুন।"
            msg.contains("unable to resolve host") ||
                msg.contains("unknownhostexception") ||
                msg.contains("timeout") ||
                msg.contains("connect") ->
                "ইন্টারনেট সংযোগ পাওয়া যায়নি। Wi-Fi বা মোবাইল ডেটা চালু করে আবার চেষ্টা করুন।"
            else -> error.message?.take(180) ?: "অজানা সার্ভার ত্রুটি ঘটেছে।"
        }
    }

    private class ParentPrefsSessionManager(
        context: Context,
        private val json: Json
    ) : SessionManager {

        companion object {
            const val PREFS_NAME = "supabase_parent_auth_session_prefs"
            const val KEY_SESSION = "parent_user_session_json"
        }

        private val prefs = context.applicationContext.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        )

        override suspend fun saveSession(session: UserSession) {
            val encoded = json.encodeToString(UserSession.serializer(), session)
            prefs.edit().putString(KEY_SESSION, encoded).apply()
        }

        override suspend fun loadSession(): UserSession? {
            val raw = prefs.getString(KEY_SESSION, null) ?: return null
            return try {
                json.decodeFromString(UserSession.serializer(), raw)
            } catch (_: Exception) {
                null
            }
        }

        override suspend fun deleteSession() {
            prefs.edit().remove(KEY_SESSION).apply()
        }
    }
}
