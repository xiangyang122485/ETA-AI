package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.agent.voice.audio.edgeWebSocketUrl
import io.github.mangi.eta.data.model.EdgeTtsConfig
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeSpeechProtocolTest {
    @Test fun defaultWebSocketUrlIsAcceptedAndConvertedForOkHttp() {
        val expected = EdgeTtsConfig().baseUrl.replace("wss://", "https://")
        assertEquals(expected, edgeWebSocketUrl(EdgeTtsConfig().baseUrl).toString())
        assertEquals(expected, edgeWebSocketUrl(expected).toString())
    }

    @Test fun secMsGecMatchesReferenceVectorsAndFiveMinuteWindows() {
        withClockSkew(0) {
            assertEquals(
                "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
                generateEdgeSecMsGec(1_700_000_000),
            )
            val start = generateEdgeSecMsGec(1_700_000_100)
            assertEquals(
                "0919602B5750900A-EC9DD394F23CB5635CF62A0E8E24136DCD32B26D10C543B10082E482D7516397",
                start,
            )
            assertEquals(start, generateEdgeSecMsGec(1_700_000_399))
            assertEquals(
                "73C7C85FE76CF347-452672184D494A9F80E179C2FBFEE2E98480C4D4AAFC1F4A577E43B023BEEEC9",
                generateEdgeSecMsGec(1_700_000_400),
            )
            assertTrue(Regex("^[0-9A-F]{16}-[0-9A-F]{64}$").matches(generateEdgeSecMsGec()))
        }
    }

    @Test fun serverDateCorrectionAffectsTokenWindow() {
        withClockSkew(0) {
            assertEquals(
                "0919602B5750900A-EC9DD394F23CB5635CF62A0E8E24136DCD32B26D10C543B10082E482D7516397",
                generateEdgeSecMsGec(1_700_000_100),
            )
            assertTrue(EdgeClockSkew.adjustFromServerDate("Tue, 14 Nov 2023 22:13:20 GMT", 1_699_999_900))
            assertEquals(100L, EdgeClockSkew.seconds.get())
            assertEquals(
                "0919602B5750900A-EC9DD394F23CB5635CF62A0E8E24136DCD32B26D10C543B10082E482D7516397",
                generateEdgeSecMsGec(1_700_000_000),
            )
            assertEquals(1_700_000_000L, EdgeClockSkew.parseServerDate("Tue, 14 Nov 2023 22:13:20 GMT"))
            assertEquals(null, EdgeClockSkew.parseServerDate("not a date"))
            EdgeClockSkew.seconds.set(20)
            assertTrue(EdgeClockSkew.adjustFromServerDate("Tue, 14 Nov 2023 22:13:20 GMT", 1_699_999_900))
            assertEquals(100L, EdgeClockSkew.seconds.get())
        }
    }

    @Test fun ssmlEscapesTextAndUsesSelectedVoiceAndRate() {
        val message = EdgeSpeechProtocol.ssmlMessage(
            "zh-CN-XiaoxiaoNeural",
            1.25f,
            "a < b & c\u000Bd",
            "request-id",
            "Tue Nov 14 2023 22:13:20",
        )
        assertEquals(
            "X-RequestId:request-id\r\n" +
                "Content-Type:application/ssml+xml\r\n" +
                "X-Timestamp:Tue Nov 14 2023 22:13:20Z\r\n" +
                "Path:ssml\r\n\r\n" +
                "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)'>" +
                "<prosody rate='+25%'>a &lt; b &amp; c d</prosody></voice></speak>",
            message,
        )
        assertEquals("-50%", EdgeSpeechProtocol.edgeRate(0.5f))
        assertTrue(EdgeSpeechProtocol.cleanText("😀\uD800").contains("😀\uFFFD"))
        assertThrows(IllegalArgumentException::class.java) { EdgeSpeechProtocol.edgeRate(Float.NaN) }
    }

    @Test fun speechConfigRequestsExpectedMp3AndBoundaryMetadata() {
        assertEquals(
            "X-Timestamp:timestamp\r\n" +
                "Content-Type:application/json; charset=utf-8\r\n" +
                "Path:speech.config\r\n\r\n" +
                "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
                "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
                "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}",
            EdgeSpeechProtocol.configMessage("timestamp"),
        )
        assertEquals(
            "Tue Nov 14 2023 22:13:20 GMT+0000 (Coordinated Universal Time)",
            EdgeSpeechProtocol.edgeTimestamp(Instant.parse("2023-11-14T22:13:20Z").epochSecond),
        )
    }

    @Test fun observedMp3FramesHaveExpected24Khz48KbpsBoundaries() {
        val mp3 = ByteArray(288)
        val header = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x64, 0xC4.toByte())
        header.copyInto(mp3, 0)
        header.copyInto(mp3, 144)
        assertEquals(144, EdgeSpeechProtocol.mp3FrameLength(mp3, 0))
        assertEquals(144, EdgeSpeechProtocol.mp3FrameLength(mp3, 144))
        assertEquals(0, EdgeSpeechProtocol.mp3FrameLength(mp3, 200))
        assertEquals(0, EdgeSpeechProtocol.mp3FrameLength(mp3, 287))
        mp3[2] = 0x66
        assertEquals(145, EdgeSpeechProtocol.mp3FrameLength(mp3, 0))
    }

    @Test fun binaryAudioFrameParsesHeaderLengthAndPayload() {
        val audio = byteArrayOf(0, 1, 2, 3, 0xFF.toByte())
        val frame = EdgeSpeechProtocol.parseFrame(binaryFrame(audio), binary = true) as EdgeFrame.Audio
        assertArrayEquals(audio, frame.bytes)
        assertEquals(
            EdgeFrame.Ignored,
            EdgeSpeechProtocol.parseFrame(binaryFrame(byteArrayOf(), contentType = null), binary = true),
        )
    }

    @Test fun observedBinaryFrameBoundariesStartMp3AtDeclaredHeaderEnd() {
        val prefix = "Path:audio\r\nContent-Type:audio/mpeg\r\nX-Test:"
        val headers = prefix + "a".repeat(126 - prefix.length) + "\r\n"
        assertEquals(128, headers.length)
        val audio = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x64, 0xC4.toByte())
        val bytes = byteArrayOf(0, 128.toByte()) + headers.toByteArray(Charsets.US_ASCII) + audio
        assertArrayEquals(audio, (EdgeSpeechProtocol.parseFrame(bytes, binary = true) as EdgeFrame.Audio).bytes)
    }

    @Test fun textFramesRecognizeTerminalAndIgnoreMetadataWithoutReadingText() {
        assertEquals(
            EdgeFrame.TurnEnd,
            EdgeSpeechProtocol.parseFrame("Path:turn.end\r\n\r\n".toByteArray(), binary = false),
        )
        assertEquals(
            EdgeFrame.Ignored,
            EdgeSpeechProtocol.parseFrame(
                "Path:audio.metadata\r\n\r\n{\"Metadata\":[]}".toByteArray(),
                binary = false,
            ),
        )
        assertThrows(EdgeProtocolException::class.java) {
            EdgeSpeechProtocol.parseFrame("Path:unknown\r\n\r\n".toByteArray(), binary = false)
        }
    }

    @Test fun malformedBinaryFramesAreRejected() {
        val malformed = listOf(
            byteArrayOf(0),
            byteArrayOf(0, 20, 1, 2),
            binaryFrame(byteArrayOf(1), contentType = null),
            binaryFrame(byteArrayOf()),
            binaryFrame(byteArrayOf(1), contentType = "audio/wav"),
            byteArrayOf(0, 10) + "X-Test:value\r\n\r\nbody".toByteArray(),
        )
        for (bytes in malformed) {
            assertThrows(EdgeProtocolException::class.java) {
                EdgeSpeechProtocol.parseFrame(bytes, binary = true)
            }
        }
    }

    @Test fun assemblerRequiresCompleteNonEmptyTurnAndEnforcesCap() {
        val incomplete = EdgeAudioAssembler()
        incomplete.accept(EdgeFrame.Audio(byteArrayOf(1, 2)))
        assertThrows(EdgeProtocolException::class.java) { incomplete.finish() }

        val empty = EdgeAudioAssembler()
        empty.accept(EdgeFrame.TurnEnd)
        assertThrows(EdgeProtocolException::class.java) { empty.finish() }

        val limited = EdgeAudioAssembler(maxBytes = 3)
        assertThrows(EdgeProtocolException::class.java) {
            limited.accept(EdgeFrame.Audio(byteArrayOf(1, 2, 3, 4)))
        }

        val complete = EdgeAudioAssembler()
        complete.accept(EdgeFrame.Audio(byteArrayOf(1, 2)))
        complete.accept(EdgeFrame.Ignored)
        complete.accept(EdgeFrame.TurnEnd)
        assertArrayEquals(byteArrayOf(1, 2), complete.finish())
        assertEquals(2, complete.audioBytes)
    }

    private fun binaryFrame(body: ByteArray, contentType: String? = "audio/mpeg"): ByteArray {
        val headers = if (contentType == null) "Path:audio" else "Path:audio\r\nContent-Type:$contentType"
        val headerBytes = (headers + "\r\n").toByteArray(Charsets.US_ASCII)
        return byteArrayOf((headerBytes.size ushr 8).toByte(), headerBytes.size.toByte()) +
            headerBytes + body
    }

    private fun withClockSkew(seconds: Long, block: () -> Unit) {
        val previous = EdgeClockSkew.seconds.getAndSet(seconds)
        try {
            block()
        } finally {
            EdgeClockSkew.seconds.set(previous)
        }
    }
}
