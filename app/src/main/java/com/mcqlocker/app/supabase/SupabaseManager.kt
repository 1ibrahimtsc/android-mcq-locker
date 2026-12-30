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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Lightweight singleton managing Supabase Auth (persisted across app restarts)
 * and Postgrest RPC calls for the production v2 question-bank schema.
 *
 * Uses Ktor Android engine (HttpURLConnection) for minimal RAM footprint on Android Go.
 */
object SupabaseManager {

    const val APP_CODE_ANDROID_LOCKER = "android_locker"
    const val DEFAULT_ANDROID_LOCKER_PROFILE_ID = "5f2f8b19-8a88-437f-89a6-065fb90da355"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var supabaseClient: SupabaseClient? = null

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

    fun isConfigured(): Boolean {
        val url = BuildConfig.SUPABASE_URL.trim()
        val key = BuildConfig.SUPABASE_ANON_KEY.trim()
        return url.startsWith("https://") &&
            key.isNotEmpty() &&
            key != "YOUR_ANON_PUBLIC_KEY"
    }

    fun defaultProfileId(): String {
        return BuildConfig.SUPABASE_PROFILE_ID.trim()
            .ifEmpty { DEFAULT_ANDROID_LOCKER_PROFILE_ID }
    }

    fun requireClient(context: Context? = null): SupabaseClient {
        context?.let { init(it) }
        val existing = supabaseClient
        if (existing != null) return existing

        return synchronized(lock) {
            supabaseClient ?: buildClient().also { supabaseClient = it }
        }
    }

    private fun buildClient(): SupabaseClient {
        val ctx = checkNotNull(appContext) {
            "SupabaseManager.init(context) must be called before using SupabaseManager"
        }
        check(isConfigured()) {
            "Supabase credentials are missing in local.properties (SUPABASE_URL / SUPABASE_ANON_KEY)"
        }

        val sessionStorage = SharedPrefsSessionManager(ctx, ExamContentParser.json)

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

    // ---------- Authentication ----------

    suspend fun awaitSessionReady(context: Context? = null): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext false
        val client = requireClient(context)
        client.auth.awaitInitialization()
        client.auth.currentSessionOrNull() != null
    }

    suspend fun signInStudent(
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
            client.auth.currentUserOrNull()?.id
                ?: client.auth.currentSessionOrNull()?.user?.id
                ?: error("Signed in but user ID was not returned")
        }
    }

    suspend fun signOut(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            client.auth.signOut()
        }
    }

    suspend fun currentUserId(context: Context? = null): String? = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext null
        val client = requireClient(context)
        client.auth.awaitInitialization()
        client.auth.currentUserOrNull()?.id ?: client.auth.currentSessionOrNull()?.user?.id
    }

    suspend fun currentUserEmail(context: Context? = null): String? = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext null
        val client = requireClient(context)
        client.auth.awaitInitialization()
        client.auth.currentUserOrNull()?.email ?: client.auth.currentSessionOrNull()?.user?.email
    }

    /**
     * Quick non-suspending hint for UI badges (use [awaitSessionReady] for authoritative state).
     */
    fun hasStoredSessionHint(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(
            SharedPrefsSessionManager.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        return !prefs.getString(SharedPrefsSessionManager.KEY_SESSION, null).isNullOrBlank()
    }

    // ---------- Production v2 RPC Functions ----------

    /**
     * RPC: `get_unlock(p_app text) -> timestamptz | null`
     * Returns unlock expiration epoch millis if actively unlocked, or null if locked.
     */
    suspend fun getUnlock(
        context: Context,
        appCode: String = APP_CODE_ANDROID_LOCKER
    ): Result<Long?> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }

            val params = buildJsonObject {
                put("p_app", appCode)
            }
            val raw = client.postgrest.rpc("get_unlock", params).data
            ExamContentParser.parseUnlockTimestampResponse(raw)
        }
    }

    /**
     * RPC: `start_exam(p_profile uuid) -> TABLE(attempt_id, question_id, question_type, content)`
     * Resumes any existing `in_progress` locker attempt or starts a new server-generated exam.
     */
    suspend fun startExam(
        context: Context,
        profileId: String
    ): Result<RemoteActiveExamSession> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }
            val cleanProfileId = profileId.trim().ifEmpty { defaultProfileId() }

            val params = buildJsonObject {
                put("p_profile", cleanProfileId)
            }
            val raw = client.postgrest.rpc("start_exam", params).data
            ExamContentParser.parseStartExamResponse(raw, cleanProfileId)
        }
    }

    /**
     * RPC: `submit_exam(p_attempt uuid, p_answers jsonb) -> jsonb`
     * Performs server-side grading, mastery updates, unlock grant, and returns full result/review.
     */
    suspend fun submitExam(
        context: Context,
        attemptId: String,
        questions: List<RemoteExamQuestion>,
        answers: Map<String, RemoteAnswer>
    ): Result<RemoteExamResult> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }

            val answersJson = ExamContentParser.buildAnswersJson(questions, answers)
            val params = buildJsonObject {
                put("p_attempt", attemptId)
                put("p_answers", answersJson)
            }
            val raw = client.postgrest.rpc("submit_exam", params).data
            ExamContentParser.parseExamResultResponse(
                attemptId = attemptId,
                rawJson = raw,
                questions = questions
            )
        }
    }

    /**
     * RPC: `get_result(p_attempt uuid) -> jsonb`
     * Fetches graded score, unlock timestamp, and full per-question review for a completed attempt.
     */
    suspend fun getResult(
        context: Context,
        attemptId: String,
        questions: List<RemoteExamQuestion> = emptyList()
    ): Result<RemoteExamResult> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }

            val params = buildJsonObject {
                put("p_attempt", attemptId)
            }
            val raw = client.postgrest.rpc("get_result", params).data
            ExamContentParser.parseExamResultResponse(
                attemptId = attemptId,
                rawJson = raw,
                questions = questions
            )
        }
    }

    /**
     * Optional RPC: `claim_student(p_code text) -> uuid`
     * Links the signed-in student auth account to a parent-created student profile using a link code.
     */
    suspend fun claimStudent(
        context: Context,
        linkCode: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }

            val params = buildJsonObject {
                put("p_code", linkCode.trim())
            }
            val raw = client.postgrest.rpc("claim_student", params).data
            raw.trim().trim('"')
        }
    }

    /**
     * Loads the signed-in student's own profile, enrolled class, class subjects, chapters,
     * and parent-assigned active chapters (all authorized by existing student RLS policies).
     */
    suspend fun loadStudentStudyContext(context: Context): Result<StudentStudyContext> =
        withContext(Dispatchers.IO) {
            runCatching {
                val client = requireClient(context)
                client.auth.awaitInitialization()
                val uid = client.auth.currentUserOrNull()?.id
                    ?: client.auth.currentSessionOrNull()?.user?.id
                    ?: error("Not signed in")

                val studentsRaw = client.postgrest.from("students").select {
                    filter { eq("auth_user_id", uid) }
                }.data
                val student = ParentDashboardHelper.parseStudents(studentsRaw).firstOrNull()
                    ?: error("student not found")

                val classId = student.classId
                val className = if (!classId.isNullOrBlank()) {
                    val classesRaw = client.postgrest.from("classes").select {
                        filter { eq("id", classId) }
                    }.data
                    ParentDashboardHelper.parseClasses(classesRaw).firstOrNull()?.name ?: "শ্রেণি অনির্ধারিত"
                } else {
                    "শ্রেণি অনির্ধারিত"
                }

                val subjects = if (!classId.isNullOrBlank()) {
                    val subjectsRaw = client.postgrest.from("subjects").select {
                        filter { eq("class_id", classId) }
                        order(column = "name", order = Order.ASCENDING)
                    }.data
                    ParentDashboardHelper.parseSubjects(subjectsRaw)
                } else {
                    emptyList()
                }

                val subjectIds = subjects.map { it.id }
                val chapters = if (subjectIds.isNotEmpty()) {
                    val chaptersRaw = client.postgrest.from("chapters").select {
                        filter { isIn("subject_id", subjectIds) }
                        order(column = "chapter_number", order = Order.ASCENDING)
                    }.data
                    ParentDashboardHelper.parseChapters(chaptersRaw)
                } else {
                    emptyList()
                }

                val assignedRaw = client.postgrest.from("student_assigned_chapters").select {
                    filter {
                        eq("student_id", student.id)
                        eq("is_active", true)
                    }
                }.data
                val assignedIds = ParentDashboardHelper.parseAssignedChapters(assignedRaw)
                    .filter { it.isActive }
                    .map { it.chapterId }
                    .toSet()

                StudentStudyContext(
                    student = student,
                    className = className,
                    subjects = subjects,
                    chapters = chapters,
                    assignedChapterIds = assignedIds
                )
            }
        }

    /**
     * RPC: `study_questions(p_chapter uuid, p_limit int, p_offset int)`
     * Returns chapter questions with answer keys and Bengali explanations for Study Mode.
     */
    suspend fun fetchStudyQuestions(
        context: Context,
        chapterId: String,
        limit: Int = 50,
        offset: Int = 0
    ): Result<List<RemoteStudyQuestion>> = withContext(Dispatchers.IO) {
        runCatching {
            val client = requireClient(context)
            client.auth.awaitInitialization()
            require(client.auth.currentSessionOrNull() != null) { "Not signed in" }

            val params = buildJsonObject {
                put("p_chapter", chapterId)
                put("p_limit", limit)
                put("p_offset", offset)
            }
            val raw = client.postgrest.rpc("study_questions", params).data
            ExamContentParser.parseStudyQuestionsResponse(raw)
        }
    }

    /**
     * Converts Supabase/Postgres/network exceptions into clear messages for students & parents.
     */
    fun friendlyErrorMessage(error: Throwable): String {
        val msg = (error.message ?: "").lowercase()
        return when {
            msg.contains("invalid login credentials") ->
                "ইমেইল বা পাসওয়ার্ড ভুল হয়েছে। আবার চেষ্টা করুন।"
            msg.contains("email not confirmed") ->
                "এই ইমেইলটি এখনো ভেরিফাই করা হয়নি।"
            msg.contains("not signed in") ->
                "প্রথমে শিক্ষার্থী অ্যাকাউন্টে লগইন করুন।"
            msg.contains("student not found") ->
                "এই অ্যাকাউন্টের সাথে কোনো শিক্ষার্থী প্রোফাইল যুক্ত নেই। অভিভাবকের দেওয়া লিংক কোড দিয়ে যুক্ত করুন।"
            msg.contains("cooldown") ->
                "আগের পরীক্ষায় পাস না হওয়ায় কিছুক্ষণ (৫ মিনিট) অপেক্ষা করে আবার চেষ্টা করুন।"
            msg.contains("wrong class") ->
                "এই এক্সাম প্রোফাইলটি শিক্ষার্থীর শ্রেণির সাথে মিলছে না।"
            msg.contains("no questions") ->
                "এই প্রোফাইল বা শ্রেণির জন্য সার্ভারে এখনো কোনো প্রশ্ন পাওয়া যায়নি।"
            msg.contains("profile not found") ->
                "এক্সাম প্রোফাইল UUID সার্ভারে পাওয়া যায়নি। অভিভাবক সেটিংস থেকে যাচাই করুন।"
            msg.contains("invalid attempt") ->
                "এই পরীক্ষার সেশনটি আর বৈধ নয়। নতুন পরীক্ষা শুরু করুন।"
            msg.contains("invalid code") ->
                "লিংক কোডটি সঠিক নয় বা আগেই ব্যবহৃত হয়েছে।"
            msg.contains("unable to resolve host") ||
                msg.contains("unknownhostexception") ||
                msg.contains("timeout") ||
                msg.contains("connect") ->
                "ইন্টারনেট সংযোগ পাওয়া যায়নি। Wi-Fi বা মোবাইল ডেটা চালু করে আবার চেষ্টা করুন।"
            else -> error.message?.take(180) ?: "অজানা সার্ভার ত্রুটি ঘটেছে।"
        }
    }

    /**
     * Lightweight SharedPreferences-backed SessionManager so Supabase Auth persists
     * cleanly across app restarts and device reboots on Android Go.
     */
    private class SharedPrefsSessionManager(
        context: Context,
        private val json: Json
    ) : SessionManager {

        companion object {
            const val PREFS_NAME = "supabase_auth_session_prefs"
            const val KEY_SESSION = "user_session_json"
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
