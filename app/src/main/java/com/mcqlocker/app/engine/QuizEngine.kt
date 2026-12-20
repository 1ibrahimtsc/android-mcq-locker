package com.mcqlocker.app.engine

import com.mcqlocker.app.model.ActiveQuizSession
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.model.Question
import com.mcqlocker.app.model.QuestionReviewItem
import com.mcqlocker.app.model.QuestionStat
import com.mcqlocker.app.model.QuizQuestionItem
import com.mcqlocker.app.model.QuizResult
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure Kotlin MCQ generation, mastery tracking, and grading engine.
 *
 * Rules implemented:
 * 1. Exactly [LockerConfig.quizSize] (default 10) MCQs per quiz.
 * 2. Passing threshold is [LockerConfig.passPercent] (default 80% -> 8/10).
 * 3. Questions answered correctly [LockerConfig.masteryStreakThreshold] (4 or 5) times in a row
 *    are muted for [LockerConfig.masteryCooldownDays] (30 days / 1 month).
 * 4. Wrongly answered questions are added to the retry queue and come back in the next exam
 *    combined with new (unseen) questions to make up 10 questions.
 * 5. Evaluation returns full details for BOTH correct and wrong answers.
 */
class QuizEngine(private val random: Random = Random.Default) {

    companion object {
        const val DAY_MS: Long = 24L * 60L * 60L * 1000L
        val SUBJECT_ORDER = listOf("bn", "en", "math", "sci")

        fun subjectDisplayName(code: String): String = when (code) {
            "bn" -> "বাংলা"
            "en" -> "English"
            "math" -> "গণিত"
            "sci" -> "বিজ্ঞান"
            else -> code
        }
    }

    data class SubmissionOutcome(
        val result: QuizResult,
        val updatedStats: Map<String, QuestionStat>,
        val updatedRetryQueue: List<String>
    )

    /**
     * Generates a new quiz session combining previously wrong questions with new questions,
     * while excluding questions mastered (4/5 consecutive correct) within the past 1 month.
     */
    fun createQuizSession(
        allQuestions: List<Question>,
        stats: Map<String, QuestionStat>,
        retryQueue: List<String>,
        config: LockerConfig,
        nowMs: Long = System.currentTimeMillis()
    ): ActiveQuizSession {
        val validQuestions = allQuestions.filter {
            it.id.isNotBlank() &&
                it.q.isNotBlank() &&
                it.options.size >= 2 &&
                it.answer in it.options.indices
        }

        val targetSize = minOf(config.quizSize.coerceAtLeast(1), validQuestions.size)
        val byId = validQuestions.associateBy { it.id }

        // Exclude questions muted for 1 month (consecutiveCorrect >= 4/5)
        val nonMuted = validQuestions.filter { q ->
            val st = stats[q.id]
            st == null || !st.isMuted(nowMs)
        }

        // Fallback if almost all questions are mastered for 1 month so exam can still run
        val eligiblePool: List<Question> = if (nonMuted.size >= targetSize) {
            nonMuted
        } else {
            val remainingNeeded = targetSize - nonMuted.size
            val mutedSortedSoonest = validQuestions
                .filter { q -> stats[q.id]?.isMuted(nowMs) == true }
                .sortedBy { q -> stats[q.id]?.mutedUntilMs ?: Long.MAX_VALUE }
                .take(remainingNeeded)
            nonMuted + mutedSortedSoonest
        }

        val eligibleIds = eligiblePool.map { it.id }.toHashSet()
        val chosen = mutableListOf<Pair<Question, Boolean>>() // (question, isFromRetry)
        val usedIds = HashSet<String>()

        // 1. Add previously wrong questions from retryQueue (cap so new questions also join!)
        val nonRetryAvailableCount = eligiblePool.count { it.id !in retryQueue }
        val maxRetries = if (nonRetryAvailableCount > 0) {
            minOf(config.maxRetryPerQuiz.coerceAtLeast(1), targetSize - 1)
        } else {
            targetSize
        }

        val uniqueRetryCandidates = retryQueue
            .distinct()
            .filter { it in eligibleIds }
            .shuffled(random)

        for (id in uniqueRetryCandidates) {
            if (chosen.size >= maxRetries) break
            val q = byId[id] ?: continue
            if (usedIds.add(q.id)) {
                chosen.add(q to true)
            }
        }

        // 2. Fill remaining slots prioritizing NEW (never-seen) questions first
        val unseenCandidates = eligiblePool
            .filter { it.id !in usedIds && (stats[it.id]?.seen ?: 0) == 0 }
            .toMutableList()

        while (chosen.size < targetSize && unseenCandidates.isNotEmpty()) {
            val picked = pickBalancedSubject(unseenCandidates, chosen.map { it.first })
            unseenCandidates.remove(picked)
            if (usedIds.add(picked.id)) {
                chosen.add(picked to false)
            }
        }

        // 3. If fewer unseen questions remain, fill remaining slots with weighted seen eligible questions
        val seenCandidates = eligiblePool
            .filter { it.id !in usedIds }
            .toMutableList()

        while (chosen.size < targetSize && seenCandidates.isNotEmpty()) {
            val picked = weightedPick(seenCandidates, stats)
            seenCandidates.remove(picked)
            if (usedIds.add(picked.id)) {
                chosen.add(picked to false)
            }
        }

        val materialized = chosen
            .shuffled(random)
            .map { (q, isRetry) ->
                val isNew = (stats[q.id]?.seen ?: 0) == 0
                materialize(q, isFromRetry = isRetry, isNew = isNew)
            }

        return ActiveQuizSession(
            sessionId = UUID.randomUUID().toString(),
            startedAtMs = nowMs,
            items = materialized
        )
    }

    /**
     * Evaluates submitted answers, updates 4/5-streak -> 1-month mastery cooldowns,
     * updates the retry queue for wrong answers, and returns complete review items for
     * BOTH correct and wrong answers.
     */
    fun evaluateSubmission(
        session: ActiveQuizSession,
        submittedAnswers: List<Int>,
        existingStats: Map<String, QuestionStat>,
        existingRetryQueue: List<String>,
        config: LockerConfig,
        nowMs: Long = System.currentTimeMillis()
    ): SubmissionOutcome {
        val updatedStats = existingStats.toMutableMap()
        val retrySet = existingRetryQueue.toMutableSet()
        val reviews = mutableListOf<QuestionReviewItem>()

        var correctCount = 0
        var wrongCount = 0
        val masteryTarget = config.masteryStreakThreshold.coerceIn(2, 10)
        val cooldownMs = config.masteryCooldownDays.coerceAtLeast(1) * DAY_MS

        session.items.forEachIndexed { index, item ->
            val chosenIdx = submittedAnswers.getOrElse(index) { -1 }
            val isCorrect = chosenIdx == item.correctOptionIndex

            val prev = updatedStats[item.questionId] ?: QuestionStat(
                questionId = item.questionId,
                subject = item.subject
            )

            val newStat: QuestionStat
            val displayStreakAfter: Int
            var justMastered = false

            if (isCorrect) {
                correctCount++
                retrySet.remove(item.questionId)
                val nextStreak = prev.consecutiveCorrect + 1
                if (nextStreak >= masteryTarget) {
                    // Mastered! Mute for 1 month (30 days), reset streak for when it returns next month
                    justMastered = true
                    displayStreakAfter = masteryTarget
                    newStat = prev.copy(
                        subject = item.subject,
                        seen = prev.seen + 1,
                        correctCount = prev.correctCount + 1,
                        consecutiveCorrect = 0,
                        lastWrong = false,
                        mutedUntilMs = nowMs + cooldownMs,
                        masteredTimes = prev.masteredTimes + 1,
                        lastAnsweredAtMs = nowMs
                    )
                } else {
                    displayStreakAfter = nextStreak
                    newStat = prev.copy(
                        subject = item.subject,
                        seen = prev.seen + 1,
                        correctCount = prev.correctCount + 1,
                        consecutiveCorrect = nextStreak,
                        lastWrong = false,
                        mutedUntilMs = 0L,
                        lastAnsweredAtMs = nowMs
                    )
                }
            } else {
                wrongCount++
                retrySet.add(item.questionId)
                displayStreakAfter = 0
                newStat = prev.copy(
                    subject = item.subject,
                    seen = prev.seen + 1,
                    wrongCount = prev.wrongCount + 1,
                    consecutiveCorrect = 0,
                    lastWrong = true,
                    mutedUntilMs = 0L,
                    lastAnsweredAtMs = nowMs
                )
            }

            updatedStats[item.questionId] = newStat

            reviews.add(
                QuestionReviewItem(
                    questionId = item.questionId,
                    subject = item.subject,
                    prompt = item.prompt,
                    options = item.shuffledOptions,
                    chosenIndex = chosenIdx,
                    correctIndex = item.correctOptionIndex,
                    isCorrect = isCorrect,
                    explanation = item.explanation,
                    consecutiveCorrectAfter = displayStreakAfter,
                    masteryTarget = masteryTarget,
                    justMasteredForMonth = justMastered,
                    isFromRetryQueue = item.isFromRetryQueue
                )
            )
        }

        val total = session.items.size
        val percent = if (total > 0) ((correctCount * 100.0) / total).roundToInt() else 0
        val passed = total > 0 && (correctCount * 100 >= config.passPercent * total)

        val result = QuizResult(
            sessionId = session.sessionId,
            completedAtMs = nowMs,
            correctCount = correctCount,
            wrongCount = wrongCount,
            totalCount = total,
            percent = percent,
            passPercent = config.passPercent,
            passed = passed,
            unlockMinutesGranted = if (passed) config.unlockMinutes else 0,
            reviews = reviews
        )

        return SubmissionOutcome(
            result = result,
            updatedStats = updatedStats,
            updatedRetryQueue = retrySet.toList()
        )
    }

    private fun materialize(
        q: Question,
        isFromRetry: Boolean,
        isNew: Boolean
    ): QuizQuestionItem {
        val correctText = q.options[q.answer]
        val shuffled = q.options.shuffled(random)
        val newCorrectIdx = shuffled.indexOf(correctText)

        val hasBengali = q.q.any { it in '\u0980'..'\u09FF' }
        val speakText = when {
            q.tts != null -> q.tts
            q.subject == "en" && !hasBengali -> q.q.replace(Regex("_{2,}"), " blank ")
            else -> ""
        }

        return QuizQuestionItem(
            questionId = q.id,
            subject = q.subject,
            prompt = q.q,
            shuffledOptions = shuffled,
            correctOptionIndex = newCorrectIdx,
            explanation = q.explanation,
            isFromRetryQueue = isFromRetry,
            isNewQuestion = isNew,
            speakText = speakText
        )
    }

    private fun pickBalancedSubject(
        candidates: List<Question>,
        alreadyChosen: List<Question>
    ): Question {
        val subjectCounts = mutableMapOf<String, Int>()
        SUBJECT_ORDER.forEach { subjectCounts[it] = 0 }
        alreadyChosen.forEach { q ->
            subjectCounts[q.subject] = (subjectCounts[q.subject] ?: 0) + 1
        }

        val bySubject = candidates.groupBy { it.subject }
        val leastRepresentedSubject = bySubject.keys
            .shuffled(random)
            .minByOrNull { subjectCounts[it] ?: 0 }

        val bucket = bySubject[leastRepresentedSubject] ?: candidates
        return bucket[random.nextInt(bucket.size)]
    }

    private fun weightedPick(
        candidates: List<Question>,
        stats: Map<String, QuestionStat>
    ): Question {
        val weights = candidates.map { weightOf(stats[it.id]) }
        val totalWeight = weights.sum()
        if (totalWeight <= 0.0) return candidates[random.nextInt(candidates.size)]

        var r = random.nextDouble() * totalWeight
        for (i in candidates.indices) {
            r -= weights[i]
            if (r <= 0.0) return candidates[i]
        }
        return candidates.last()
    }

    private fun weightOf(stat: QuestionStat?): Double {
        if (stat == null || stat.seen == 0) return 4.0
        var w = 1.0 + 4.0 * (stat.wrongCount.toDouble() / stat.seen.toDouble())
        if (stat.lastWrong) w += 3.0
        w /= (1.0 + stat.consecutiveCorrect.toDouble())
        return max(w, 0.2)
    }
}
