package io.github.mangi.eta.agent.multimodal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginMultimodalRequestTest {
    @Test
    fun `absent when plugin result has no media request`() {
        val result = PluginMultimodalRequestParser.parse(JSONObject().put("ok", true), "plugin:test")
        assertEquals(PluginMediaRequestParse.Absent, result)
    }

    @Test
    fun `legacy image request maps to image kind with defaults`() {
        val result = PluginMultimodalRequestParser.parse(
            JSONObject().put(
                "image_request",
                JSONObject()
                    .put("url", "https://example.com/image.png")
                    .put("prompt", "一只柴犬")
                    .put("model", "demo-model"),
            ),
            "plugin:sample",
        )
        assertTrue(result is PluginMediaRequestParse.Valid)
        val request = (result as PluginMediaRequestParse.Valid).request
        assertEquals(PluginMediaKind.IMAGE, request.kind)
        assertEquals("https://example.com/image.png", request.url)
        assertEquals("一只柴犬", request.prompt)
        assertEquals("demo-model", request.model)
        assertEquals("plugin:sample", request.backend)
        assertEquals("auto", request.aspectRatio)
        assertEquals(0, request.durationSeconds)
    }

    @Test
    fun `video and audio requests retain normalized fields`() {
        val video = PluginMultimodalRequestParser.parse(
            JSONObject().put(
                "media_request",
                JSONObject()
                    .put("kind", "video")
                    .put("url", "https://example.com/demo.mp4")
                    .put("prompt", "海边日落")
                    .put("duration", 999),
            ),
            "plugin:video",
        ) as PluginMediaRequestParse.Valid
        assertEquals(PluginMediaKind.VIDEO, video.request.kind)
        assertEquals("16:9", video.request.aspectRatio)
        assertEquals("720p", video.request.resolution)
        assertEquals(60, video.request.durationSeconds)

        val audio = PluginMultimodalRequestParser.parse(
            JSONObject().put(
                "media_request",
                JSONObject()
                    .put("kind", "audio")
                    .put("url", "https://example.com/demo.mp3")
                    .put("voice", "alloy")
                    .put("speed", 8.0)
                    .put("duration_seconds", 12),
            ),
            "plugin:audio",
        ) as PluginMediaRequestParse.Valid
        assertEquals(PluginMediaKind.AUDIO, audio.request.kind)
        assertEquals("alloy", audio.request.voice)
        assertEquals(2.0f, audio.request.speed)
        assertEquals(12, audio.request.durationSeconds)
    }

    @Test
    fun `invalid kind or non https url is rejected with stable code`() {
        val kind = PluginMultimodalRequestParser.parse(
            JSONObject().put(
                "media_request",
                JSONObject().put("kind", "pdf").put("url", "https://example.com/a.pdf"),
            ),
            "plugin:test",
        )
        assertEquals(PluginMediaRequestParse.Invalid("MEDIA_KIND_INVALID", "media_request.kind 仅支持 image、video、audio"), kind)

        val url = PluginMultimodalRequestParser.parse(
            JSONObject().put(
                "media_request",
                JSONObject().put("kind", "image").put("url", "http://example.com/a.png"),
            ),
            "plugin:test",
        )
        assertTrue(url is PluginMediaRequestParse.Invalid && url.code == "MEDIA_URL_INVALID")
    }
}