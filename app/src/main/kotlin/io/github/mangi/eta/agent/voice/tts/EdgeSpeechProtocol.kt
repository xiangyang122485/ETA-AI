package io.github.mangi.eta.agent.voice.tts

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Pure JVM helpers for Edge's read-aloud WebSocket protocol. */
internal object EdgeSpeechProtocol {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
    const val MAX_SSML_TEXT_BYTES = 4096
    const val MAX_AUDIO_FRAME_BYTES = 512 * 1024
    const val MAX_MP3_BYTES = 4 * 1024 * 1024

    fun configMessage(timestamp: String = edgeTimestamp()): String =
        "X-Timestamp:$timestamp\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}"

    fun ssmlMessage(voiceApiId: String, speed: Float, text: String, requestId: String,
        timestamp: String = edgeTimestamp()): String {
        val voice = edgeVoiceName(voiceApiId)
        val rate = edgeRate(speed)
        val escaped = escapeXml(cleanText(text))
        require(escaped.toByteArray(Charsets.UTF_8).size <= MAX_SSML_TEXT_BYTES) {
            "Edge SSML text exceeds request limit"
        }
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voice'><prosody rate='$rate'>$escaped</prosody></voice></speak>"
        return "X-RequestId:$requestId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            // Edge expects the timestamp's trailing Z even though edgeTimestamp already includes UTC.
            "X-Timestamp:${timestamp}Z\r\n" +
            "Path:ssml\r\n\r\n$ssml"
    }

    fun edgeVoiceName(voiceApiId: String): String {
        val match = Regex("^([a-z]{2,})-([A-Z]{2,})-([A-Za-z0-9]+Neural)$").find(voiceApiId)
            ?: throw IllegalArgumentException("Invalid Edge voice")
        val (language, region, name) = match.destructured
        return "Microsoft Server Speech Text to Speech Voice ($language-$region, $name)"
    }

    fun edgeRate(speed: Float): String {
        require(speed.isFinite() && speed in 0.5f..2f) { "Invalid Edge speed" }
        val percent = Math.round((speed - 1f) * 100f)
        return if (percent >= 0) "+$percent%" else "$percent%"
    }

    fun cleanText(text: String): String = buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                append(char).append(text[index + 1])
                index += 2
            } else {
                append(
                    when (char.code) {
                        in 0..8, in 11..12, in 14..31 -> ' '
                        else -> if (Character.isSurrogate(char)) '\uFFFD' else char
                    },
                )
                index++
            }
        }
    }

    private fun escapeXml(text: String): String = buildString(text.length) {
        for (char in text) append(
            when (char) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                else -> char.toString()
            },
        )
    }

    fun edgeTimestamp(epochSecond: Long = Instant.now().epochSecond): String =
        DateTimeFormatter.ofPattern("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            .withZone(java.time.ZoneOffset.UTC)
            .format(Instant.ofEpochSecond(epochSecond))

    fun mp3FrameLength(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || bytes.size - offset < 4) return 0
        val sync = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
        if (sync and 0xFFE0 != 0xFFE0) return 0
        val version = (bytes[offset + 1].toInt() ushr 3) and 0x03
        val layer = (bytes[offset + 1].toInt() ushr 1) and 0x03
        val bitrateIndex = (bytes[offset + 2].toInt() ushr 4) and 0x0F
        val sampleRateIndex = (bytes[offset + 2].toInt() ushr 2) and 0x03
        if (version == 1 || layer != 1 || bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) return 0
        val bitrates = if (version == 3) {
            intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        } else {
            intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        }
        val sampleRates = intArrayOf(44_100, 48_000, 32_000)
        val sampleRate = sampleRates[sampleRateIndex] / if (version == 3) 1 else if (version == 2) 2 else 4
        val padding = (bytes[offset + 2].toInt() ushr 1) and 0x01
        val coefficient = if (version == 3) 144_000 else 72_000
        val length = coefficient * bitrates[bitrateIndex] / sampleRate + padding
        return if (length >= 4 && length <= bytes.size - offset) length else 0
    }

    fun parseFrame(bytes: ByteArray, binary: Boolean): EdgeFrame {
        if (bytes.size > if (binary) MAX_AUDIO_FRAME_BYTES else 64 * 1024) {
            throw EdgeProtocolException(EdgeProtocolException.Kind.LIMIT)
        }
        if (binary) {
            if (bytes.size < 2) throw malformed("binary size=${bytes.size}")
            val headerLength = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
            val headerEnd = headerLength + 2
            if (headerLength < 4 || headerEnd > bytes.size ||
                bytes[headerEnd - 2] != '\r'.code.toByte() || bytes[headerEnd - 1] != '\n'.code.toByte()
            ) throw malformed("binary size=${bytes.size} headerLength=$headerLength boundary=${bytes.copyOfRange(minOf(headerEnd, bytes.size), minOf(bytes.size, headerEnd + 16)).joinToString("") { "%02x".format(it.toInt() and 0xFF) }}")
            val headers = parseHeaders(bytes, 2, headerEnd)
            val body = bytes.copyOfRange(headerEnd, bytes.size)
            val path = headers["Path"] ?: throw malformed("binary missing Path")
            if (!path.equals("audio", ignoreCase = true)) throw malformed("binary Path=$path")
            val contentType = headers["Content-Type"]
            return when {
                contentType == null && body.isEmpty() -> EdgeFrame.Ignored
                contentType == null -> throw malformed()
                !contentType.equals("audio/mpeg", ignoreCase = true) -> throw malformed("audio Content-Type=$contentType")
                body.isEmpty() -> throw malformed()
                else -> EdgeFrame.Audio(body)
            }
        }
        val separator = indexOfCrlfCrlf(bytes)
        if (separator < 0) throw malformed("text size=${bytes.size} prefix=${bytes.take(40).toByteArray().toString(Charsets.US_ASCII).replace("\r", "\\r").replace("\n", "\\n")}")
        val headers = parseHeaders(bytes, 0, separator)
        val path = headers["Path"] ?: throw malformed()
        return when (path.lowercase(Locale.ROOT)) {
            "turn.end" -> EdgeFrame.TurnEnd
            "turn.start", "response", "audio.metadata" -> EdgeFrame.Ignored
            else -> throw malformed("text Path=$path")
        }
    }

    private fun parseHeaders(bytes: ByteArray, start: Int, end: Int): Map<String, String> {
        if (end - start > 16 * 1024) throw EdgeProtocolException(EdgeProtocolException.Kind.LIMIT)
        val headers = mutableMapOf<String, String>()
        var lineStart = start
        var lines = 0
        while (lineStart < end) {
            val lineEnd = indexOfCrlf(bytes, lineStart, end)
            val actualEnd = if (lineEnd < 0) end else lineEnd
            if (actualEnd == lineStart || ++lines > 64) throw malformed()
            var colon = lineStart
            while (colon < actualEnd && bytes[colon] != ':'.code.toByte()) colon++
            if (colon == lineStart || colon == actualEnd || actualEnd - colon > 4096) throw malformed()
            val keyBytes = bytes.copyOfRange(lineStart, colon)
            val valueBytes = bytes.copyOfRange(colon + 1, actualEnd)
            if (keyBytes.any { it.toInt() !in 0x21..0x7E } || valueBytes.any { it.toInt() !in 0x20..0x7E }) {
                throw malformed()
            }
            val key = keyBytes.toString(Charsets.US_ASCII)
            if (headers.keys.any { it.equals(key, ignoreCase = true) }) throw malformed()
            headers[key] = valueBytes.toString(Charsets.US_ASCII).trim()
            if (lineEnd < 0) break
            lineStart = lineEnd + 2
        }
        if (headers.isEmpty()) throw malformed()
        return headers
    }

    private fun indexOfCrlfCrlf(bytes: ByteArray): Int {
        for (index in 0..bytes.size - 4) {
            if (bytes[index] == '\r'.code.toByte() && bytes[index + 1] == '\n'.code.toByte() &&
                bytes[index + 2] == '\r'.code.toByte() && bytes[index + 3] == '\n'.code.toByte()
            ) return index
        }
        return -1
    }

    private fun indexOfCrlf(bytes: ByteArray, start: Int, end: Int): Int {
        for (index in start until end - 1) {
            if (bytes[index] == '\r'.code.toByte() && bytes[index + 1] == '\n'.code.toByte()) return index
        }
        return -1
    }

    private fun malformed(detail: String? = null) = EdgeProtocolException(EdgeProtocolException.Kind.MALFORMED, detail)
}

internal sealed interface EdgeFrame {
    data class Audio(val bytes: ByteArray) : EdgeFrame
    data object TurnEnd : EdgeFrame
    data object Ignored : EdgeFrame
}

internal class EdgeProtocolException(val kind: Kind, val diagnostic: String? = null) : IOException(kind.name) {
    enum class Kind { MALFORMED, INCOMPLETE, NO_AUDIO, LIMIT }
}

/** Collects one Edge turn, without exposing partial MP3 before a verified turn.end. */
internal class EdgeAudioAssembler(private val maxBytes: Int = EdgeSpeechProtocol.MAX_MP3_BYTES) {
    private val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    private var ended = false

    val audioBytes: Int get() = output.size()

    fun accept(frame: EdgeFrame) {
        if (ended) throw EdgeProtocolException(EdgeProtocolException.Kind.MALFORMED)
        when (frame) {
            EdgeFrame.TurnEnd -> ended = true
            is EdgeFrame.Audio -> {
                if (frame.bytes.size > maxBytes - output.size()) {
                    throw EdgeProtocolException(EdgeProtocolException.Kind.LIMIT)
                }
                output.write(frame.bytes)
            }
            EdgeFrame.Ignored -> Unit
        }
    }

    fun finish(): ByteArray {
        if (!ended) throw EdgeProtocolException(EdgeProtocolException.Kind.INCOMPLETE)
        if (output.size() == 0) throw EdgeProtocolException(EdgeProtocolException.Kind.NO_AUDIO)
        return output.toByteArray()
    }
}

/** Current Sec-MS-GEC v2, ported from the locally retained edge-tts reference. */
internal fun generateEdgeSecMsGec(unixSecond: Long = Instant.now().epochSecond): String {
    val adjustedSecond = unixSecond + EdgeClockSkew.seconds.get()
    val window = Math.floorMod(adjustedSecond, 300L)
    val windowsTicks = (adjustedSecond - window + 11_644_473_600L) * 10_000_000L
    val tokenData = (windowsTicks.toString() + EdgeSpeechProtocol.TRUSTED_CLIENT_TOKEN).toByteArray(Charsets.US_ASCII)
    val digest = edgeSha256Digest(tokenData)
    val cs64Words = edgeCs64Digest(tokenData, digest)
    val cs64 = ByteArray(8).also { bytes ->
        for (index in 0 until 4) {
            bytes[index] = ((cs64Words[0] ushr (index * 8)) and 0xFF).toByte()
            bytes[4 + index] = ((cs64Words[1] ushr (index * 8)) and 0xFF).toByte()
        }
    }.toHexString().uppercase(Locale.ROOT)
    return "$cs64-${digest.toHexString().uppercase(Locale.ROOT)}"
}

internal object EdgeClockSkew {
    val seconds = AtomicLong(0)

    fun parseServerDate(value: String?): Long? = value?.let {
        try {
            Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(it.trim())).epochSecond
        } catch (_: Exception) {
            null
        }
    }

    fun adjustFromServerDate(value: String?, clientSecond: Long = Instant.now().epochSecond): Boolean {
        val serverSecond = parseServerDate(value) ?: return false
        val difference = serverSecond - clientSecond
        if (difference !in -86_400L..86_400L) return false
        // The stored value is the server-minus-local-wall-clock offset. Replacing
        // it (rather than accumulating) matches the reference across repeated 403s.
        seconds.set(difference)
        return true
    }
}

private val SHA256_INITIAL = intArrayOf(
    0x6A09E667.toInt(), 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
    0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19,
)
private val SHA256_STATE = intArrayOf(
    0xFD9FBEA2.toInt(), 0x91243CE7.toInt(), 0xBE499094.toInt(), 0xCD2E1E0A.toInt(),
    0x6C006F49, 0x04BD35AB, 0xFEB0A7E4.toInt(), 0x03EFFBD2,
)
private val SHA256_SCHEDULE = intArrayOf(
    0xEB24BF9E.toInt(), 0x1558691F, 0xA0C09EE2.toInt(), 0x0CFA32BA,
    0xA622EE8C.toInt(), 0xD1DD9491.toInt(), 0xC0DD25A0.toInt(), 0xF9E70AB6.toInt(),
    0xF0C31573.toInt(), 0x7058CE4E, 0x7188E606, 0x00E5AB33,
    0xD258B060.toInt(), 0x72766564,
)
private val SHA256_CONSTANTS = intArrayOf(
    0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
    0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
    0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
    0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
    0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
    0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
    0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
    0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
    0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
    0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
    0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
    0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
    0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
    0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
    0x748F82EE.toInt(), 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
    0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt(),
)
private val SHA256_BLOCK_ADJUSTMENT = 0xC9DC06A7.toInt()
private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80
private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0

private fun edgeSha256Digest(data: ByteArray): ByteArray {
    require(data.size >= 7)
    val length = 57 + data.size
    val padding = ((55 - length) % 64 + 64) % 64
    val exactSize = data.size - 7 + 1 + padding + 8
    val blockData = ByteArray(exactSize)
    data.copyInto(blockData, 0, 7)
    blockData[data.size - 7] = 0x80.toByte()
    for (index in 0 until 8) blockData[exactSize - 1 - index] = ((length * 8L) ushr (index * 8)).toByte()
    var state = edgeSha256Init(data)
    var offset = 0
    while (offset < blockData.size) {
        val words = IntArray(64)
        for (index in 0 until 16) {
            val base = offset + index * 4
            words[index] = ((blockData[base].toInt() and 0xFF) shl 24) or
                ((blockData[base + 1].toInt() and 0xFF) shl 16) or
                ((blockData[base + 2].toInt() and 0xFF) shl 8) or
                (blockData[base + 3].toInt() and 0xFF)
        }
        edgeExpandSchedule(words, 16)
        val working = edgeSha256Rounds(state, words, 0)
        state = IntArray(8) { index -> state[index] + working[index] }
        offset += 64
    }
    return ByteArray(32).also { bytes ->
        for (word in 0 until 8) for (byte in 0 until 4) {
            bytes[word * 4 + byte] = (state[word] ushr ((3 - byte) * 8)).toByte()
        }
    }
}

private fun edgeSha256Init(data: ByteArray): IntArray {
    val words = IntArray(64)
    words[14] = ((data[0].toInt() and 0xFF) shl 16) or ((data[1].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
    words[15] = ((data[3].toInt() and 0xFF) shl 24) or ((data[4].toInt() and 0xFF) shl 16) or
        ((data[5].toInt() and 0xFF) shl 8) or (data[6].toInt() and 0xFF)
    for (index in 16 until 30) {
        var value = SHA256_SCHEDULE[index - 16]
        if (index - 2 >= 14) {
            value += if (index == 16) edgeSigma1(words[index - 2]) xor SHA256_SIGMA1_ADJUSTMENT
            else edgeSigma1(words[index - 2])
        }
        if (index - 7 >= 14) value += words[index - 7]
        if (index - 15 >= 14) {
            value += if (index == 29) edgeSigma0(words[index - 15]) xor SHA256_SIGMA0_ADJUSTMENT
            else edgeSigma0(words[index - 15])
        }
        words[index] = value
    }
    words[30] = edgeSigma1(words[28]) + words[23] + edgeSigma0(words[15]) + words[14] +
        SHA256_BLOCK_ADJUSTMENT - SHA256_CONSTANTS[14]
    edgeExpandSchedule(words, 31)
    val working = edgeSha256Rounds(SHA256_STATE, words, 14)
    return IntArray(8) { index -> SHA256_INITIAL[index] + working[index] }
}

private fun edgeExpandSchedule(words: IntArray, first: Int) {
    for (index in first until 64) {
        val sigma1 = edgeScheduleSigma1(words[index - 2])
        val sigma0 = edgeScheduleSigma0(words[index - 15])
        words[index] = sigma1 + words[index - 7] + sigma0 + words[index - 16]
    }
}

private fun edgeSha256Rounds(state: IntArray, words: IntArray, firstRound: Int): IntArray {
    var a = state[0]
    var b = state[1]
    var c = state[2]
    var d = state[3]
    var e = state[4]
    var f = state[5]
    var g = state[6]
    var h = state[7]
    for (index in firstRound until 64) {
        val constant = if (firstRound == 14 && index == 14) SHA256_BLOCK_ADJUSTMENT else SHA256_CONSTANTS[index]
        val t1 = h + edgeBigSigma1(e) + (g xor (e and (f xor g))) + constant + words[index]
        val t2 = edgeBigSigma0(a) + ((a and b) or (c and (a or b)))
        h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
    }
    return intArrayOf(a, b, c, d, e, f, g, h)
}

private fun edgeSigma0(value: Int) =
    (value ushr 7) xor (value shl 25) xor (value ushr 18) xor (value shl 14) xor (value ushr 3)
private fun edgeSigma1(value: Int) =
    (value ushr 17) xor (value shl 15) xor (value ushr 19) xor (value shl 13) xor (value ushr 10)
private fun edgeScheduleSigma0(value: Int) = edgeSigma0(value)
private fun edgeScheduleSigma1(value: Int) = edgeSigma1(value)
// Edge duplicates the 32-bit register into 64 bits and XORs three right shifts.
// This is intentionally not the usual SHA-256 ROTR expression: in the overlap
// positions, XOR differs from OR when both copies contain a set bit.
private fun edgeRepeatedWord(value: Int): Long {
    val unsigned = value.toLong() and 0xFFFF_FFFFL
    return unsigned or (unsigned shl 32)
}
private fun edgeBigSigma0(value: Int): Int {
    val repeated = edgeRepeatedWord(value)
    return ((repeated ushr 2) xor (repeated ushr 13) xor (repeated ushr 22)).toInt()
}
private fun edgeBigSigma1(value: Int): Int {
    val repeated = edgeRepeatedWord(value)
    return ((repeated ushr 6) xor (repeated ushr 11) xor (repeated ushr 25)).toInt()
}

private val CS64_COEFFICIENTS: Array<Pair<Int, Int>> = arrayOf(
    Pair(0xE82E91B1.toInt(), 0xB32700D0.toInt()), Pair(0x44DE24C6.toInt(), 0x88DFF51D.toInt()),
    Pair(0x3BEB65BC.toInt(), 0x29514038.toInt()), Pair(0xC89C5933.toInt(), 0xB328CBDF.toInt()),
    Pair(0x8D1EC211.toInt(), 0xD405B4D5.toInt()), Pair(0x314EF5D5.toInt(), 0x26E55F3C.toInt()),
    Pair(0xE92491B1.toInt(), 0x607801C6.toInt()), Pair(0xF0A5B9D5.toInt(), 0x82B2C1FB.toInt()),
    Pair(0x06064CF3.toInt(), 0xFA51A3DA.toInt()), Pair(0xDA79FA60.toInt(), 0x207CC464.toInt()),
    Pair(0xBED20560.toInt(), 0x3C3C74F3.toInt()), Pair(0x89F9C9F8.toInt(), 0xD2D14B61.toInt()),
    Pair(0x35FA38C6.toInt(), 0xBB04A2C1.toInt()), Pair(0xCB49E3C6.toInt(), 0xC5626167.toInt()),
)
private val CS64_FACTOR = 0x82893933.toInt()
private val CS64_ADJUSTMENT0 = 0xF2F90B1A.toInt()
private const val CS64_ADJUSTMENT1 = 0x0B1A0000.toInt()

private fun edgeCs64Digest(data: ByteArray, digest: ByteArray): IntArray {
    fun littleWord(offset: Int) = (digest[offset].toInt() and 0xFF) or
        ((digest[offset + 1].toInt() and 0xFF) shl 8) or
        ((digest[offset + 2].toInt() and 0xFF) shl 16) or
        ((digest[offset + 3].toInt() and 0xFF) shl 24)
    val keyA = littleWord(0) or 1
    val keyB = littleWord(4) or 1
    val factors = intArrayOf(keyA * CS64_FACTOR, keyB * CS64_FACTOR)
    val words = littleEndianEvenWords(ByteArray(data.size + 1).also { data.copyInto(it, 1) })
    val termCount = CS64_COEFFICIENTS.size + words.size
    val terms = IntArray(termCount)
    val offsets = IntArray(termCount)
    for (index in CS64_COEFFICIENTS.indices) {
        val coefficient = CS64_COEFFICIENTS[index]
        terms[index] = coefficient.first * factors[index % 2]
        offsets[index] = coefficient.second
    }
    for (index in words.indices) {
        val word = words[index]
        val termIndex = CS64_COEFFICIENTS.size + index
        terms[termIndex] = word * (if ((index and 1) == 0) keyA else keyB)
        val multiplier = if ((index and 1) == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt()
        var offset = edgeRol16(word) * multiplier
        if (index == 0) {
            terms[termIndex] += CS64_ADJUSTMENT0 * factors[0]
            offset += CS64_ADJUSTMENT1
        }
        offsets[termIndex] = offset
    }
    var swapAcc = 0
    var swapLast = 0
    var state = 0
    var acc = 0
    for (index in terms.indices step 2) {
        val x = terms[index]
        val y = terms[index + 1]
        var t = edgeRol16(offsets[index] + x)
        var q = t * 0x76F50F34
        swapAcc += (edgeRol16(q) * 0xC3EFEA97.toInt()) + q
        t = edgeRol16(offsets[index + 1] + y)
        q = t * 0x1881CE3C
        swapLast = (edgeRol16(q) * 0x35BD1EC9) + q
        swapAcc += swapLast
        state = state * keyA + x
        state = edgeRol16(state) * 0xCF98B111.toInt()
        state = edgeRol16(state) * 0x87085B9F.toInt()
        state = edgeRol16(state) * 0x12CEB96D
        state = edgeRol16(state) * 0x257E1D83
        acc += state
        t = state * keyB + y
        t = edgeRol16(t) * 0xA27416F5.toInt()
        t = edgeRol16(t) * 0xD38396FF.toInt()
        state = edgeRol16(edgeRol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
        acc += state
    }
    return intArrayOf(swapLast xor state, swapAcc xor acc)
}

private fun littleEndianEvenWords(data: ByteArray): IntArray {
    val padded = data.copyOf((data.size + 3) and 3.inv())
    val words = IntArray((padded.size / 4) + ((padded.size / 4) and 1))
    for (index in 0 until padded.size / 4) {
        val offset = index * 4
        words[index] = (padded[offset].toInt() and 0xFF) or
            ((padded[offset + 1].toInt() and 0xFF) shl 8) or
            ((padded[offset + 2].toInt() and 0xFF) shl 16) or
            ((padded[offset + 3].toInt() and 0xFF) shl 24)
    }
    return words
}

private fun edgeRol16(value: Int) = (value shl 16) or (value ushr 16)
private fun ByteArray.toHexString() = buildString(size * 2) {
    val hex = "0123456789abcdef"
    for (byte in this@toHexString) {
        val value = byte.toInt() and 0xFF
        append(hex[value ushr 4]); append(hex[value and 15])
    }
}
