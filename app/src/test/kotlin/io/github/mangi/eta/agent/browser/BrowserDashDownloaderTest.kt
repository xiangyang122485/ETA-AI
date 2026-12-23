package io.github.mangi.eta.agent.browser

import android.app.Application
import android.os.Environment
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import okhttp3.Call
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserDashDownloaderTest {

    private var server: HttpServer? = null

    @After
    fun stopServer() {
        server?.stop(0)
    }

    @Test
    fun `video only manifest merges segments after the init segment`() {
        val base = startServer(
            "/d/manifest.mpd" to text(manifest(videoInit = "init.mp4", videoMedia = "s\$Number\$.m4s", audio = false)),
            "/d/init.mp4" to "INIT".toByteArray(),
            "/d/s1.m4s" to "AAA".toByteArray(),
            "/d/s2.m4s" to "BBB".toByteArray(),
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserDashDownloader(context).download(
            manifestUrl = "$base/d/manifest.mpd",
            fileName = "clip",
            userAgent = "Eta-test",
            referer = "https://example.com/watch",
            control = FakeControl(),
        )

        assertEquals("clip.mp4", result.name)
        assertEquals("video/mp4", result.mimeType)
        assertEquals(2, result.segments)
        assertEquals(2, result.totalSegments)
        assertEquals((4 + 3 + 3).toLong(), result.bytes)
        assertTrue(result.warning.isEmpty())
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertArrayEquals("INITAAABBB".toByteArray(), File(directory, result.name).readBytes())
    }

    @Test
    fun `separate audio track falls back to two files when remux is unavailable`() {
        val base = startServer(
            "/d/manifest.mpd" to text(manifest(videoInit = "init.mp4", videoMedia = "s\$Number\$.m4s", audio = true)),
            "/d/init.mp4" to "VINIT".toByteArray(),
            "/d/s1.m4s" to "VIDEO".toByteArray(),
            "/d/s2.m4s" to "VIDEO2".toByteArray(),
            "/d/a-init.mp4" to "AINIT".toByteArray(),
            "/d/a1.m4s" to "AUDIO".toByteArray(),
            "/d/a2.m4s" to "AUDIO2".toByteArray(),
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserDashDownloader(context).download(
            manifestUrl = "$base/d/manifest.mpd",
            fileName = "clip",
            userAgent = "",
            referer = "",
            control = FakeControl(),
        )

        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertEquals(4, result.segments)
        assertEquals(4, result.totalSegments)
        val savedVideo = File(directory, result.name).readBytes()
        assertArrayEquals("VINITVIDEOVIDEO2".toByteArray(), savedVideo)
        // 单元测试环境没有可用的解封装器：音轨必须另存，不能悄悄丢掉。
        assertTrue(result.extraName.isNotEmpty())
        assertTrue(result.warning.contains("音轨无法与视频合并"))
        assertEquals("AINITAUDIOAUDIO2", readSaved(context, result.extraName)?.toString(Charsets.UTF_8))
    }

    @Test
    fun `single file representation streams the whole file`() {
        val payload = ByteArray(300_000) { index -> (index % 251).toByte() }
        val base = startServer(
            "/d/whole.mpd" to text(
                """
                <MPD mediaPresentationDuration="PT60S">
                  <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                      <Representation id="v" bandwidth="1000"><BaseURL>movie.mp4</BaseURL></Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.trimIndent(),
            ),
            "/d/movie.mp4" to payload,
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserDashDownloader(context).download(
            manifestUrl = "$base/d/whole.mpd",
            fileName = "movie",
            userAgent = "",
            referer = "",
            control = FakeControl(),
        )

        assertEquals("movie.mp4", result.name)
        assertEquals(1, result.segments)
        assertEquals(1, result.totalSegments)
        assertEquals(payload.size.toLong(), result.bytes)
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertArrayEquals(payload, File(directory, result.name).readBytes())
    }

    @Test
    fun `drm manifests fail with the encryption code and leave no file`() {
        val base = startServer(
            "/d/drm.mpd" to text(
                """
                <MPD mediaPresentationDuration="PT4S">
                  <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                      <ContentProtection schemeIdUri="urn:uuid:EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED"/>
                      <Representation id="v" bandwidth="1000"><BaseURL>movie.mp4</BaseURL></Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.trimIndent(),
            ),
        )
        val context = RuntimeEnvironment.getApplication()
        val failure = runCatching {
            BrowserDashDownloader(context).download(
                manifestUrl = "$base/d/drm.mpd",
                fileName = "drm",
                userAgent = "",
                referer = "",
                control = FakeControl(),
            )
        }.exceptionOrNull() as? MediaDownloadFailure

        assertEquals("MEDIA_ENCRYPTED", failure?.code)
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertTrue(!File(directory, "drm.mp4").exists())
    }

    @Test
    fun `live timeline keeps the part recorded before the stop`() {
        val base = startServer(
            "/d/live.mpd" to text(
                """
                <MPD type="dynamic" minimumUpdatePeriod="PT1S">
                  <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                      <SegmentTemplate timescale="1000" media="live/${'$'}Time${'$'}.m4s" initialization="live/init.mp4">
                        <SegmentTimeline><S t="0" d="1000"/></SegmentTimeline>
                      </SegmentTemplate>
                      <Representation id="v" bandwidth="1000"/>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.trimIndent(),
            ),
            "/d/live/init.mp4" to "INIT".toByteArray(),
            "/d/live/0.m4s" to "ONE".toByteArray(),
        )

        val context = RuntimeEnvironment.getApplication()
        val result = BrowserDashDownloader(context).download(
            manifestUrl = "$base/d/live.mpd",
            fileName = "live",
            userAgent = "",
            referer = "",
            control = FakeControl(cancelAfterFirstSegment = true),
        )

        assertTrue(result.live)
        assertTrue(result.cancelled)
        assertTrue(result.warning.contains("已停止"))
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        assertArrayEquals("INITONE".toByteArray(), File(directory, result.name).readBytes())
    }

    /** 音轨可能落在公共下载目录，也可能在测试环境里由 MediaStore 托管：两处都找。 */
    private fun readSaved(context: Application, name: String): ByteArray? {
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Eta")
        File(directory, name).takeIf { it.exists() }?.let { return it.readBytes() }
        val resolver = context.contentResolver
        val collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return runCatching {
            resolver.query(collection, null, null, null, null)
                ?.use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
                    val nameColumn = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        val savedName = cursor.getString(nameColumn).orEmpty()
                        // 测试环境的 MediaStore 会在文件名后再补一次扩展名，按前缀认。
                        if (savedName == name || savedName.startsWith("$name.")) {
                            val uri = android.content.ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                            return@runCatching resolver.openInputStream(uri)?.use { it.readBytes() }
                        }
                    }
                    null
                }
        }.getOrNull()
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

    private fun manifest(videoInit: String, videoMedia: String, audio: Boolean): String =
        buildString {
            append("<MPD type=\"static\" mediaPresentationDuration=\"PT8S\">")
            append("<Period>")
            append("<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">")
            append("<SegmentTemplate timescale=\"1\" duration=\"4\" startNumber=\"1\" ")
            append("initialization=\"").append(videoInit).append("\" ")
            append("media=\"").append(videoMedia).append("\"/>")
            append("<Representation id=\"v\" bandwidth=\"2000000\"/>")
            append("</AdaptationSet>")
            if (audio) {
                append("<AdaptationSet contentType=\"audio\" mimeType=\"audio/mp4\">")
                append("<SegmentTemplate timescale=\"1\" duration=\"4\" startNumber=\"1\" ")
                append("initialization=\"a-init.mp4\" media=\"a\$Number\$.m4s\"/>")
                append("<Representation id=\"a\" bandwidth=\"128000\"/>")
                append("</AdaptationSet>")
            }
            append("</Period>")
            append("</MPD>")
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
            if (path.endsWith(".mpd")) "application/dash+xml" else "application/octet-stream",
        )
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun text(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)
}
