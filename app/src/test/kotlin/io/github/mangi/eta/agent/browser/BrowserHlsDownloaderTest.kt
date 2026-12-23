package io.github.mangi.eta.agent.browser

import android.app.Application
import android.os.Environment
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserHlsDownloaderTest {

    private var server: HttpServer? = null

    @After
    fun stopServer() {
        server?.stop(0)
    }

    @Test
    fun `picks the top variant merges segments and saves one file`() {
        val first = "hello-".toByteArray()
        val second = "world".toByteArray()
        val base = startServer(
            "/master.m3u8" to text(
                """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=500000
                low/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2000000
                high/index.m3u8
                """.trimIndent(),
            ),
            "/high/index.m3u8" to text(
                """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:10
                #EXT-X-MEDIA-SEQUENCE:0
                #EXTINF:10,
                a.ts
                #EXTINF:10,
                b.ts
                #EXT-X-ENDLIST
                """.trimIndent(),
            ),
            "/high/a.ts" to first,
            "/high/b.ts" to second,
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserHlsDownloader(context).download(
            manifestUrl = "$base/master.m3u8",
            fileName = "clip.mp4",
            userAgent = "Eta-test",
            referer = "https://example.com/watch",
            control = FakeControl(),
        )

        assertEquals("clip.ts", result.name)
        assertEquals(2, result.segments)
        assertEquals(2, result.totalSegments)
        assertEquals((first.size + second.size).toLong(), result.bytes)
        assertEquals("video/mp2t", result.mimeType)
        assertTrue(result.warning.isEmpty())
        assertFalse(result.cancelled)
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        val saved = File(directory, result.name).readBytes()
        assertArrayEquals(first + second, saved)
    }

    @Test
    fun `fmp4 playlists keep the init segment and use the mp4 extension`() {
        val init = "INIT".toByteArray()
        val segment = "PAYLOAD".toByteArray()
        val base = startServer(
            "/vod/playlist.m3u8" to text(
                """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:4
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:4,
                one.m4s
                #EXT-X-ENDLIST
                """.trimIndent(),
            ),
            "/vod/init.mp4" to init,
            "/vod/one.m4s" to segment,
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserHlsDownloader(context).download(
            manifestUrl = "$base/vod/playlist.m3u8",
            fileName = "vod",
            userAgent = "",
            referer = "",
            control = FakeControl(),
        )

        assertEquals("vod.mp4", result.name)
        assertEquals("video/mp4", result.mimeType)
        val saved = File(File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta"), result.name).readBytes()
        assertArrayEquals(init + segment, saved)
    }

    @Test
    fun `live playlists keep recording until the list ends`() {
        val calls = AtomicInteger(0)
        val first = text(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:7
            #EXTINF:1,
            a.ts
            """.trimIndent(),
        )
        val second = text(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:7
            #EXTINF:1,
            a.ts
            #EXTINF:1,
            b.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        val base = startServer(
            "/live/index.m3u8" to { calls.incrementAndGet().let { if (it <= 1) first else second } },
            "/live/a.ts" to "one".toByteArray(),
            "/live/b.ts" to "two".toByteArray(),
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserHlsDownloader(context).download(
            manifestUrl = "$base/live/index.m3u8",
            fileName = "live",
            userAgent = "",
            referer = "",
            control = FakeControl(),
        )

        assertTrue(result.live)
        assertEquals(2, result.segments)
        assertTrue(result.warning.isEmpty())
        val saved = File(File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta"), result.name).readBytes()
        assertArrayEquals("onetwo".toByteArray(), saved)
    }

    @Test
    fun `cancel keeps the part already written`() {
        val base = startServer(
            "/vod/three.m3u8" to text(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4,
                a.ts
                #EXTINF:4,
                b.ts
                #EXTINF:4,
                c.ts
                #EXT-X-ENDLIST
                """.trimIndent(),
            ),
            "/vod/a.ts" to "AAA".toByteArray(),
            "/vod/b.ts" to "BBB".toByteArray(),
            "/vod/c.ts" to "CCC".toByteArray(),
        )
        val control = FakeControl(cancelAfterFirstSegment = true)

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserHlsDownloader(context).download(
            manifestUrl = "$base/vod/three.m3u8",
            fileName = "partial",
            userAgent = "",
            referer = "",
            control = control,
        )

        assertTrue(result.cancelled)
        assertEquals(1, result.segments)
        assertTrue(result.warning.contains("已停止"))
        val saved = File(File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta"), result.name).readBytes()
        assertArrayEquals("AAA".toByteArray(), saved)
    }

    @Test
    fun `failed segments leave no file`() {
        val base = startServer(
            "/bad/index.m3u8" to text(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4,
                missing.ts
                #EXT-X-ENDLIST
                """.trimIndent(),
            ),
        )
        val context = RuntimeEnvironment.getApplication()
        val broken = runCatching {
            BrowserHlsDownloader(context).download(
                manifestUrl = "$base/bad/index.m3u8",
                fileName = "broken",
                userAgent = "",
                referer = "",
                control = FakeControl(),
            )
        }.exceptionOrNull() as? MediaDownloadFailure
        assertEquals("DOWNLOAD_FAILED", broken?.code)
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertFalse(File(directory, "broken.ts").exists())
    }

    private class FakeControl(
        private val cancelAfterFirstSegment: Boolean = false,
    ) : DownloadControl {
        @Volatile
        override var cancelled: Boolean = false

        override fun track(call: Call) = Unit

        override fun untrack(call: Call) = Unit

        override fun onProgress(done: Int, total: Int, bytes: Long) {
            if (cancelAfterFirstSegment && done >= 1) cancelled = true
        }

        override fun onPhase(title: String, detail: String) = Unit
    }

    private fun startServer(vararg routes: Pair<String, Any>): String {
        val created = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        routes.forEach { (path, source) ->
            created.createContext(path) { exchange ->
                val body = when (source) {
                    is ByteArray -> source
                    is Function0<*> -> @Suppress("UNCHECKED_CAST") (source as () -> ByteArray)()
                    else -> ByteArray(0)
                }
                respond(exchange, path, body)
            }
        }
        created.start()
        server = created
        return "http://127.0.0.1:${created.address.port}"
    }

    private fun respond(exchange: HttpExchange, path: String, body: ByteArray) {
        exchange.responseHeaders.add(
            "Content-Type",
            if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream",
        )
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun text(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)
}
