package com.mcqlocker.app

import com.mcqlocker.app.service.ForegroundAppTracker
import com.mcqlocker.app.service.ForegroundAppTracker.AppEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundAppTrackerTest {

    @Test
    fun `detects locked app launch and ignores transient system overlays`() {
        val tracker = ForegroundAppTracker()

        val afterChrome = tracker.onEvents(
            listOf(
                AppEvent("com.android.chrome", 1_000L, isResumed = true),
                AppEvent("com.samsung.android.honeyboard", 1_500L, isResumed = true),
                AppEvent("com.android.systemui", 2_000L, isResumed = true)
            )
        )
        assertEquals("com.android.chrome", afterChrome)
    }

    @Test
    fun `retains active YouTube package across long 30-minute session with no new events`() {
        val tracker = ForegroundAppTracker()
        tracker.onEvents(listOf(AppEvent("com.google.android.youtube", 10_000L, isResumed = true)))

        // 30 minutes later, no new usage events fired while watching video
        val stillYoutube = tracker.onEvents(emptyList())
        assertEquals("com.google.android.youtube", stillYoutube)
    }

    @Test
    fun `updates foreground package when user returns to launcher or lock quiz`() {
        val tracker = ForegroundAppTracker()
        tracker.onEvents(listOf(AppEvent("com.google.android.youtube", 10_000L, isResumed = true)))

        val afterLockQuiz = tracker.onEvents(
            listOf(AppEvent("com.mcqlocker.app", 11_000L, isResumed = true))
        )
        assertEquals("com.mcqlocker.app", afterLockQuiz)

        val afterHome = tracker.onEvents(
            listOf(AppEvent("com.sec.android.app.launcher", 12_000L, isResumed = true))
        )
        assertEquals("com.sec.android.app.launcher", afterHome)
    }

    @Test
    fun `falls back to most recently used app from UsageStats when events are empty`() {
        val tracker = ForegroundAppTracker()
        assertNull(tracker.currentPackage)

        val resolved = tracker.resolveFallbackFromUsageStats(
            listOf(
                "com.android.systemui" to 50_000L,
                "com.android.chrome" to 20_000L,
                "com.google.android.youtube" to 45_000L
            )
        )
        assertEquals("com.google.android.youtube", resolved)
    }

    @Test
    fun `caps cold-start query lookback to 2 minutes and stays incremental across 30-minute YouTube session`() {
        val tracker = ForegroundAppTracker()
        val startMs = 1_000_000L

        // Cold start: lookback is capped at 2 minutes (120_000ms), never 60 minutes
        assertEquals(startMs - 120_000L, tracker.computeQueryStartMs(startMs))

        // User opens YouTube
        tracker.onEvent("com.google.android.youtube", startMs - 500L, isResumed = true)
        tracker.markQueryCompleted(startMs)
        assertEquals("com.google.android.youtube", tracker.currentPackage)

        // Simulate 30 minutes of continuous YouTube with 3-second polling and no new events
        var nowMs = startMs
        repeat(600) {
            nowMs += 3_000L
            val queryStart = tracker.computeQueryStartMs(nowMs)
            // Only queries ~5 seconds (3s poll + 2s overlap), never 60 minutes or even 2 minutes
            assertEquals(nowMs - 5_000L, queryStart)
            tracker.markQueryCompleted(nowMs)
            assertEquals("com.google.android.youtube", tracker.currentPackage)
        }
    }

    @Test
    fun `caps lookback to 2 minutes after long idle gap while retaining tracked package`() {
        val tracker = ForegroundAppTracker()
        val startMs = 500_000L
        tracker.onEvent("com.google.android.youtube", startMs, isResumed = true)
        tracker.markQueryCompleted(startMs)

        // 15 minutes later (e.g. after screen was off)
        val resumeMs = startMs + 15L * 60L * 1000L
        val queryStart = tracker.computeQueryStartMs(resumeMs)
        assertEquals(resumeMs - 120_000L, queryStart)
        assertEquals("com.google.android.youtube", tracker.currentPackage)
    }

    @Test
    fun `applyFallbackIfUnset sets package only when unset and ignores transient overlays`() {
        val tracker = ForegroundAppTracker()
        assertNull(tracker.applyFallbackIfUnset("com.android.systemui", 10_000L))
        assertEquals(
            "com.google.android.youtube",
            tracker.applyFallbackIfUnset("com.google.android.youtube", 12_000L)
        )
        // Once set, fallback does not overwrite the tracked foreground package
        assertEquals(
            "com.google.android.youtube",
            tracker.applyFallbackIfUnset("com.android.chrome", 20_000L)
        )
    }
}
