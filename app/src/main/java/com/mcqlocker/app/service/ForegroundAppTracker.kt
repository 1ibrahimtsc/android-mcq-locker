package com.mcqlocker.app.service

/**
 * Pure Kotlin foreground app tracker fed by UsageStatsManager events (primary on Android Go)
 * or Accessibility window change events (optional on standard Android).
 *
 * Key design choices for Samsung Galaxy A03 Core (Android Go Edition, 2GB RAM):
 * - Ignores transient overlays (keyboards, SystemUI shade) so active locked apps stay tracked.
 * - DOES track Home launchers, dialer, and our own package so leaving a locked app or opening
 *   LockQuizActivity immediately clears the previous locked app state.
 * - Retains the last known foreground package in memory across long sessions (e.g., watching
 *   YouTube for 30+ minutes without switching apps) while capping UsageStatsManager.queryEvents()
 *   lookback to at most 2 minutes and using tiny incremental windows between polls.
 * - Supports zero-allocation single-event ingestion via [onEvent] to minimize GC pressure.
 */
class ForegroundAppTracker {

    data class AppEvent(
        val packageName: String,
        val timestampMs: Long,
        val isResumed: Boolean
    )

    companion object {
        /** Maximum UsageEvents lookback window (2 minutes) to keep CPU & Binder IPC tiny on 2GB RAM. */
        const val DEFAULT_EVENT_LOOKBACK_MS = 2L * 60L * 1000L

        /** Small overlap with previous query timestamp so boundary events are never missed. */
        const val DEFAULT_INCREMENTAL_OVERLAP_MS = 2_000L

        private val IGNORED_TRANSIENT_PACKAGES = setOf(
            "com.android.systemui",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.android.inputmethod.latin",
            "com.sec.android.inputmethod",
            "com.samsung.android.app.smartcapture",
            "com.google.android.gms.ui"
        )

        fun isTransientOverlayPackage(packageName: String): Boolean {
            return packageName in IGNORED_TRANSIENT_PACKAGES
        }
    }

    @Volatile
    var currentPackage: String? = null
        private set

    @Volatile
    var lastEventTimestampMs: Long = 0L
        private set

    @Volatile
    var lastQueryTimestampMs: Long = 0L
        private set

    /**
     * Computes the optimal [android.app.usage.UsageStatsManager.queryEvents] start timestamp
     * for [nowMs].
     *
     * - Never looks back further than [maxLookbackMs] (default 2 minutes).
     * - Once a foreground package is tracked in memory, only queries incrementally from
     *   `lastQueryTimestampMs - incrementalOverlapMs` (~5 seconds on a 3-second polling cycle),
     *   even if the user has been continuously inside one app (like YouTube) for 30+ minutes.
     */
    @Synchronized
    fun computeQueryStartMs(
        nowMs: Long,
        maxLookbackMs: Long = DEFAULT_EVENT_LOOKBACK_MS,
        incrementalOverlapMs: Long = DEFAULT_INCREMENTAL_OVERLAP_MS
    ): Long {
        val boundedLookbackStart = (nowMs - maxLookbackMs).coerceAtLeast(0L)
        val lastQuery = lastQueryTimestampMs
        if (currentPackage == null || lastQuery <= 0L || lastQuery > nowMs) {
            return boundedLookbackStart
        }
        val incrementalStart = (lastQuery - incrementalOverlapMs).coerceAtLeast(0L)
        return maxOf(incrementalStart, boundedLookbackStart)
    }

    /**
     * Zero-allocation single-event ingestion used by [MonitorForegroundService] while streaming
     * directly from [android.app.usage.UsageEvents].
     */
    @Synchronized
    fun onEvent(packageName: String?, timestampMs: Long, isResumed: Boolean): String? {
        if (timestampMs < lastEventTimestampMs) return currentPackage
        if (timestampMs > lastEventTimestampMs) {
            lastEventTimestampMs = timestampMs
        }
        if (!isResumed) return currentPackage
        if (packageName.isNullOrBlank() || isTransientOverlayPackage(packageName)) {
            return currentPackage
        }
        currentPackage = packageName
        return currentPackage
    }

    @Synchronized
    fun onEvents(events: List<AppEvent>): String? {
        for (event in events) {
            onEvent(
                packageName = event.packageName,
                timestampMs = event.timestampMs,
                isResumed = event.isResumed
            )
        }
        return currentPackage
    }

    /**
     * Records that a UsageEvents scan up to [nowMs] completed so subsequent polls only scan
     * incrementally while keeping [currentPackage] remembered in memory.
     */
    @Synchronized
    fun markQueryCompleted(nowMs: Long) {
        if (nowMs <= 0L) return
        if (lastEventTimestampMs > nowMs + 60_000L) {
            lastEventTimestampMs = nowMs
        }
        lastQueryTimestampMs = nowMs
    }

    /**
     * Fallback when queryEvents returns no recent ACTIVITY_RESUMED events
     * (e.g., service restarted while the user has stayed in the same app for > 2 minutes).
     */
    @Synchronized
    fun resolveFallbackFromUsageStats(candidates: List<Pair<String, Long>>): String? {
        if (currentPackage != null) return currentPackage
        var bestPkg: String? = null
        var bestLastUsed = 0L
        for ((pkg, lastUsed) in candidates) {
            if (lastUsed > bestLastUsed && pkg.isNotBlank() && !isTransientOverlayPackage(pkg)) {
                bestPkg = pkg
                bestLastUsed = lastUsed
            }
        }
        if (bestPkg != null) {
            applyFallbackIfUnset(bestPkg, bestLastUsed)
        }
        return currentPackage
    }

    /**
     * Zero-allocation single-candidate fallback setter used after scanning UsageStats directly.
     */
    @Synchronized
    fun applyFallbackIfUnset(packageName: String, lastTimeUsedMs: Long): String? {
        if (currentPackage != null) return currentPackage
        if (packageName.isBlank() || lastTimeUsedMs <= 0L || isTransientOverlayPackage(packageName)) {
            return currentPackage
        }
        currentPackage = packageName
        if (lastTimeUsedMs > lastEventTimestampMs) {
            lastEventTimestampMs = lastTimeUsedMs
        }
        return currentPackage
    }

    @Synchronized
    fun markForegroundPackage(packageName: String, timestampMs: Long = System.currentTimeMillis()) {
        if (packageName.isBlank() || isTransientOverlayPackage(packageName)) return
        currentPackage = packageName
        if (timestampMs > lastEventTimestampMs) {
            lastEventTimestampMs = timestampMs
        }
        if (timestampMs > lastQueryTimestampMs) {
            lastQueryTimestampMs = timestampMs
        }
    }

    @Synchronized
    fun reset() {
        currentPackage = null
        lastEventTimestampMs = 0L
        lastQueryTimestampMs = 0L
    }
}
