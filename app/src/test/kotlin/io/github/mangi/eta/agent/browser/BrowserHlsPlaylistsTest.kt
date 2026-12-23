package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BrowserHlsPlaylistsTest {

    @Test
    fun `master picks the highest bandwidth variant and flags separate audio`() {
        val parsed = HlsPlaylists.parse(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="main",URI="audio/main.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,AUDIO="aud",RESOLUTION=1280x720
            high/index.m3u8?token=a,b
            """.trimIndent(),
            "https://cdn.example.com/vod/master.m3u8",
        ) as HlsPlaylists.Parsed.Master

        assertEquals("https://cdn.example.com/vod/high/index.m3u8?token=a,b", parsed.variantUrl)
        assertEquals(2_400_000L, parsed.bandwidth)
        assertTrue(parsed.separateAudio)
        assertFalse(parsed.audioOnly)
    }

    @Test
    fun `master without variants falls back to the audio rendition`() {
        val parsed = HlsPlaylists.parse(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="main",URI="audio/main.m3u8"
            """.trimIndent(),
            "https://radio.example.com/live/master.m3u8",
        ) as HlsPlaylists.Parsed.Master

        assertEquals("https://radio.example.com/live/audio/main.m3u8", parsed.variantUrl)
        assertTrue(parsed.audioOnly)
        assertFalse(parsed.separateAudio)
    }

    @Test
    fun `media playlist collects segments init segment and aes key`() {
        val parsed = HlsPlaylists.parse(
            """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
            #EXTINF:6.006,
            seg1.m4s
            #EXTINF:5.5,
            https://edge.example.com/seg2.m4s?sig=abc
            #EXT-X-ENDLIST
            """.trimIndent(),
            "https://cdn.example.com/vod/playlist.m3u8",
        ) as HlsPlaylists.Parsed.Media

        assertEquals(2, parsed.segments.size)
        assertEquals("https://cdn.example.com/vod/seg1.m4s", parsed.segments[0].url)
        assertEquals("https://edge.example.com/seg2.m4s?sig=abc", parsed.segments[1].url)
        assertEquals(6.006, parsed.segments[0].durationSeconds, 0.0001)
        assertEquals("https://cdn.example.com/vod/init.mp4", parsed.initSegment)
        assertEquals("https://cdn.example.com/vod/key.bin", parsed.segments[0].key?.url)
        val iv = parsed.segments[0].key?.iv
        assertTrue(iv != null && iv.contentEquals(ByteArray(16) { it.toByte() }))
        assertEquals(42L, parsed.mediaSequence)
        assertEquals(6.0, parsed.targetDurationSeconds, 0.0001)
        assertTrue(parsed.ended)
    }

    @Test
    fun `live playlists keep their end flag clear and keys stay optional`() {
        val parsed = HlsPlaylists.parse(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4,
            a.ts
            #EXTINF:4,
            b.ts
            """.trimIndent(),
            "https://live.example.com/channel/index.m3u8",
        ) as HlsPlaylists.Parsed.Media

        assertFalse(parsed.ended)
        assertNull(parsed.segments[0].key)
        assertNull(parsed.initSegment)
        assertEquals("https://live.example.com/channel/a.ts", parsed.segments[0].url)
    }

    @Test
    fun `byterange single file playlists are rejected`() {
        val failure = failure {
            HlsPlaylists.parse(
                """
                #EXTM3U
                #EXT-X-VERSION:4
                #EXTINF:5,
                #EXT-X-BYTERANGE:1000@0
                all.ts
                """.trimIndent(),
                "https://cdn.example.com/vod/one.m3u8",
            )
        }
        assertEquals("MEDIA_UNSUPPORTED", failure.code)
    }

    @Test
    fun `unsupported encryption methods are rejected`() {
        val failure = failure {
            HlsPlaylists.parse(
                """
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key"
                #EXTINF:5,
                a.ts
                """.trimIndent(),
                "https://cdn.example.com/vod/playlist.m3u8",
            )
        }
        assertEquals("MEDIA_ENCRYPTED", failure.code)
    }

    @Test
    fun `non hls documents are rejected`() {
        val failure = failure {
            HlsPlaylists.parse("<html><body>not a playlist</body></html>", "https://example.com/a.m3u8")
        }
        assertEquals("MEDIA_UNSUPPORTED", failure.code)
        assertTrue(failure.message.isNotBlank())
    }

    private fun failure(block: () -> Unit): HlsPlaylists.Failure {
        try {
            block()
        } catch (failure: HlsPlaylists.Failure) {
            return failure
        }
        fail("expected HlsPlaylists.Failure")
        throw AssertionError("unreachable")
    }
}
