package com.mcqlocker.app.service

/**
 * Pure Kotlin foreground app tracker fed by UsageStatsManager events (primary on Android Go)
 * or Accessibility window change events (optional on standard Android).
 *
 * Key design choices for Samsung Galaxy A03 Core (Android Go Edition):
 * - Ignores transient overlays (keyboards, SystemUI shade) so active locked apps stay tracked.
 * - DOES track Home launchers, dialer, and our own package so leaving a locked app or opening
 *   LockQuizActivity immediately clears the previous locked app state.
 * - Retains the last known foreground package across long sessions (e.g., watching YouTube for
 *   30 minutes without switching apps) so relock alarms trigger immediately over the running app.
 */
class ForegroundAppTracker {

    data class AppEvent(
        val packageName: String,
        val timestampMs: Long,
        val isResumed: Boolean
    )

    companion object {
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

    @Synchronized
    fun onEvents(events: List<AppEvent>): String? {
        for (event in events) {
            if (event.timestampMs < lastEventTimestampMs) continue
            if (event.timestampMs > lastEventTimestampMs) {
                lastEventTimestampMs = event.timestampMs
            }
            if (!event.isResumed) continue
            val pkg = event.packageName
            if (pkg.isBlank() || isTransientOverlayPackage(pkg)) continue
            currentPackage = pkg
        }
        return currentPackage
    }

    /**
     * Fallback when queryEvents returns no recent ACTIVITY_RESUMED events
     * (e.g., service restarted while the user has stayed in the same app for > 1 hour).
     */
    @Synchronized
    fun resolveFallbackFromUsageStats(candidates: List<Pair<String, Long>>): String? {
        if (currentPackage != null) return currentPackage
        val best = candidates
            .filter { (pkg, lastUsed) ->
                pkg.isNotBlank() && lastUsed > 0L && !isTransientOverlayPackage(pkg)
            }
            .maxByOrNull { it.second }
        if (best != null) {
            currentPackage = best.first
            if (best.second > lastEventTimestampMs) {
                lastEventTimestampMs = best.second
            }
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
    }

    @Synchronized
    fun reset() {
        currentPackage = null
        lastEventTimestampMs = 0L
    }
}
