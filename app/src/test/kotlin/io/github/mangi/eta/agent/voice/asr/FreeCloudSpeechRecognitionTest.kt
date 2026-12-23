package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.validateSpeechSettings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.CloudflareAsrConfig
import io.github.mangi.eta.data.model.GroqAsrConfig
import io.github.mangi.eta.data.model.GroqAsrModel
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.SiliconFlowAsrConfig
import io.github.mangi.eta.data.model.WhisperModel
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeCloudSpeechRecognitionTest {
    @Test fun siliconFlowUsesOnlyItsOwnEndpointAndMultipartFields() {
        val request = siliconFlowAsrRequest(
            SpeechSettings(siliconflowAsr = SiliconFlowAsrConfig(baseUrl = "https://example.invalid/proxy/v1/")),
            " own-key ", byteArrayOf(1, 2, 3),
        )
        assertEquals("https://example.invalid/proxy/v1/audio/transcriptions", request.url.toString())
        assertEquals("Bearer own-key", request.header("Authorization"))
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("name=\"model\""))
        assertTrue(body.contains("FunAudioLLM/SenseVoiceSmall"))
        assertTrue(body.contains("name=\"file\"; filename=\"speech.wav\""))
    }

    @Test fun groqUsesOfficialEndpointMultipartModelAndBearerHeader() {
        val wav = byteArrayOf(1, 2, 3)
        val request = groqAsrRequest(SpeechSettings(), " gsk_test-key ", wav)
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer gsk_test-key", request.header("Authorization"))
        assertNull(request.url.query)
        val contentType = request.body!!.contentType()!!
        assertEquals("multipart", contentType.type)
        assertEquals("form-data", contentType.subtype)
        val boundary = contentType.parameter("boundary")!!
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.endsWith("--$boundary--\r\n"))
        assertTrue(body.contains("name=\"file\"; filename=\"speech.wav\""))
        assertTrue(body.contains("Content-Type: audio/wav"))
        assertTrue(body.contains("name=\"model\"\r\n\r\nwhisper-large-v3-turbo"))
        assertEquals(2, Regex("Content-Disposition: form-data; name=").findAll(body).count())
    }

    @Test fun groqPreservesBaseUrlPrefixAndSupportsLargeV3() {
        val request = groqAsrRequest(
            SpeechSettings(groqAsr = GroqAsrConfig(
                baseUrl = " https://example.invalid/proxy/openai/v1/ ",
                model = GroqAsrModel.WHISPER_LARGE_V3,
            )),
            "test-key",
            byteArrayOf(1, 2, 3),
        )
        assertEquals("https://example.invalid/proxy/openai/v1/audio/transcriptions", request.url.toString())
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("name=\"model\"\r\n\r\nwhisper-large-v3\r\n"))
        assertFalse(body.contains("whisper-large-v3-turbo"))
    }

    @Test fun groqRejectsInvalidUrlAndKeyBeforeBuildingARequest() {
        for (url in listOf("http://example.invalid/v1", "https://key@example.invalid/v1", "https://example.invalid/v1?key=secret")) {
            assertEquals(SpeechErrorCode.CONFIGURATION, assertThrows(SpeechFailure::class.java) {
                groqAsrRequest(SpeechSettings(groqAsr = GroqAsrConfig(baseUrl = url)), "test-key", byteArrayOf())
            }.code)
        }
        for (key in listOf("", " ", "two words", "bad\r\nAuthorization: injected")) {
            assertEquals(SpeechErrorCode.CREDENTIALS, assertThrows(SpeechFailure::class.java) {
                groqAsrRequest(SpeechSettings(), key, byteArrayOf())
            }.code)
        }
    }

    @Test fun groqValidationUsesOnlyGroqConfigurationAndCredentials() {
        val settings = SpeechSettings(
            asr = AsrProvider.GROQ,
            qwenAsr = io.github.mangi.eta.data.model.QwenSpeechConfig(baseUrl = "invalid-unused-url"),
        )
        validateSpeechSettings(settings, SpeechCredentials(groqAsr = "test-key"), synthesis = false)
        assertEquals(SpeechErrorCode.CONFIGURATION, assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(settings, SpeechCredentials(qwenAsr = "other-key"), synthesis = false)
        }.code)
        assertEquals(SpeechErrorCode.CREDENTIALS, assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(settings, SpeechCredentials(groqAsr = "bad key"), synthesis = false)
        }.code)
    }

    @Test fun groqAcceptsOnlyStringTextAndMapsMalformedResponsesToSpeechFailures() {
        assertEquals("完整转写", groqAsrTranscript(JSONObject().put("text", " 完整转写\n")))
        assertEquals("", groqAsrTranscript(JSONObject().put("text", " \n\t")))
        for (payload in listOf(JSONObject(), JSONObject().put("text", JSONObject.NULL), JSONObject().put("text", 42))) {
            assertEquals(SpeechErrorCode.PROTOCOL, assertThrows(SpeechFailure::class.java) {
                groqAsrTranscript(payload)
            }.code)
        }
        val error = assertThrows(SpeechFailure::class.java) {
            groqAsrTranscript(JSONObject().put("error", JSONObject().put("message", "private response")))
        }
        assertEquals(SpeechErrorCode.SERVER, error.code)
        assertFalse(error.userMessage.contains("private"))
        assertFalse(error.toString().contains("private"))
    }

    @Test fun cloudflareUsesRawWavAndSelectedModelWithoutAddingChatMessages() {
        val settings = SpeechSettings(cloudflareAsr = CloudflareAsrConfig(
            baseUrl = "https://example.invalid/client/v4",
            accountId = "account-123",
            model = WhisperModel.TINY,
        ))
        val request = cloudflareAsrRequest(settings, "cf-key", byteArrayOf(1, 2, 3))
        assertEquals("https://example.invalid/client/v4/accounts/account-123/ai/models/@cf/openai/whisper-tiny-en",
            request.url.toString())
        assertEquals("Bearer cf-key", request.header("Authorization"))
        assertEquals("audio/wav", request.header("Content-Type"))
        assertTrue(request.header("X-Request-Id")!!.isNotBlank())
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), buffer.readByteArray())
    }
}
