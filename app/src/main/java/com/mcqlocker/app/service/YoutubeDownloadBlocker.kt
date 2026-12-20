package com.mcqlocker.app.service

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Multi-layer detector for blocking YouTube video downloads without root:
 * 1. In-app YouTube Download button click & Download quality bottom-sheet detection (EN + BN).
 * 2. Browser URL bar detection for YouTube video downloader websites (Chrome, Samsung Internet, etc.).
 * 3. Dedicated YouTube downloader apps (handled via package list in LockerRepository).
 */
object YoutubeDownloadBlocker {

    val YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.kids",
        "com.google.android.apps.youtube.music"
    )

    val BROWSER_URL_BAR_IDS = mapOf(
        "com.android.chrome" to listOf("com.android.chrome:id/url_bar"),
        "com.chrome.beta" to listOf("com.chrome.beta:id/url_bar"),
        "com.chrome.dev" to listOf("com.chrome.dev:id/url_bar"),
        "com.sec.android.app.sbrowser" to listOf(
            "com.sec.android.app.sbrowser:id/location_bar_edit_text"
        ),
        "org.mozilla.firefox" to listOf(
            "org.mozilla.firefox:id/mozac_browser_toolbar_url_view"
        ),
        "com.brave.browser" to listOf("com.brave.browser:id/url_bar"),
        "com.microsoft.emmx" to listOf("com.microsoft.emmx:id/url_bar"),
        "com.opera.browser" to listOf("com.opera.browser:id/url_field"),
        "com.opera.mini.native" to listOf("com.opera.mini.native:id/url_field")
    )

    private val DOWNLOADER_URL_PATTERNS = listOf(
        "y2mate",
        "y2meta",
        "savefrom",
        "ssyoutube",
        "snaptube",
        "vidmate",
        "ytmp3",
        "ytmp4",
        "yt1s",
        "yt5s",
        "9xbuddy",
        "loader.to",
        "cobalt.tools",
        "genyoutube",
        "keepvid",
        "clipconverter",
        "onlinevideoconverter",
        "flvto",
        "dirpy",
        "ytdown",
        "savetube",
        "x2download",
        "tubeninja",
        "ssvid",
        "youtube-downloader",
        "download-youtube",
        "youtubedownloader",
        "ytdownloader",
        "cnvmp3",
        "ezmp3",
        "ytbdownload",
        "videodownloader",
        "tubemate"
    )

    private val YT_DOWNLOAD_EXACT_LABELS = setOf(
        "download",
        "download video",
        "download short",
        "download playlist",
        "save offline",
        "downloading",
        "ডাউনলোড",
        "ডাউনলোড করুন",
        "ভিডিও ডাউনলোড",
        "অফলাইনে সেভ করুন"
    )

    private val YT_DOWNLOAD_DIALOG_MARKERS = listOf(
        "download quality",
        "remember my settings",
        "ডাউনলোডের গুণমান",
        "ডাউনলোড কোয়ালিটি",
        "download video",
        "ভিডিও ডাউনলোড করুন"
    )

    /**
     * Pure string check for clicked UI text/contentDescription/resourceId inside YouTube app.
     */
    fun isYoutubeDownloadClickText(
        text: String?,
        contentDescription: String?,
        viewId: String?
    ): Boolean {
        val idLower = viewId?.lowercase().orEmpty()
        if (idLower.contains("offline_button") ||
            idLower.contains("download_button") ||
            idLower.contains("offline_action") ||
            idLower.endsWith(":id/download")
        ) {
            return true
        }

        val candidates = listOfNotNull(text, contentDescription)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it.length <= 48 }

        for (label in candidates) {
            if (label in YT_DOWNLOAD_EXACT_LABELS) return true
            if (label.startsWith("download ") && !label.contains("youtube music")) {
                if (label.contains("video") || label.contains("quality") || label.contains("mb")) {
                    return true
                }
            }
            if (label.startsWith("ডাউনলোড") && label.length <= 24) {
                return true
            }
        }
        return false
    }

    /**
     * Pure string check for browser URL bars & search queries attempting to download YouTube videos.
     */
    fun isYoutubeDownloaderUrl(rawUrl: String?): Boolean {
        val url = rawUrl?.trim()?.lowercase() ?: return false
        if (url.isEmpty()) return false

        if (DOWNLOADER_URL_PATTERNS.any { pattern -> url.contains(pattern) }) {
            return true
        }

        // Catch Google searches like "youtube video download" or "yt video downloader"
        val mentionsYoutube = url.contains("youtube") || url.contains("youtu.be") || url.contains("yt+") || url.contains("yt%20")
        val mentionsDownload = url.contains("download") || url.contains("mp4") || url.contains("ডাউনলোড")
        if (mentionsYoutube && mentionsDownload && !url.startsWith("https://m.youtube.com/watch") && !url.startsWith("https://www.youtube.com/watch")) {
            // Allow normal youtube watch pages, block downloader tools/search pages
            if (url.contains("search?") || url.contains("q=") || !url.contains("youtube.com/")) {
                return true
            }
        }
        return false
    }

    /**
     * Checks whether the current AccessibilityNodeInfo tree in YouTube is showing a
     * Download Quality bottom-sheet / confirmation dialog.
     */
    fun isYoutubeDownloadDialogOpen(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val collected = mutableListOf<String>()
        collectTextLimited(root, collected, maxNodes = 80)

        var hasDialogMarker = false
        var hasQualityChoice = false
        var hasDownloadAction = false

        for (raw in collected) {
            val lower = raw.trim().lowercase()
            if (lower.isEmpty()) continue
            if (YT_DOWNLOAD_DIALOG_MARKERS.any { lower.contains(it) }) {
                hasDialogMarker = true
            }
            if (lower.contains("360p") || lower.contains("144p") || lower.contains("720p") || lower.contains("medium (") || lower.contains("low (")) {
                hasQualityChoice = true
            }
            if (lower == "download" || lower == "ডাউনলোড" || lower == "ডাউনলোড করুন") {
                hasDownloadAction = true
            }
        }

        return hasDialogMarker || (hasQualityChoice && hasDownloadAction)
    }

    /**
     * Extracts the URL text from known browser address bars if visible.
     */
    fun extractBrowserUrl(packageName: String, root: AccessibilityNodeInfo?): String? {
        if (root == null) return null
        val ids = BROWSER_URL_BAR_IDS[packageName] ?: return null
        for (id in ids) {
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(id)
            } catch (_: Exception) {
                emptyList()
            }
            for (node in nodes) {
                val text = node.text?.toString()
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    private fun collectTextLimited(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        maxNodes: Int
    ) {
        if (out.size >= maxNodes) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            val child = node.getChild(i) ?: continue
            collectTextLimited(child, out, maxNodes)
        }
    }
}
