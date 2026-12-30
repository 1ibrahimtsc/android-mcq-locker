package com.mcqlocker.app

import com.mcqlocker.app.supabase.ExamContentParser
import com.mcqlocker.app.supabase.QuestionTypes
import com.mcqlocker.app.supabase.RemoteAnswer
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExamContentParserTest {

    @Test
    fun `parses get_unlock timestamptz and null responses`() {
        val epochMs = ExamContentParser.parseUnlockTimestampResponse(
            "\"2026-12-24T16:15:00.123456+00:00\""
        )
        assertNotNull(epochMs)
        assertTrue(epochMs!! > 1_700_000_000_000L)

        assertNull(ExamContentParser.parseUnlockTimestampResponse("null"))
        assertNull(ExamContentParser.parseUnlockTimestampResponse(""))
    }

    @Test
    fun `parses start_exam rows for mcq, true_false, and fill_blank`() {
        val raw = """
            [
              {
                "attempt_id": "11111111-1111-1111-1111-111111111111",
                "question_id": "aaaa1111-1111-1111-1111-111111111111",
                "question_type": "mcq",
                "content": {
                  "text": "5 + 7 = ?",
                  "options": {"d": "14", "a": "10", "c": "13", "b": "12"}
                }
              },
              {
                "attempt_id": "11111111-1111-1111-1111-111111111111",
                "question_id": "bbbb2222-2222-2222-2222-222222222222",
                "question_type": "true_false",
                "content": {
                  "text": "The Earth revolves around the Sun."
                }
              },
              {
                "attempt_id": "11111111-1111-1111-1111-111111111111",
                "question_id": "cccc3333-3333-3333-3333-333333333333",
                "question_type": "fill_blank",
                "content": {
                  "text": "The capital of Bangladesh is ____.",
                  "hint": "City name"
                }
              }
            ]
        """.trimIndent()

        val session = ExamContentParser.parseStartExamResponse(
            rawJson = raw,
            profileId = "5f2f8b19-8a88-437f-89a6-065fb90da355",
            nowMs = 1000L
        )

        assertEquals("11111111-1111-1111-1111-111111111111", session.attemptId)
        assertEquals(3, session.questions.size)

        val mcq = session.questions[0]
        assertEquals(QuestionTypes.MCQ, mcq.questionType)
        assertEquals("5 + 7 = ?", mcq.text)
        assertEquals(listOf("a", "b", "c", "d"), mcq.options.keys.toList())
        assertEquals("12", mcq.options["b"])

        val tf = session.questions[1]
        assertEquals(QuestionTypes.TRUE_FALSE, tf.questionType)
        assertEquals("The Earth revolves around the Sun.", tf.text)

        val fb = session.questions[2]
        assertEquals(QuestionTypes.FILL_BLANK, fb.questionType)
        assertEquals("City name", fb.hint)
    }

    @Test
    fun `builds p_answers jsonb matching server submit_exam expectations`() {
        val raw = """
            [
              {
                "attempt_id": "att-1",
                "question_id": "q-mcq",
                "question_type": "mcq",
                "content": {"text": "2+2?", "options": {"a": "3", "b": "4"}}
              },
              {
                "attempt_id": "att-1",
                "question_id": "q-tf",
                "question_type": "true_false",
                "content": {"text": "Sky is blue"}
              },
              {
                "attempt_id": "att-1",
                "question_id": "q-fb",
                "question_type": "fill_blank",
                "content": {"text": "2 x 5 = ____"}
              }
            ]
        """.trimIndent()

        val session = ExamContentParser.parseStartExamResponse(raw, "prof-1")
        val answers = mapOf(
            "q-mcq" to RemoteAnswer(mcqKey = "b"),
            "q-tf" to RemoteAnswer(booleanValue = true),
            "q-fb" to RemoteAnswer(textValue = "  10  ")
        )

        val payload = ExamContentParser.buildAnswersJson(session.questions, answers)
        assertEquals("b", payload["q-mcq"]!!.jsonPrimitive.content)
        assertTrue(payload["q-mcq"]!!.jsonPrimitive.isString)
        assertTrue(payload["q-tf"]!!.jsonPrimitive.boolean)
        assertFalse(payload["q-tf"]!!.jsonPrimitive.isString)
        assertEquals("10", payload["q-fb"]!!.jsonPrimitive.content)
    }

    @Test
    fun `parses submit_exam and get_result review for all three question types`() {
        val startRaw = """
            [
              {
                "attempt_id": "att-1",
                "question_id": "q-mcq",
                "question_type": "mcq",
                "content": {"text": "2+2?", "options": {"a": "3", "b": "4"}}
              },
              {
                "attempt_id": "att-1",
                "question_id": "q-tf",
                "question_type": "true_false",
                "content": {"text": "Water boils at 100C"}
              },
              {
                "attempt_id": "att-1",
                "question_id": "q-fb",
                "question_type": "fill_blank",
                "content": {"text": "Capital of Bangladesh is ____"}
              }
            ]
        """.trimIndent()
        val session = ExamContentParser.parseStartExamResponse(startRaw, "prof-1")

        val resultRaw = """
            {
              "status": "completed",
              "score": 66.67,
              "passed": true,
              "unlocked_until": "2026-12-24T17:00:00+00:00",
              "review": [
                {
                  "question_id": "q-mcq",
                  "response": "b",
                  "marks": 1,
                  "max_marks": 1,
                  "answer": "b",
                  "explanation": "2 + 2 equals 4",
                  "feedback": null
                },
                {
                  "question_id": "q-tf",
                  "response": false,
                  "marks": 0,
                  "max_marks": 1,
                  "answer": true,
                  "explanation": "At sea level water boils at 100C",
                  "feedback": null
                },
                {
                  "question_id": "q-fb",
                  "response": "Dhaka",
                  "marks": 1,
                  "max_marks": 1,
                  "answer": ["Dhaka", "ঢাকা"],
                  "explanation": "Dhaka is the capital",
                  "feedback": null
                }
              ]
            }
        """.trimIndent()

        val result = ExamContentParser.parseExamResultResponse("att-1", resultRaw, session.questions)
        assertEquals("completed", result.status)
        assertTrue(result.passed)
        assertEquals(66.67, result.score, 0.01)
        assertNotNull(result.unlockedUntilMs)
        assertEquals(3, result.review.size)

        val mcqReview = result.review[0]
        assertTrue(mcqReview.isCorrect)
        assertEquals("B. 4", mcqReview.responseDisplay)

        val tfReview = result.review[1]
        assertFalse(tfReview.isCorrect)
        assertEquals("মিথ্যা (False)", tfReview.responseDisplay)
        assertEquals("সত্য (True)", tfReview.correctAnswerDisplay)

        val fbReview = result.review[2]
        assertTrue(fbReview.isCorrect)
        assertEquals("Dhaka", fbReview.responseDisplay)
        assertEquals("Dhaka / ঢাকা", fbReview.correctAnswerDisplay)
    }

    @Test
    fun `parses study_questions rpc rows for mcq, true_false, and fill_blank`() {
        val raw = """
            [
              {
                "question_id": "q1",
                "question_type": "mcq",
                "content": {"text": "ভাষার প্রধান উপাদান কয়টি?", "options": {"a": "১টি", "b": "২টি", "c": "৩টি", "d": "৪টি"}},
                "answer": "d",
                "explanation": "ভাষার প্রধান উপাদান ৪টি।"
              },
              {
                "question_id": "q2",
                "question_type": "true_false",
                "content": {"text": "বিরামচিহ্নের অপর নাম যতিচিহ্ন।"},
                "answer": true,
                "explanation": "সত্য।"
              },
              {
                "question_id": "q3",
                "question_type": "fill_blank",
                "content": {"text": "বাংলা স্বরবর্ণ মোট ___টি।", "hint": "সংখ্যা লিখুন"},
                "answer": ["১১", "11"],
                "explanation": "বাংলা স্বরবর্ণ ১১টি।"
              }
            ]
        """.trimIndent()

        val items = ExamContentParser.parseStudyQuestionsResponse(raw)
        assertEquals(3, items.size)

        assertEquals("D. ৪টি", items[0].answerDisplay)
        assertEquals("ভাষার প্রধান উপাদান ৪টি।", items[0].explanation)

        assertEquals("সত্য (True)", items[1].answerDisplay)

        assertEquals("সংখ্যা লিখুন", items[2].hint)
        assertEquals("১১ / 11", items[2].answerDisplay)
    }
}
