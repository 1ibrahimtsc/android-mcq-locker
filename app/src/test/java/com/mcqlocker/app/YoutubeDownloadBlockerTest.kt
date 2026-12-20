package com.mcqlocker.app

import com.mcqlocker.app.service.YoutubeDownloadBlocker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeDownloadBlockerTest {

    @Test
    fun `detects English and Bengali YouTube download clicks`() {
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloadClickText("Download", null, null))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloadClickText("ডাউনলোড", null, null))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloadClickText("ডাউনলোড করুন", null, null))
        assertTrue(
            YoutubeDownloadBlocker.isYoutubeDownloadClickText(
                null,
                "Download video",
                "com.google.android.youtube:id/offline_button"
            )
        )
        assertFalse(
            YoutubeDownloadBlocker.isYoutubeDownloadClickText(
                "Class 5 Math Chapter 1 Full Lesson",
                null,
                "com.google.android.youtube:id/title"
            )
        )
    }

    @Test
    fun `blocks YouTube downloader websites while allowing normal YouTube watch`() {
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://www.y2mate.com/youtube/abc"))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://en1.savefrom.net/1-youtube-video-downloader/"))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://ssyoutube.com/watch?v=123"))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://cobalt.tools/"))
        assertTrue(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://www.google.com/search?q=youtube+video+download"))

        assertFalse(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(YoutubeDownloadBlocker.isYoutubeDownloaderUrl("https://www.khanacademy.org/math"))
    }
}
