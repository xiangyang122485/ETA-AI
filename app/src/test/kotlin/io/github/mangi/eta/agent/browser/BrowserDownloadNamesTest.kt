package io.github.mangi.eta.agent.browser

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserDownloadNamesTest {

    @Test
    fun `sanitize keeps one plain filename without separators`() {
        val name = BrowserDownloadNames.sanitize("../../etc/passwd")
        assertFalse(name.contains('/'))
        assertFalse(name.contains('\\'))
        assertTrue(name.contains("passwd"))

        assertEquals("download", BrowserDownloadNames.sanitize("   "))
        assertTrue(BrowserDownloadNames.sanitize("a".repeat(300)).length <= 96)
    }

    @Test
    fun `withExtension derives suffix from mime only when missing`() {
        assertEquals("song.mp3", BrowserDownloadNames.withExtension("song", "audio/mpeg"))
        assertEquals("song.mp3", BrowserDownloadNames.withExtension("song.mp3", "audio/mpeg"))
        assertEquals("clip.mp4", BrowserDownloadNames.withExtension("clip", "video/mp4; codecs=avc1"))
        assertEquals("song", BrowserDownloadNames.withExtension("song", null))
        // 首尾的点会被洗掉，避免造出 ".mp3" 这种只有扩展名的空文件。
        assertEquals("hidden.mp3", BrowserDownloadNames.withExtension(".hidden", "audio/mpeg"))
    }

    @Test
    fun `extensionFor understands streaming manifests`() {
        assertEquals("m3u8", BrowserDownloadNames.extensionFor("application/vnd.apple.mpegurl"))
        assertEquals("mpd", BrowserDownloadNames.extensionFor("application/dash+xml"))
        assertEquals("m4a", BrowserDownloadNames.extensionFor("audio/x-m4a"))
        assertEquals("mp4", BrowserDownloadNames.extensionFor("video/mp4"))
        assertNull(BrowserDownloadNames.extensionFor("application/octet-stream"))
        assertNull(BrowserDownloadNames.extensionFor(""))
    }

    @Test
    fun `fromUrl decodes the last path segment and ignores blob urls`() {
        assertEquals("b c.mp3", BrowserDownloadNames.fromUrl("https://cdn.example.com/a/b%20c.mp3?x=1"))
        assertEquals("clip.mp4", BrowserDownloadNames.fromUrl("https://cdn.example.com/clip.mp4#t=3"))
        assertNull(BrowserDownloadNames.fromUrl("https://cdn.example.com/"))
        assertNull(BrowserDownloadNames.fromUrl("blob:https://cdn.example.com/uuid"))
        assertNull(BrowserDownloadNames.fromUrl(null))
    }

    @Test
    fun `unique avoids overwriting existing downloads`() {
        val directory = Files.createTempDirectory("eta-downloads").toFile()
        try {
            File(directory, "song.mp3").writeText("x")
            assertEquals("song (1).mp3", BrowserDownloadNames.unique(directory, "song.mp3"))
            File(directory, "song (1).mp3").writeText("x")
            assertEquals("song (2).mp3", BrowserDownloadNames.unique(directory, "song.mp3"))
        } finally {
            directory.deleteRecursively()
        }
    }
}
