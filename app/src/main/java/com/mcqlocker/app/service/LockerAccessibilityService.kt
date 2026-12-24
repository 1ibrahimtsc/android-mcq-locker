package com.mcqlocker.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.mcqlocker.app.data.LockerRepository

/**
 * Core Accessibility Service for Samsung Galaxy A03:
 * 1. Detects foreground launches of locked apps (Chrome, YouTube, Games, etc.) instantly.
 * 2. Launches [LockQuizActivity] if the 30-minute unlock window is not active.
 * 3. Blocks YouTube video downloads (in-app Download button/sheet, Chrome downloader URLs,
 *    and dedicated downloader apps like VidMate/Snaptube) EVEN during unlocked time!
 * 4. Optionally guards Android Settings / Uninstall attempts when enabled by parent.
 */
class LockerAccessibilityService : AccessibilityService() {

    private lateinit var repository: LockerRepository
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastContentScanMs = 0L
    private var lastLockLaunchMs = 0L
    private var lastDownloadToastMs = 0L

    companion object {
        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var currentForegroundPackage: String? = null
            private set

        @Volatile
        private var activeInstance: LockerAccessibilityService? = null

        /**
         * Called when the 30-minute unlock timer expires so an already-open app
         * (e.g., YouTube or a Game) is locked immediately without waiting for app switching.
         * Falls back to UsageStatsManager when Accessibility is unavailable (Android Go).
         */
        fun enforceLockNowIfForegroundLocked(context: Context) {
            val repo = LockerRepository.getInstance(context)
            val config = repo.getConfig()
            if (!config.lockerEnabled || repo.isCurrentlyUnlocked()) return

            val fg = currentForegroundPackage
                ?: MonitorForegroundService.detectCurrentForegroundPackage(context)
                ?: return
            if (repo.isAppLocked(fg)) {
                LockScreenLauncher.launchLockScreen(
                    context = context,
                    blockedPackage = fg,
                    isRelockExpiration = true,
                    force = true
                )
            }
        }

        fun launchLockScreen(context: Context, blockedPackage: String) {
            LockScreenLauncher.launchLockScreen(context, blockedPackage)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        repository = LockerRepository.getInstance(this)
        isServiceRunning = true
        activeInstance = this
        MonitorForegroundService.startOrUpdate(this)
    }

    override fun onDestroy() {
        isServiceRunning = false
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing to interrupt
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val config = repository.getConfig()

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (!ForegroundAppTracker.isTransientOverlayPackage(pkg)) {
                    currentForegroundPackage = pkg
                    MonitorForegroundService.markForegroundPackage(pkg)
                }

                // 1. Always block YouTube video downloader apps (VidMate, Snaptube, Seal, etc.)
                if (config.blockYoutubeDownload && repository.isYoutubeDownloaderApp(pkg)) {
                    repository.incrementYoutubeDownloadBlockCount()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showThrottledToast("⛔ ইউটিউব ভিডিও ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে!")
                    return
                }

                // 2. Always lock com.android.settings behind Parent PIN — independent of student exam unlock
                if (repository.shouldEnforceSettingsPinLock(pkg)) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    triggerSettingsPinLockThrottled(pkg)
                    return
                }

                // 3. Check if this app is locked and unlock timer is NOT active
                if (config.lockerEnabled && repository.isAppLocked(pkg) && !repository.isCurrentlyUnlocked()) {
                    triggerLockScreenThrottled(pkg)
                    return
                }

                // 4. Optional Package Installer / uninstall tamper guard when enabled by parent
                if (config.lockerEnabled && config.protectSettings && isTamperSettingsWindow(pkg, event)) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showThrottledToast("🔒 অভিভাবকের অনুমতি ছাড়া সেটিংস বা আনইনস্টল বন্ধ আছে")
                    return
                }

                // 5. Even when unlocked, block YouTube download dialogs & browser downloader sites
                if (config.blockYoutubeDownload) {
                    inspectForYoutubeDownload(pkg)
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (!config.blockYoutubeDownload) return
                if (pkg in YoutubeDownloadBlocker.YOUTUBE_PACKAGES) {
                    val src = event.source
                    val clickedText = event.text?.joinToString(" ") ?: src?.text?.toString()
                    val clickedDesc = event.contentDescription?.toString()
                        ?: src?.contentDescription?.toString()
                    val viewId = src?.viewIdResourceName

                    if (YoutubeDownloadBlocker.isYoutubeDownloadClickText(clickedText, clickedDesc, viewId)) {
                        repository.incrementYoutubeDownloadBlockCount()
                        // Dismiss immediately after click opens sheet/starts download
                        mainHandler.postDelayed({
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }, 150L)
                        showThrottledToast("⛔ ইউটিউব ভিডিও ডাউনলোড করা নিষিদ্ধ!")
                    }
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!config.blockYoutubeDownload) return
                val now = System.currentTimeMillis()
                if (now - lastContentScanMs < 350L) return
                lastContentScanMs = now
                inspectForYoutubeDownload(pkg)
            }
        }
    }

    private fun inspectForYoutubeDownload(pkg: String) {
        val root = rootInActiveWindow ?: return

        if (pkg in YoutubeDownloadBlocker.YOUTUBE_PACKAGES) {
            if (YoutubeDownloadBlocker.isYoutubeDownloadDialogOpen(root)) {
                repository.incrementYoutubeDownloadBlockCount()
                performGlobalAction(GLOBAL_ACTION_BACK)
                showThrottledToast("⛔ ইউটিউব ভিডিও ডাউনলোড করা নিষিদ্ধ!")
            }
            return
        }

        if (pkg in YoutubeDownloadBlocker.BROWSER_URL_BAR_IDS) {
            val url = YoutubeDownloadBlocker.extractBrowserUrl(pkg, root)
            if (YoutubeDownloadBlocker.isYoutubeDownloaderUrl(url)) {
                repository.incrementYoutubeDownloadBlockCount()
                performGlobalAction(GLOBAL_ACTION_BACK)
                showThrottledToast("⛔ ইউটিউব ভিডিও ডাউনলোড ওয়েবসাইট বন্ধ করা হয়েছে!")
            }
        }
    }

    private fun isTamperSettingsWindow(pkg: String, event: AccessibilityEvent): Boolean {
        if (pkg != "com.android.settings" && pkg != "com.google.android.packageinstaller" && pkg != "com.samsung.android.packageinstaller") {
            return false
        }
        val combined = buildString {
            append(event.className?.toString().orEmpty())
            append(' ')
            append(event.text?.joinToString(" ").orEmpty())
        }.lowercase()

        val mentionsApp = combined.contains("mcq") || combined.contains("locker")
        val mentionsDanger = combined.contains("accessibility") ||
            combined.contains("uninstall") ||
            combined.contains("force stop") ||
            combined.contains("device admin") ||
            combined.contains("আনইনস্টল")
        return mentionsApp && mentionsDanger
    }

    private fun triggerLockScreenThrottled(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - lastLockLaunchMs < 600L) return
        lastLockLaunchMs = now
        launchLockScreen(this, pkg)
    }

    private fun triggerSettingsPinLockThrottled(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - lastLockLaunchMs < 600L) return
        lastLockLaunchMs = now
        LockScreenLauncher.launchSettingsPinLock(this, pkg)
    }

    private fun showThrottledToast(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastDownloadToastMs < 1800L) return
        lastDownloadToastMs = now
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}
