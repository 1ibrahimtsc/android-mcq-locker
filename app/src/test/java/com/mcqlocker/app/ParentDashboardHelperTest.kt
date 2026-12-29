package com.mcqlocker.app

import com.mcqlocker.app.supabase.ChapterDto
import com.mcqlocker.app.supabase.ParentDashboardHelper
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentDashboardHelperTest {

    @Test
    fun `parses and sorts classes, subjects, chapters, and apps`() {
        val classesRaw = """
            [
              {"id": "c6", "name": "Class 6", "display_order": 6},
              {"id": "c5", "name": "Class 5", "display_order": 5}
            ]
        """.trimIndent()
        val classes = ParentDashboardHelper.parseClasses(classesRaw)
        assertEquals(listOf("c5", "c6"), classes.map { it.id })

        val chaptersRaw = """
            [
              {"id": "ch2", "subject_id": "sub1", "chapter_number": 2, "title": "ধ্বনিতত্ত্ব"},
              {"id": "ch1", "subject_id": "sub1", "chapter_number": 1, "title": "ভাষা ও বাংলা ভাষা"}
            ]
        """.trimIndent()
        val chapters = ParentDashboardHelper.parseChapters(chaptersRaw)
        assertEquals(listOf("ch1", "ch2"), chapters.map { it.id })

        val appsRaw = """
            [
              {"id": "a-web", "code": "web", "name": "Web App"},
              {"id": "a-chrome", "code": "chrome_locker", "name": "Chrome Locker"},
              {"id": "a-android", "code": "android_locker", "name": "Android Locker"}
            ]
        """.trimIndent()
        val apps = ParentDashboardHelper.parseApps(appsRaw)
        assertEquals(listOf("android_locker", "chrome_locker", "web"), apps.map { it.code })
        assertEquals(listOf("android_locker", "chrome_locker"), ParentDashboardHelper.lockerAppsOnly(apps).map { it.code })
    }

    @Test
    fun `computes chapter sync diff for selective updates and full reset`() {
        val prev = setOf("ch1", "ch2")
        val next = setOf("ch2", "ch3")

        val diff = ParentDashboardHelper.computeChapterDiff(prev, next)
        assertFalse(diff.clearAllForStudent)
        assertEquals(listOf("ch1"), diff.toDelete)
        assertEquals(setOf("ch2", "ch3"), diff.toUpsert.toSet())

        val clearDiff = ParentDashboardHelper.computeChapterDiff(prev, emptySet())
        assertTrue(clearDiff.clearAllForStudent)
        assertTrue(clearDiff.toUpsert.isEmpty())
    }

    @Test
    fun `builds upsert payloads with explicit nulls for cleared overrides`() {
        val chaptersPayload = ParentDashboardHelper.buildAssignedChaptersUpsertPayload(
            studentId = "stu-1",
            chapterIds = listOf("ch-1", "ch-2")
        )
        assertEquals(2, chaptersPayload.size)
        val firstRow = chaptersPayload[0]
        assertEquals("stu-1", firstRow["student_id"]!!.jsonPrimitive.content)
        assertEquals("ch-1", firstRow["chapter_id"]!!.jsonPrimitive.content)
        assertTrue(firstRow["is_active"]!!.jsonPrimitive.boolean)

        val overridePayload = ParentDashboardHelper.buildStudentOverrideUpsertPayload(
            studentId = "stu-1",
            appId = "app-android",
            passPercentage = 75,
            unlockMinutes = null,
            dailyLimitMinutes = 90,
            isLockerEnabled = true
        )
        assertEquals(75, overridePayload["pass_percentage"]!!.jsonPrimitive.int)
        assertTrue(overridePayload["unlock_minutes"] is JsonNull)
        assertEquals(90, overridePayload["daily_limit_minutes"]!!.jsonPrimitive.int)
        assertTrue(overridePayload["is_locker_enabled"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `validates override numeric bounds and blank defaults`() {
        val blankOk = ParentDashboardHelper.validateOverrideInput("", "", "")
        assertTrue(blankOk.isValid)
        assertNull(blankOk.passPercentage)
        assertNull(blankOk.unlockMinutes)
        assertNull(blankOk.dailyLimitMinutes)

        val validCustom = ParentDashboardHelper.validateOverrideInput("70", "25", "60")
        assertTrue(validCustom.isValid)
        assertEquals(70, validCustom.passPercentage)
        assertEquals(25, validCustom.unlockMinutes)
        assertEquals(60, validCustom.dailyLimitMinutes)

        val badPass = ParentDashboardHelper.validateOverrideInput("150", "", "")
        assertFalse(badPass.isValid)

        val badDaily = ParentDashboardHelper.validateOverrideInput("", "", "2")
        assertFalse(badDaily.isValid)
    }

    @Test
    fun `counts selected chapters by subject and builds summary banner`() {
        val chapters = listOf(
            ChapterDto("ch1", "sub-math", 1, "Numbers"),
            ChapterDto("ch2", "sub-math", 2, "Fractions"),
            ChapterDto("ch3", "sub-bn2", 1, "ভাষা")
        )

        val defaultBanner = ParentDashboardHelper.buildSelectionSummaryText(
            enrolledClassName = "Class 6",
            selectedChapterIds = emptySet(),
            chapters = chapters
        )
        assertTrue(defaultBanner.contains("Class 6"))
        assertTrue(defaultBanner.contains("ডিফল্ট মোড"))

        val selected = setOf("ch1", "ch3")
        val counts = ParentDashboardHelper.countSelectedBySubject(selected, chapters)
        assertEquals(1, counts["sub-math"])
        assertEquals(1, counts["sub-bn2"])

        val filteredBanner = ParentDashboardHelper.buildSelectionSummaryText(
            enrolledClassName = "Class 6",
            selectedChapterIds = selected,
            chapters = chapters
        )
        assertTrue(filteredBanner.contains("2টি অধ্যায়"))
        assertTrue(filteredBanner.contains("2টি বিষয়"))
    }
}
