package com.mcqlocker.app

import com.mcqlocker.app.engine.QuizEngine
import com.mcqlocker.app.model.LockerConfig
import com.mcqlocker.app.model.Question
import com.mcqlocker.app.model.QuestionStat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QuizEngineTest {

    private fun sampleBank(count: Int = 30): List<Question> {
        return (1..count).map { i ->
            Question(
                id = "q-$i",
                subject = "math",
                q = "$i + 1 = ?",
                options = listOf("${i + 1}", "${i + 2}", "${i + 3}", "${i + 4}"),
                answer = 0,
                explanation = "$i + 1 = ${i + 1}"
            )
        }
    }

    @Test
    fun `generates 10 questions and passes at 80 percent with 30 minutes unlock`() {
        val engine = QuizEngine(Random(42))
        val bank = sampleBank(30)
        val config = LockerConfig(quizSize = 10, passPercent = 80, unlockMinutes = 30)

        val session = engine.createQuizSession(bank, emptyMap(), emptyList(), config, nowMs = 1_000L)
        assertEquals(10, session.items.size)

        // Answer 8 correctly, 2 wrongly -> 80% pass
        val answers = session.items.mapIndexed { idx, item ->
            if (idx < 8) item.correctOptionIndex else (item.correctOptionIndex + 1) % 4
        }

        val outcome = engine.evaluateSubmission(session, answers, emptyMap(), emptyList(), config, nowMs = 2_000L)
        assertTrue(outcome.result.passed)
        assertEquals(8, outcome.result.correctCount)
        assertEquals(2, outcome.result.wrongCount)
        assertEquals(80, outcome.result.percent)
        assertEquals(30, outcome.result.unlockMinutesGranted)

        // Result review contains ALL 10 answers (both correct and wrong)
        assertEquals(10, outcome.result.reviews.size)
        assertEquals(8, outcome.result.reviews.count { it.isCorrect })
        assertEquals(2, outcome.result.reviews.count { !it.isCorrect })
    }

    @Test
    fun `70 percent fails and grants 0 unlock minutes`() {
        val engine = QuizEngine(Random(7))
        val bank = sampleBank(30)
        val config = LockerConfig(quizSize = 10, passPercent = 80, unlockMinutes = 30)

        val session = engine.createQuizSession(bank, emptyMap(), emptyList(), config, nowMs = 1_000L)
        val answers = session.items.mapIndexed { idx, item ->
            if (idx < 7) item.correctOptionIndex else (item.correctOptionIndex + 1) % 4
        }

        val outcome = engine.evaluateSubmission(session, answers, emptyMap(), emptyList(), config, nowMs = 2_000L)
        assertFalse(outcome.result.passed)
        assertEquals(70, outcome.result.percent)
        assertEquals(0, outcome.result.unlockMinutesGranted)
        assertEquals(3, outcome.updatedRetryQueue.size)
    }

    @Test
    fun `question answered correctly 4 times in a row is muted for 1 month`() {
        val engine = QuizEngine(Random(99))
        val bank = sampleBank(25)
        val config = LockerConfig(quizSize = 10, masteryStreakThreshold = 4, masteryCooldownDays = 30)

        val t0 = 1_700_000_000_000L
        val session = engine.createQuizSession(bank, emptyMap(), emptyList(), config, nowMs = t0)
        val targetId = session.items.first().questionId

        // Simulate 3 previous consecutive correct answers on targetId
        val preStats = mapOf(
            targetId to QuestionStat(
                questionId = targetId,
                subject = "math",
                seen = 3,
                correctCount = 3,
                consecutiveCorrect = 3
            )
        )

        val allCorrect = session.items.map { it.correctOptionIndex }
        val outcome = engine.evaluateSubmission(session, allCorrect, preStats, emptyList(), config, nowMs = t0)

        val updatedTarget = outcome.updatedStats[targetId]!!
        assertTrue(updatedTarget.isMuted(t0 + 15L * QuizEngine.DAY_MS))
        assertFalse(updatedTarget.isMuted(t0 + 31L * QuizEngine.DAY_MS))
        assertEquals(0, updatedTarget.consecutiveCorrect) // resets after 1-month mastery

        val reviewForTarget = outcome.result.reviews.first { it.questionId == targetId }
        assertTrue(reviewForTarget.justMasteredForMonth)

        // Next exam within 1 month MUST NOT include targetId
        val nextSession = engine.createQuizSession(
            allQuestions = bank,
            stats = outcome.updatedStats,
            retryQueue = emptyList(),
            config = config,
            nowMs = t0 + 10L * QuizEngine.DAY_MS
        )
        assertFalse(nextSession.items.any { it.questionId == targetId })
    }

    @Test
    fun `wrong answers return in next exam combined with new unseen questions`() {
        val engine = QuizEngine(Random(123))
        val bank = sampleBank(30)
        val config = LockerConfig(quizSize = 10, passPercent = 80, maxRetryPerQuiz = 7)

        val session1 = engine.createQuizSession(bank, emptyMap(), emptyList(), config, nowMs = 1_000L)
        val answers1 = session1.items.mapIndexed { idx, item ->
            if (idx < 7) item.correctOptionIndex else (item.correctOptionIndex + 1) % 4
        }
        val wrongIdsFromExam1 = session1.items.drop(7).map { it.questionId }.toSet()

        val outcome1 = engine.evaluateSubmission(session1, answers1, emptyMap(), emptyList(), config, nowMs = 2_000L)
        assertEquals(wrongIdsFromExam1, outcome1.updatedRetryQueue.toSet())

        // Exam 2 must include all 3 wrong questions + 7 brand new (unseen) questions
        val session2 = engine.createQuizSession(
            allQuestions = bank,
            stats = outcome1.updatedStats,
            retryQueue = outcome1.updatedRetryQueue,
            config = config,
            nowMs = 3_000L
        )
        assertEquals(10, session2.items.size)
        val session2Ids = session2.items.map { it.questionId }.toSet()
        assertTrue(session2Ids.containsAll(wrongIdsFromExam1))

        val newQuestionsInExam2 = session2.items.filter { it.isNewQuestion }
        assertEquals(7, newQuestionsInExam2.size)
        assertTrue(newQuestionsInExam2.all { (outcome1.updatedStats[it.questionId]?.seen ?: 0) == 0 })
    }
}
