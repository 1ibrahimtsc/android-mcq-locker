package com.mcqlocker.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.ui.LockQuizActivity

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

        private val IGNORED_SYSTEM_PACKAGES = setOf(
            "com.android.systemui",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.sec.android.app.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3",
            "com.samsung.android.incallui",
            "com.android.dialer"
        )

        /**
         * Called when the 30-minute unlock timer expires so an already-open app
         * (e.g., YouTube or a Game) is locked immediately without waiting for app switching.
         */
        fun enforceLockNowIfForegroundLocked(context: Context) {
            val repo = LockerRepository.getInstance(context)
            val config = repo.getConfig()
            if (!config.lockerEnabled || repo.isCurrentlyUnlocked()) return

            val fg = currentForegroundPackage ?: return
            if (repo.isAppLocked(fg)) {
                launchLockScreen(context, fg)
            }
        }

        fun launchLockScreen(context: Context, blockedPackage: String) {
            val intent = Intent(context, LockQuizActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
                putExtra(LockQuizActivity.EXTRA_BLOCKED_PACKAGE, blockedPackage)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                // Fallback: bring user to home if overlay permission was revoked
                activeInstance?.performGlobalAction(GLOBAL_ACTION_HOME)
            }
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
                if (pkg !in IGNORED_SYSTEM_PACKAGES) {
                    currentForegroundPackage = pkg
                }

                // 1. Always block YouTube video downloader apps (VidMate, Snaptube, Seal, etc.)
                if (config.blockYoutubeDownload && repository.isYoutubeDownloaderApp(pkg)) {
                    repository.incrementYoutubeDownloadBlockCount()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showThrottledToast("⛔ ইউটিউব ভিডিও ডাউনলোডার অ্যাপ বন্ধ করা হয়েছে!")
                    return
                }

                // 2. Check if this app is locked and unlock timer is NOT active
                if (config.lockerEnabled && repository.isAppLocked(pkg) && !repository.isCurrentlyUnlocked()) {
                    triggerLockScreenThrottled(pkg)
                    return
                }

                // 3. Optional Settings tamper guard (prevents child from disabling accessibility/uninstalling)
                if (config.lockerEnabled && config.protectSettings && isTamperSettingsWindow(pkg, event)) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showThrottledToast("🔒 অভিভাবকের অনুমতি ছাড়া সেটিংস পরিবর্তন বন্ধ আছে")
                    return
                }

                // 4. Even when unlocked, block YouTube download dialogs & browser downloader sites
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

    private fun showThrottledToast(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastDownloadToastMs < 1800L) return
        lastDownloadToastMs = now
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}
