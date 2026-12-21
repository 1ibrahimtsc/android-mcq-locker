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
}
