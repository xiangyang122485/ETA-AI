package io.github.mangi.eta.agent.voice.tts

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.EdgeTtsConfig
import io.github.mangi.eta.data.model.EdgeVoice
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechHttp
import io.github.mangi.eta.agent.voice.audio.edgeWebSocketUrl

private const val EDGE_SAMPLE_RATE = 24_000
private const val EDGE_CHANNEL_COUNT = 1
private const val MAX_EDGE_PCM_BYTES = 192L * 1024L * 1024L
private const val CODEC_POLL_MS = 10L

private val edgeHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()
}

/**
 * Synthesizes only with the selected Edge voice. The MP3 for each WebSocket turn is
 * accepted only after turn.end, then decoded to the fixed 24 kHz/16-bit/mono PCM
 * contract used by SpeechPcmOutput. No system or cloud-provider fallback exists here.
 */
internal suspend fun synthesizeEdge(
    config: EdgeTtsConfig,
    text: String,
    onAudio: (ByteArray) -> Unit,
) = withContext(Dispatchers.IO) {
    try {
        if (text.isBlank()) throw edgeFailure(SpeechErrorCode.NO_SPEECH, "没有可朗读的文字")
        if (config.baseUrl.isBlank()) throw edgeFailure(SpeechErrorCode.CONFIGURATION, "Edge 语音服务地址为空")
        // Validate SSML size and voice/rate before opening a socket.
        EdgeSpeechProtocol.ssmlMessage(
            config.voice.apiId,
            config.speed,
            text,
            edgeConnectionId(),
        )
        val mp3 = requestEdgeAudio(config, text)
        decodeEdgeMp3(mp3, onAudio)
    } catch (error: CancellationException) {
        throw error
    } catch (error: SpeechFailure) {
        throw error
    } catch (error: EdgeProtocolException) {
        throw edgeProtocolFailure(error)
    } catch (error: IllegalArgumentException) {
        throw edgeFailure(SpeechErrorCode.CONFIGURATION, "Edge 语音配置无效，请检查服务地址、音色和语速")
    } catch (_: Exception) {
        throw edgeFailure(SpeechErrorCode.NETWORK, "Edge 语音服务连接失败，请检查网络后重试")
    }
}

private suspend fun requestEdgeAudio(config: EdgeTtsConfig, text: String): ByteArray {
    val url = edgeWebSocketUrl(config.baseUrl)
    return try {
        receiveEdgeTurn(url, config.voice, config.speed, text)
    } catch (error: EdgeHandshakeException) {
        if (error.code != 403 || !error.clockCorrected) throw error.connectionFailure()
        // Edge's token is time-windowed. Retry the same provider once after correcting
        // only the local clock estimate; no audio has been exposed at this point.
        try {
            receiveEdgeTurn(url, config.voice, config.speed, text)
        } catch (retryError: EdgeHandshakeException) {
            throw retryError.connectionFailure()
        }
    }
}

private suspend fun receiveEdgeTurn(
    baseUrl: HttpUrl,
    voice: EdgeVoice,
    speed: Float,
    text: String,
): ByteArray = EdgeSpeechConnection(edgeRequest(baseUrl, voice, speed, text)).use { connection ->
    connection.awaitOpen()
    connection.send(EdgeSpeechProtocol.configMessage())
    connection.send(
        EdgeSpeechProtocol.ssmlMessage(
            voice.apiId,
            speed,
            text,
            edgeConnectionId(),
            EdgeSpeechProtocol.edgeTimestamp(),
        ),
    )
    val assembler = EdgeAudioAssembler()
    for (frame in connection.frames) {
        assembler.accept(frame)
        if (frame === EdgeFrame.TurnEnd) break
    }
    connection.failure?.let { throw it }
    assembler.finish()
}

private fun edgeRequest(
    baseUrl: HttpUrl,
    voice: EdgeVoice,
    speed: Float,
    text: String,
): Request {
    // Constructing SSML here catches invalid text before the connection starts. The
    // request is sent again after onOpen with a fresh timestamp and request id.
    EdgeSpeechProtocol.ssmlMessage(voice.apiId, speed, text, edgeConnectionId())
    val url = baseUrl.newBuilder()
        .addQueryParameter("TrustedClientToken", EdgeSpeechProtocol.TRUSTED_CLIENT_TOKEN)
        .addQueryParameter("ConnectionId", edgeConnectionId())
        .addQueryParameter("Sec-MS-GEC", generateEdgeSecMsGec())
        .addQueryParameter("Sec-MS-GEC-Version", EdgeSpeechProtocol.SEC_MS_GEC_VERSION)
        .build()
    return Request.Builder()
        .url(url)
        .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0")
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Cookie", "muid=${UUID.randomUUID().toString().replace("-", "").uppercase(Locale.ROOT)};")
        .build()
}

private fun edgeConnectionId(): String = UUID.randomUUID().toString().replace("-", "")

private class EdgeHandshakeException(
    val code: Int,
    val clockCorrected: Boolean,
) : IOException("Edge handshake HTTP $code") {
    fun connectionFailure(): SpeechFailure = edgeHttpFailure(code)
}

private class EdgeSpeechConnection(request: Request) : Closeable {
    private val ready = CompletableDeferred<Unit>()
    private val opened = AtomicBoolean(false)
    private val failureRef = AtomicReference<SpeechFailure?>(null)
    val failure: SpeechFailure? get() = failureRef.get()
    val frames = Channel<EdgeFrame>(16)
    private val webSocket: WebSocket

    init {
        webSocket = edgeHttpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.set(true)
                    ready.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    receive(webSocket, false, text.toByteArray(Charsets.UTF_8))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    receive(webSocket, true, bytes.toByteArray())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code ?: 0
                    val corrected = code == 403 && EdgeClockSkew.adjustFromServerDate(response?.header("Date"))
                    val error = if (code != 0 && !opened.get()) {
                        EdgeHandshakeException(code, corrected)
                    } else if (code != 0) {
                        edgeHttpFailure(code)
                    } else {
                        edgeFailure(SpeechErrorCode.NETWORK, "Edge 语音服务连接中断，请检查网络后重试")
                    }
                    if (error is SpeechFailure) failureRef.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                    frames.close(error)
                    response?.close()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    frames.close()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    frames.close()
                }
            })
    }

    private fun receive(socket: WebSocket, binary: Boolean, bytes: ByteArray) {
        try {
            val frame = EdgeSpeechProtocol.parseFrame(bytes, binary)
            if (frame is EdgeFrame.Audio) {
                // Account for queued audio as well as the final aggregate cap.
                if (frames.trySend(frame).isFailure) throw edgeFailure(
                    SpeechErrorCode.BACKPRESSURE,
                    AppStrings.get(R.string.voice_i18n_socket_receive_backpressure, "语音数据处理不及时，请重试"),
                )
            } else if (frames.trySend(frame).isFailure) {
                throw edgeFailure(
                    SpeechErrorCode.BACKPRESSURE,
                    AppStrings.get(R.string.voice_i18n_socket_receive_backpressure, "语音数据处理不及时，请重试"),
                )
            }
        } catch (error: Exception) {
            val speechError = when (error) {
                is SpeechFailure -> error
                is EdgeProtocolException -> {
                    if (error.diagnostic != null) AndroidAgentLogger.warn("Eta Edge frame rejected: ${error.diagnostic}")
                    edgeProtocolFailure(error)
                }
                else -> edgeFailure(SpeechErrorCode.PROTOCOL, "Edge 语音服务返回了无法处理的数据")
            }
            failureRef.compareAndSet(null, speechError)
            frames.close(speechError)
            socket.cancel()
        }
    }

    suspend fun awaitOpen() {
        ready.await()
    }

    fun send(message: String) {
        if (!webSocket.send(message) || webSocket.queueSize() > 256 * 1024) {
            throw edgeFailure(
                SpeechErrorCode.BACKPRESSURE,
                AppStrings.get(R.string.voice_i18n_socket_send_backpressure, "网络上传不及时，请检查网络后重试"),
            )
        }
    }

    override fun close() {
        webSocket.cancel()
        ready.cancel()
        frames.cancel()
    }
}

private suspend fun decodeEdgeMp3(mp3: ByteArray, onAudio: (ByteArray) -> Unit) {
    val codec = MediaCodec.createDecoderByType("audio/mpeg")
    val inputFormat = MediaFormat.createAudioFormat("audio/mpeg", EDGE_SAMPLE_RATE, EDGE_CHANNEL_COUNT)
    val info = MediaCodec.BufferInfo()
    var inputEos = false
    var outputEos = false
    var inputOffset = 0
    var outputBytes = 0L
    var outputFormat = inputFormat
    try {
        codec.configure(inputFormat, null, null, 0)
        codec.start()
        while (!inputEos || !outputEos) {
            coroutineContext.ensureActive()
            if (!inputEos) {
                val inputIndex = codec.dequeueInputBuffer(CODEC_POLL_MS)
                if (inputIndex >= 0) {
                    val buffer = codec.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException("Missing decoder input buffer")
                    val frameLength = EdgeSpeechProtocol.mp3FrameLength(mp3, inputOffset)
                    if (frameLength == 0 || frameLength > buffer.capacity()) {
                        throw edgeFailure(
                            SpeechErrorCode.AUDIO,
                            AppStrings.get(R.string.voice_i18n_audio_format_or_length_invalid, "语音音频格式或长度无效"),
                        )
                    }
                    buffer.clear()
                    buffer.put(mp3, inputOffset, frameLength)
                    inputOffset += frameLength
                    val endOfStream = inputOffset == mp3.size
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        frameLength,
                        0,
                        if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                    )
                    if (endOfStream) inputEos = true
                }
            }

            when (val outputIndex = codec.dequeueOutputBuffer(info, CODEC_POLL_MS)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    outputFormat = codec.outputFormat
                    validateEdgeOutputFormat(outputFormat)
                }
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> if (outputIndex >= 0) {
                    try {
                        val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            validateEdgeOutputFormat(outputFormat)
                            if (info.size % 2 != 0 || outputBytes + info.size > MAX_EDGE_PCM_BYTES) {
                                throw edgeFailure(
                                    SpeechErrorCode.AUDIO,
                                    AppStrings.get(R.string.voice_i18n_audio_format_or_length_invalid, "语音音频格式或长度无效"),
                                )
                            }
                            val buffer = codec.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("Missing decoder output buffer")
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = ByteArray(info.size)
                            buffer.get(pcm)
                            onAudio(pcm)
                            outputBytes += info.size
                                }
                        if (endOfStream) outputEos = true
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
        }
        if (outputBytes == 0L) throw edgeFailure(SpeechErrorCode.NO_SPEECH, "Edge 没有返回可播放的语音数据")
    } catch (error: CancellationException) {
        throw error
    } catch (error: SpeechFailure) {
        throw error
    } catch (error: Exception) {
        AndroidAgentLogger.warn("Eta Edge decode failed: type=${error.javaClass.simpleName}")
        throw edgeFailure(SpeechErrorCode.AUDIO, "Edge 音频解码失败，请重试")
    } finally {
        try { codec.stop() } catch (_: Exception) { }
        codec.release()
    }
}

private fun validateEdgeOutputFormat(format: MediaFormat) {
    val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        format.getInteger(MediaFormat.KEY_PCM_ENCODING)
    } else {
        AudioFormat.ENCODING_PCM_16BIT
    }
    if (sampleRate != EDGE_SAMPLE_RATE || channels != EDGE_CHANNEL_COUNT || encoding != AudioFormat.ENCODING_PCM_16BIT) {
        throw edgeFailure(
            SpeechErrorCode.AUDIO,
            AppStrings.get(R.string.voice_i18n_audio_format_or_length_invalid, "语音音频格式或长度无效"),
        )
    }
}

private fun edgeProtocolFailure(error: EdgeProtocolException): SpeechFailure = when (error.kind) {
    EdgeProtocolException.Kind.NO_AUDIO -> edgeFailure(SpeechErrorCode.NO_SPEECH, "Edge 没有返回语音数据，请检查文字或音色")
    EdgeProtocolException.Kind.INCOMPLETE -> edgeFailure(
        SpeechErrorCode.PROTOCOL,
        AppStrings.get(R.string.voice_i18n_audio_incomplete, "语音音频不完整，请重试"),
    )
    EdgeProtocolException.Kind.LIMIT -> edgeFailure(SpeechErrorCode.PROTOCOL, "Edge 语音音频过大，请缩短朗读内容")
    EdgeProtocolException.Kind.MALFORMED -> edgeFailure(SpeechErrorCode.PROTOCOL, "Edge 语音服务返回了无效协议帧")
}

private fun edgeHttpFailure(code: Int): SpeechFailure {
    val errorCode = when (code) {
        401, 403 -> SpeechErrorCode.AUTHENTICATION
        429 -> SpeechErrorCode.RATE_LIMITED
        in 500..599 -> SpeechErrorCode.SERVER
        else -> SpeechErrorCode.NETWORK
    }
    return edgeFailure(errorCode, "Edge 语音服务请求失败（HTTP $code），请稍后重试")
}

private fun edgeFailure(code: SpeechErrorCode, fallback: String): SpeechFailure =
    SpeechFailure(code, fallback)
