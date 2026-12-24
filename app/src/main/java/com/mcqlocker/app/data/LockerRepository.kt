package com.mcqlocker.app.data

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mcqlocker.app.model.ActiveQuizSession
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.model.Question
import com.mcqlocker.app.model.QuestionStat
import com.mcqlocker.app.model.QuizHistoryRecord
import com.mcqlocker.app.service.SettingsLockPolicy
import com.mcqlocker.app.supabase.ExamContentParser
import com.mcqlocker.app.supabase.RemoteActiveExamSession
import com.mcqlocker.app.supabase.RemoteExamQuestion
import com.mcqlocker.app.supabase.SupabaseManager
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import kotlin.math.abs

/**
 * Thread-safe local persistence for questions, mastery stats (1-month cooldown),
 * retry queue, unlock timer state, locked apps list, and parent settings.
 */
class LockerRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    private val statsFile = File(appContext.filesDir, "question_stats.json")
    private val customQuestionsFile = File(appContext.filesDir, "custom_questions.json")
    private val historyFile = File(appContext.filesDir, "quiz_history.json")
    private val sessionFile = File(appContext.filesDir, "active_quiz_session.json")
    private val remoteSessionFile = File(appContext.filesDir, "remote_exam_session.json")
    private val lastRemoteQuestionsFile = File(appContext.filesDir, "last_remote_questions.json")

    companion object {
        private const val PREFS_NAME = "mcq_app_locker_prefs"
        private const val KEY_CONFIG = "locker_config"
        private const val KEY_UNLOCKED_UNTIL = "unlocked_until_ms"
        private const val KEY_SETTINGS_UNLOCKED_UNTIL = "settings_pin_unlocked_until_ms"
        private const val KEY_LOCKED_APPS = "locked_apps_set"
        private const val KEY_LOCKED_APPS_INITIALIZED = "locked_apps_initialized"
        private const val KEY_RETRY_QUEUE = "retry_queue_json"
        private const val KEY_YT_BLOCK_COUNT = "yt_download_block_count"
        private const val KEY_LAST_REMOTE_ATTEMPT_ID = "last_remote_attempt_id"
        private const val KEY_LAST_REMOTE_QUESTIONS_ATTEMPT_ID = "last_remote_questions_attempt_id"

        /** Default browsers, YouTube, and common video/social apps pre-selected on first install */
        val DEFAULT_LOCK_CANDIDATE_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.sec.android.app.sbrowser", // Samsung Internet on Galaxy A03
            "org.mozilla.firefox",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.UCMobile.intl",
            "com.google.android.youtube",
            "com.google.android.apps.youtube.kids",
            "com.google.android.apps.youtube.music",
            "com.zhiliaoapp.musically", // TikTok
            "com.ss.android.ugc.trill",
            "com.facebook.katana",
            "com.facebook.lite",
            "com.instagram.android",
            "com.netflix.mediaclient",
            "com.roblox.client",
            "com.kiloo.subwaysurf",
            "com.dts.freefireth",
            "com.dts.freefiremax",
            "com.tencent.ig",
            "com.pubg.imobile",
            "com.mojang.minecraftpe",
            "com.supercell.clashofclans",
            "com.ludo.king",
            "com.outfit7.mytalkingtomfree",
            "com.outfit7.talkingtomgoldrun",
            "com.imangi.templerun2",
            "com.fingersoft.hillclimb"
        )

        /** Known YouTube / Video downloader apps — ALWAYS blocked when YouTube download blocking is ON */
        val YOUTUBE_DOWNLOADER_PACKAGES = setOf(
            "com.snaptube.premium",
            "com.dayuwuxian.dandan",
            "com.nemo.vidmate",
            "com.video.vidmate",
            "com.junkfood.seal",
            "org.schabi.newpipe",
            "devian.tubemate.v3",
            "devian.tubemate.home",
            "com.kapp.youtube.final", // YMusic
            "com.deniscerri.ytdl", // YTDLnis
            "com.yausername.dvd",
            "com.videoder.android",
            "com.ins.tubemate",
            "com.allvideodownloader.videodownloader",
            "video.downloader.videodownloader"
        )

        @Volatile
        private var instance: LockerRepository? = null

        fun getInstance(context: Context): LockerRepository {
            return instance ?: synchronized(this) {
                instance ?: LockerRepository(context).also { instance = it }
            }
        }
    }

    // ---------- Config ----------

    @Synchronized
    fun getConfig(): LockerConfig {
        val json = prefs.getString(KEY_CONFIG, null) ?: return LockerConfig()
        return try {
            gson.fromJson(json, LockerConfig::class.java) ?: LockerConfig()
        } catch (_: Exception) {
            LockerConfig()
        }
    }

    @Synchronized
    fun saveConfig(config: LockerConfig) {
        prefs.edit().putString(KEY_CONFIG, gson.toJson(config)).apply()
    }

    // ---------- Unlock Timer State ----------

    fun getUnlockedUntilMs(): Long = prefs.getLong(KEY_UNLOCKED_UNTIL, 0L)

    fun isCurrentlyUnlocked(nowMs: Long = System.currentTimeMillis()): Boolean {
        return getUnlockedUntilMs() > nowMs
    }

    fun getRemainingUnlockMs(nowMs: Long = System.currentTimeMillis()): Long {
        return (getUnlockedUntilMs() - nowMs).coerceAtLeast(0L)
    }

    @Synchronized
    fun grantUnlock(minutes: Int, nowMs: Long = System.currentTimeMillis()): Long {
        val until = nowMs + minutes.coerceAtLeast(1) * 60_000L
        prefs.edit().putLong(KEY_UNLOCKED_UNTIL, until).apply()
        return until
    }

    @Synchronized
    fun forceLockNow() {
        prefs.edit()
            .putLong(KEY_UNLOCKED_UNTIL, 0L)
            .putLong(KEY_SETTINGS_UNLOCKED_UNTIL, 0L)
            .apply()
    }

    // ---------- Parent-PIN-Only Lock State for com.android.settings ----------

    fun getSettingsUnlockedUntilMs(): Long = prefs.getLong(KEY_SETTINGS_UNLOCKED_UNTIL, 0L)

    fun isSettingsPinUnlocked(nowMs: Long = System.currentTimeMillis()): Boolean {
        return getSettingsUnlockedUntilMs() > nowMs
    }

    @Synchronized
    fun grantSettingsPinUnlock(
        minutes: Int = SettingsLockPolicy.DEFAULT_PIN_UNLOCK_MINUTES,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val until = nowMs + minutes.coerceAtLeast(1) * 60_000L
        prefs.edit().putLong(KEY_SETTINGS_UNLOCKED_UNTIL, until).apply()
        return until
    }

    @Synchronized
    fun lockSettingsNow() {
        prefs.edit().putLong(KEY_SETTINGS_UNLOCKED_UNTIL, 0L).apply()
    }

    fun isSettingsPackage(packageName: String?): Boolean {
        return SettingsLockPolicy.isSettingsPackage(packageName)
    }

    /**
     * Always locks `com.android.settings` behind Parent PIN when locker is enabled,
     * completely independent of the student's exam unlock timer.
     */
    fun shouldEnforceSettingsPinLock(
        packageName: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        return SettingsLockPolicy.shouldLockSettings(
            packageName = packageName,
            lockerEnabled = getConfig().lockerEnabled,
            settingsPinUnlockedUntilMs = getSettingsUnlockedUntilMs(),
            nowMs = nowMs
        )
    }

    /**
     * Synchronizes local unlock expiration with the authoritative server timestamp from
     * `get_unlock("android_locker")` or `submit_exam`.
     */
    @Synchronized
    fun syncUnlockedUntilMs(
        serverUnlockedUntilMs: Long?,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val next = if (serverUnlockedUntilMs != null && serverUnlockedUntilMs > nowMs) {
            serverUnlockedUntilMs
        } else {
            0L
        }
        prefs.edit().putLong(KEY_UNLOCKED_UNTIL, next).apply()
        return next
    }

    fun getEffectiveExamProfileId(): String {
        val configured = getConfig().examProfileId?.trim().orEmpty()
        return configured.ifEmpty { SupabaseManager.defaultProfileId() }
    }

    // ---------- Remote Supabase Exam Session & Last Result Cache ----------

    @Synchronized
    fun getRemoteActiveSession(): RemoteActiveExamSession? {
        if (!remoteSessionFile.exists()) return null
        return try {
            val raw = remoteSessionFile.readText(Charsets.UTF_8)
            ExamContentParser.json.decodeFromString(RemoteActiveExamSession.serializer(), raw)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun saveRemoteActiveSession(session: RemoteActiveExamSession?) {
        if (session == null) {
            if (remoteSessionFile.exists()) remoteSessionFile.delete()
            return
        }
        val encoded = ExamContentParser.json.encodeToString(
            RemoteActiveExamSession.serializer(),
            session
        )
        writeAtomic(remoteSessionFile, encoded)
    }

    fun getLastCompletedAttemptId(): String? {
        return prefs.getString(KEY_LAST_REMOTE_ATTEMPT_ID, null)?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun saveLastCompletedAttempt(
        attemptId: String,
        questions: List<RemoteExamQuestion>
    ) {
        prefs.edit()
            .putString(KEY_LAST_REMOTE_ATTEMPT_ID, attemptId)
            .putString(KEY_LAST_REMOTE_QUESTIONS_ATTEMPT_ID, attemptId)
            .apply()
        val encoded = ExamContentParser.json.encodeToString(
            ListSerializer(RemoteExamQuestion.serializer()),
            questions
        )
        writeAtomic(lastRemoteQuestionsFile, encoded)
    }

    @Synchronized
    fun getCachedQuestionsForAttempt(attemptId: String): List<RemoteExamQuestion> {
        val cachedId = prefs.getString(KEY_LAST_REMOTE_QUESTIONS_ATTEMPT_ID, null)
        if (cachedId != attemptId || !lastRemoteQuestionsFile.exists()) return emptyList()
        return try {
            val raw = lastRemoteQuestionsFile.readText(Charsets.UTF_8)
            ExamContentParser.json.decodeFromString(
                ListSerializer(RemoteExamQuestion.serializer()),
                raw
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clearRemoteExamCache() {
        if (remoteSessionFile.exists()) remoteSessionFile.delete()
        if (lastRemoteQuestionsFile.exists()) lastRemoteQuestionsFile.delete()
        prefs.edit()
            .remove(KEY_LAST_REMOTE_ATTEMPT_ID)
            .remove(KEY_LAST_REMOTE_QUESTIONS_ATTEMPT_ID)
            .apply()
    }

    // ---------- Locked Apps Selection ----------

    @Synchronized
    fun getLockedPackages(): Set<String> {
        if (!prefs.getBoolean(KEY_LOCKED_APPS_INITIALIZED, false)) {
            val defaults = detectDefaultLockableApps()
            prefs.edit()
                .putStringSet(KEY_LOCKED_APPS, defaults)
                .putBoolean(KEY_LOCKED_APPS_INITIALIZED, true)
                .apply()
            return defaults
        }
        return prefs.getStringSet(KEY_LOCKED_APPS, emptySet())?.toSet() ?: emptySet()
    }

    @Synchronized
    fun saveLockedPackages(packages: Set<String>) {
        val sanitized = packages.filter {
            it != appContext.packageName && !SettingsLockPolicy.isSettingsPackage(it)
        }.toSet()
        prefs.edit()
            .putStringSet(KEY_LOCKED_APPS, sanitized)
            .putBoolean(KEY_LOCKED_APPS_INITIALIZED, true)
            .apply()
    }

    fun isAppLocked(packageName: String): Boolean {
        if (packageName == appContext.packageName) return false
        if (SettingsLockPolicy.isSettingsPackage(packageName)) return false
        return packageName in getLockedPackages()
    }

    fun isYoutubeDownloaderApp(packageName: String): Boolean {
        if (packageName in YOUTUBE_DOWNLOADER_PACKAGES) return true
        val lower = packageName.lowercase()
        return lower.contains("vidmate") ||
            lower.contains("snaptube") ||
            lower.contains("tubemate") ||
            lower.contains("ytdl") ||
            lower.contains("videoder") ||
            lower.contains("newpipe")
    }

    /**
     * Automatically detects installed Chrome, Samsung Browser, YouTube, and Games on Samsung Galaxy A03.
     */
    private fun detectDefaultLockableApps(): Set<String> {
        val result = mutableSetOf<String>()
        result.addAll(DEFAULT_LOCK_CANDIDATE_PACKAGES)

        try {
            val pm = appContext.packageManager
            val installed = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (info in installed) {
                if (info.packageName == appContext.packageName) continue
                val isGame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    info.category == ApplicationInfo.CATEGORY_GAME ||
                        (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                } else {
                    @Suppress("DEPRECATION")
                    (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                }
                if (isGame) {
                    result.add(info.packageName)
                }
            }
        } catch (_: Exception) {
            // Keep default set
        }
        return result
    }

    // ---------- Questions Bank (Bundled + Custom) ----------

    fun getBundledQuestions(): List<Question> {
        return try {
            appContext.assets.open("questions.json").bufferedReader(Charsets.UTF_8).use { reader ->
                val type = object : TypeToken<List<Question>>() {}.type
                gson.fromJson<List<Question>>(reader, type) ?: emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getCustomQuestions(): List<Question> {
        if (!customQuestionsFile.exists()) return emptyList()
        return try {
            val type = object : TypeToken<List<Question>>() {}.type
            gson.fromJson<List<Question>>(customQuestionsFile.readText(Charsets.UTF_8), type)
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveCustomQuestions(questions: List<Question>) {
        writeAtomic(customQuestionsFile, gson.toJson(questions))
    }

    fun getAllQuestions(): List<Question> {
        val merged = LinkedHashMap<String, Question>()
        getBundledQuestions().forEach { merged[it.id] = it }
        getCustomQuestions().forEach { merged[it.id] = it }
        return merged.values.toList()
    }

    /**
     * Imports a JSON array of questions (compatible with mcq-browser-locker options.js format).
     * Returns Pair(importedCount, skippedCount).
     */
    @Synchronized
    fun importQuestionsFromJson(jsonText: String): Pair<Int, Int> {
        val type = object : TypeToken<List<Question>>() {}.type
        val parsed: List<Question> = gson.fromJson(jsonText, type) ?: return 0 to 0

        val existing = getCustomQuestions().associateBy { it.id }.toMutableMap()
        var imported = 0
        var skipped = 0

        for (raw in parsed) {
            val subject = raw.subject.trim().ifEmpty { "math" }
            val qText = raw.q.trim()
            val cleanOptions = raw.options.map { it.trim() }.filter { it.isNotEmpty() }
            val validOptions = cleanOptions.size in 2..6 && cleanOptions.toSet().size == cleanOptions.size
            val validAnswer = raw.answer in cleanOptions.indices

            if (qText.isEmpty() || !validOptions || !validAnswer) {
                skipped++
                continue
            }

            val id = raw.id.trim().ifEmpty { "c:" + abs(qText.hashCode()).toString(36) }
            val normalized = Question(
                id = id,
                subject = if (subject in listOf("bn", "en", "math", "sci")) subject else "math",
                q = qText,
                options = cleanOptions,
                answer = raw.answer,
                explanation = raw.explanation.trim(),
                typeWord = raw.typeWord.trim(),
                speakOptions = raw.speakOptions,
                tts = raw.tts
            )
            existing[id] = normalized
            imported++
        }

        saveCustomQuestions(existing.values.toList())
        return imported to skipped
    }

    @Synchronized
    fun addSingleCustomQuestion(question: Question) {
        val existing = getCustomQuestions().associateBy { it.id }.toMutableMap()
        val id = question.id.ifBlank { "c:" + abs(question.q.hashCode()).toString(36) }
        existing[id] = question.copy(id = id)
        saveCustomQuestions(existing.values.toList())
    }

    // ---------- Question Stats & 1-Month Mastery Tracking ----------

    @Synchronized
    fun getQuestionStats(): Map<String, QuestionStat> {
        if (!statsFile.exists()) return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, QuestionStat>>() {}.type
            gson.fromJson<Map<String, QuestionStat>>(statsFile.readText(Charsets.UTF_8), type)
                ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    fun saveQuestionStats(stats: Map<String, QuestionStat>) {
        writeAtomic(statsFile, gson.toJson(stats))
    }

    // ---------- Retry Queue (Wrong Answers) ----------

    @Synchronized
    fun getRetryQueue(): List<String> {
        val json = prefs.getString(KEY_RETRY_QUEUE, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson<List<String>>(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveRetryQueue(ids: List<String>) {
        prefs.edit().putString(KEY_RETRY_QUEUE, gson.toJson(ids.distinct())).apply()
    }

    // ---------- Active Quiz Session ----------

    @Synchronized
    fun getActiveSession(): ActiveQuizSession? {
        if (!sessionFile.exists()) return null
        return try {
            gson.fromJson(sessionFile.readText(Charsets.UTF_8), ActiveQuizSession::class.java)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun saveActiveSession(session: ActiveQuizSession?) {
        if (session == null) {
            if (sessionFile.exists()) sessionFile.delete()
            return
        }
        writeAtomic(sessionFile, gson.toJson(session))
    }

    // ---------- Quiz History ----------

    @Synchronized
    fun getHistory(): List<QuizHistoryRecord> {
        if (!historyFile.exists()) return emptyList()
        return try {
            val type = object : TypeToken<List<QuizHistoryRecord>>() {}.type
            gson.fromJson<List<QuizHistoryRecord>>(historyFile.readText(Charsets.UTF_8), type)
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun appendHistory(record: QuizHistoryRecord) {
        val list = getHistory().toMutableList()
        list.add(record)
        val trimmed = if (list.size > 200) list.takeLast(200) else list
        writeAtomic(historyFile, gson.toJson(trimmed))
    }

    @Synchronized
    fun resetLearningProgress() {
        if (statsFile.exists()) statsFile.delete()
        if (historyFile.exists()) historyFile.delete()
        if (sessionFile.exists()) sessionFile.delete()
        prefs.edit().remove(KEY_RETRY_QUEUE).apply()
    }

    // ---------- YouTube Download Block Counter ----------

    fun incrementYoutubeDownloadBlockCount(): Int {
        val next = prefs.getInt(KEY_YT_BLOCK_COUNT, 0) + 1
        prefs.edit().putInt(KEY_YT_BLOCK_COUNT, next).apply()
        return next
    }

    fun getYoutubeDownloadBlockCount(): Int = prefs.getInt(KEY_YT_BLOCK_COUNT, 0)

    private fun writeAtomic(file: File, content: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
