package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.data.repository.speechCredentialsRequired
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.github.mangi.eta.agent.voice.audio.SpeechAudioLease
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechPcmOutput
import io.github.mangi.eta.agent.voice.audio.SpeechSegmentFade
import io.github.mangi.eta.agent.voice.audio.validateSpeechSettings
import io.github.mangi.eta.agent.voice.audio.speechFailure
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginTtsProviderContribution
import io.github.mangi.eta.plugin.PluginTtsRequest
import io.github.mangi.eta.plugin.PluginTtsSession

internal data class SpeechPlaybackState(val messageId: String? = null, val loading: Boolean = false, val error: String? = null)

private const val SYSTEM_TTS_CHUNK_LIMIT = 4_000

internal class SpeechPlaybackController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val beforePlayback: () -> Unit = {},
    private val interruptOnScreenOff: Boolean = true,
    private val afterPlayback: () -> Unit = {},
    private val synthesize: suspend (SpeechSettings, SpeechCredentials, String, (ByteArray) -> Unit) -> Unit = { config, secrets, text, onAudio ->
        synthesizeSpeech(context, config, secrets, text, onAudio)
    },
    private val nativeSynthesize: (suspend (SpeechSettings, String) -> Unit)? = { config, text ->
        speakWithSystemTts(context, config, text)
    },
    private val localSynthesize: suspend (
        SpeechSettings,
        List<String>,
        suspend (ByteArray) -> Unit,
        suspend () -> Unit,
        suspend () -> Unit,
    ) -> Unit = { config, texts, audio, beforeChunk, onChunkEnd ->
        synthesizeLocalSession(context, config, texts, audio, beforeChunk, onChunkEnd)
    },
    /** 整篇单会话流式合成；为 null 时只用逐段请求。 */
    private val streamSynthesize: (suspend (SpeechSettings, SpeechCredentials, List<String>, (ByteArray) -> Unit) -> Unit)? = ::streamSpeech,
    private val createOutput: () -> SpeechAudioOutput = ::SpeechPcmOutput,
    private val pluginHost: () -> PluginHost? = { EtaKernel.pluginHost() },
) {
    private val mutableState = MutableStateFlow(SpeechPlaybackState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var generation = 0L
    private var output: SpeechAudioOutput? = null
    private var lease: SpeechAudioLease? = null
    private var playbackActive = false
    private var liveFeed: Channel<String>? = null

    fun speak(messageId: String, text: String, settings: SpeechSettings? = null, credentials: SpeechCredentials? = null) {
        stop()
        val session = generation
        mutableState.value = SpeechPlaybackState(messageId, loading = true)
        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                lease = SpeechAudioLease(context, interruptOnScreenOff) { stop() }.also { it.acquire(playback = false) }
                val rawConfig = settings ?: SpeechSettingsRepository.settings()
                val rawSecrets = credentials ?: if (speechCredentialsRequired(rawConfig)) {
                    SpeechSettingsRepository.credentials(context)
                } else {
                    SpeechCredentials()
                }
                val (config, secrets) = SpeechSettingsRepository.resolveDeepSeekFallback(rawConfig, rawSecrets)
                validateSpeechSettings(config, secrets, synthesis = true)
                val readable = withContext(Dispatchers.Default) { SpeechText.readable(text) }
                if (readable.isBlank()) {
                    throw SpeechFailure(
                        SpeechErrorCode.NO_SPEECH,
                        AppStrings.get(R.string.voice_i18n_playback_no_readable_text, "这条消息没有可朗读的正文"),
                    )
                }
                if (readable.length > 30_000) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_playback_text_too_long, "正文过长，请选择较短的回答朗读"),
                    )
                }
                lease?.requestPlaybackFocus { beforePlayback(); playbackActive = true }
                val selectedPlugin = config.ttsPluginKey.trim()
                if (selectedPlugin.isNotEmpty()) {
                    playWithSelectedPlugin(config, secrets, selectedPlugin, readable, messageId, session)
                    if (session == generation) stop()
                    return@launch
                }
                if (config.tts == TtsProvider.SYSTEM) {
                    runSystemTts(config) { speakChunk ->
                        SpeechText.chunks(readable, SYSTEM_TTS_CHUNK_LIMIT).forEach { speakChunk(it) }
                    }
                    if (session == generation) stop()
                    return@launch
                }
                playConfiguredSpeech(config, secrets, readable, messageId, session)
                if (session == generation) stop()
            } catch (error: Exception) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (session == generation) {
                    val failure = error.speechFailure()
                    AndroidAgentLogger.warn("Eta speech playback failed: code=${failure.code} type=${error.javaClass.simpleName}")
                    stop()
                    mutableState.value = SpeechPlaybackState(error = failure.userMessage)
                }
            } finally {
                if (session == generation) stop()
            }
        }
    }

    /**
     * 合成按网络速度下载，播放按实时速度写入音轨，两者经队列解耦。若在合成回调里直接写音轨，
     * 读流会被播放节奏拖住，服务端也会长时间等待客户端读取。
     *
     * 优先把整篇放进一个流式合成会话，音频是一条连续的流，整体只在首尾淡入淡出。
     * 流式会话在出声前失败（例如账号未开通实时模型、自定义地址不支持 WebSocket）时，
     * 回落到逐段请求：最多领先播放 [PREFETCH_CHUNKS] 段，接缝处由 [SpeechSegmentFade] 淡入淡出。
     * 已经出声后再失败则直接报错，不从头重读。
     */
    /**
     * 增量播报：回答还在生成时就开始朗读已经完整的段落，生成结束调 [endLive] 收尾。
     * [feedLive] 传累积后的完整 Markdown；只有整段完成的内容会被朗读，未闭合的格式不会读错。
     */
    fun beginLive(
        messageId: String,
        settings: SpeechSettings? = null,
        credentials: SpeechCredentials? = null,
    ) {
        stop()
        val session = generation
        val feed = Channel<String>(Channel.CONFLATED)
        liveFeed = feed
        mutableState.value = SpeechPlaybackState(messageId, loading = true)
        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                lease = SpeechAudioLease(context, interruptOnScreenOff) { stop() }.also { it.acquire(playback = false) }
                val rawConfig = settings ?: SpeechSettingsRepository.settings()
                val rawSecrets = credentials ?: if (speechCredentialsRequired(rawConfig)) {
                    SpeechSettingsRepository.credentials(context)
                } else {
                    SpeechCredentials()
                }
                val (config, secrets) = SpeechSettingsRepository.resolveDeepSeekFallback(rawConfig, rawSecrets)
                validateSpeechSettings(config, secrets, synthesis = true)
                lease?.requestPlaybackFocus { beforePlayback(); playbackActive = true }
                val announce = {
                    if (session == generation) mutableState.value = SpeechPlaybackState(messageId)
                }
                val selectedPlugin = config.ttsPluginKey.trim()
                if (selectedPlugin.isNotEmpty()) {
                    var latest = ""
                    for (text in feed) latest = text
                    val readable = withContext(Dispatchers.Default) { SpeechText.readable(latest) }
                    if (readable.isBlank()) {
                        throw SpeechFailure(
                            SpeechErrorCode.NO_SPEECH,
                            AppStrings.get(R.string.voice_i18n_playback_no_readable_text, "这条消息没有可朗读的正文"),
                        )
                    }
                    if (readable.length > 30_000) {
                        throw SpeechFailure(
                            SpeechErrorCode.CONFIGURATION,
                            AppStrings.get(R.string.voice_i18n_playback_text_too_long, "正文过长，请选择较短的回答朗读"),
                        )
                    }
                    playWithSelectedPlugin(config, secrets, selectedPlugin, readable, messageId, session)
                    if (session == generation) stop()
                    return@launch
                }
                if (config.tts == TtsProvider.SYSTEM) {
                    var first = true
                    runSystemTts(config) { speakChunk ->
                        liveSegments(feed) { segment ->
                            if (first) { first = false; announce() }
                            for (chunk in SpeechText.chunks(segment, SYSTEM_TTS_CHUNK_LIMIT)) {
                                speakChunk(chunk)
                            }
                        }
                    }
                    if (session == generation) stop()
                    return@launch
                }
                val player = createOutput()
                output = player
                playLiveChunks(config, secrets, feed, player, announce)
                player.finish()
                try {
                    withTimeout(180_000) { while (!player.drained()) delay(20) }
                } catch (timeout: TimeoutCancellationException) {
                    throw SpeechFailure(SpeechErrorCode.AUDIO, "音频未能播完，输出可能已被系统中断")
                }
                if (session == generation) stop()
            } catch (error: Exception) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (session == generation) {
                    val failure = error.speechFailure()
                    AndroidAgentLogger.warn("Eta speech live failed: code=${failure.code} type=${error.javaClass.simpleName}")
                    stop()
                    mutableState.value = SpeechPlaybackState(error = failure.userMessage)
                }
            } finally {
                if (session == generation) stop()
            }
        }
    }

    /**
     * 用户显式选择的外部朗读插件：优先走插件合成；插件不可用、失败或没有产出音频时，
     * 回退到当前配置的内置播报服务（tts == SYSTEM 时直接走系统朗读，避免再次进入插件路径）。
     */
    private suspend fun playWithSelectedPlugin(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        pluginKey: String,
        readable: String,
        messageId: String,
        session: Long,
    ) {
        var fallbackStarted = false
        val fallback: suspend (String) -> Unit = { _ ->
            if (!fallbackStarted) {
                fallbackStarted = true
                if (config.tts == TtsProvider.NONE) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_tts_required, "请先在设置中配置语音播报"),
                    )
                }
                playConfiguredSpeech(config, secrets, readable, messageId, session)
            }
        }
        val announcingOutput: () -> SpeechAudioOutput = {
            val base = createOutput()
            object : SpeechAudioOutput {
                private var announced = false
                override fun write(bytes: ByteArray) {
                    if (!announced && bytes.isNotEmpty()) {
                        announced = true
                        if (session == generation) {
                            mutableState.value = SpeechPlaybackState(messageId)
                        }
                    }
                    base.write(bytes)
                }
                override fun finish() = base.finish()
                override fun drained(): Boolean = base.drained()
                override fun close() = base.close()
            }
        }
        PluginTtsPlayback.speak(
            settings = config,
            produceText = { emit ->
                SpeechText.chunks(readable, SYSTEM_TTS_CHUNK_LIMIT).forEach { emit(it) }
            },
            nativeFallback = fallback,
            createOutput = announcingOutput,
            host = pluginHost(),
            preferredKey = pluginKey,
        )
    }

    private suspend fun playConfiguredSpeech(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        readable: String,
        messageId: String,
        session: Long,
    ) {
        if (config.tts == TtsProvider.SYSTEM) {
            val native = nativeSynthesize ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统朗读不可用")
            SpeechText.chunks(readable, SYSTEM_TTS_CHUNK_LIMIT).forEach { native(config, it) }
            if (session == generation) mutableState.value = SpeechPlaybackState(messageId)
            return
        }
        validateSpeechSettings(config.copy(ttsPluginKey = ""), secrets, synthesis = true)
        val player = createOutput()
        output = player
        playChunks(config, secrets, SpeechText.chunks(readable), player) {
            scope.launch(Dispatchers.Main.immediate) {
                if (session == generation) mutableState.value = SpeechPlaybackState(messageId)
            }
        }
        player.finish()
        try {
            withTimeout(180_000) { while (!player.drained()) delay(20) }
        } catch (timeout: TimeoutCancellationException) {
            // 走到这里合成字节已全部写进音轨，等的是播放头追上。把这一起Timeout说成
            // 「语音服务响应超时」会把设备侧输出中断（蓝牙耳机掉线、通话抢占、输出面被换掉）
            // 记到服务端头上，而服务端此刻早已交完货。
            throw SpeechFailure(SpeechErrorCode.AUDIO, "音频未能播完，输出可能已被系统中断")
        }
    }

    private suspend fun playChunks(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        chunks: List<String>,
        player: SpeechAudioOutput,
        onFirstAudio: () -> Unit,
    ) = coroutineScope {
        val audio = SpeechAudioQueue()
        val ahead = Semaphore(PREFETCH_CHUNKS)
        launch {
            try {
                // 本地模型走 session 一次性加载、按段生成；逐段 synthesize 会每段重建 OfflineTts。
                val handledLocally = config.tts == TtsProvider.KOKORO || config.tts == TtsProvider.PIPER ||
                    config.tts == TtsProvider.MATCHA || config.tts == TtsProvider.LOCAL_MODEL
                if (handledLocally) {
                    localSynthesize(
                        config,
                        chunks,
                        { bytes -> audio.offerSuspend(bytes) },
                        { ahead.acquire() },
                        { audio.send(SpeechQueueItem.ChunkEnd) },
                    )
                }
                var streamed = false
                val stream = streamSynthesize
                if (!handledLocally && stream != null && supportsSpeechSession(config.tts)) {
                    try {
                        ahead.acquire()
                        stream(config, secrets, chunks) { bytes ->
                            streamed = true
                            audio.offer(bytes)
                        }
                        audio.send(SpeechQueueItem.ChunkEnd)
                        streamed = true
                    } catch (error: Exception) {
                        if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                        if (streamed) throw error
                        AndroidAgentLogger.warn("Eta speech stream unavailable, using segments: code=${error.speechFailure().code}")
                        ahead.release()
                    }
                }
                if (!handledLocally && !streamed) for (chunk in chunks) {
                    ahead.acquire()
                    synthesize(config, secrets, chunk) { bytes -> audio.offer(bytes) }
                    audio.send(SpeechQueueItem.ChunkEnd)
                }
                audio.close()
            } catch (error: Throwable) {
                // 合成超时是 CancellationException，子协程以它结束不会取消父作用域，必须经队列交给播放端。
                audio.close(error)
            }
        }
        consumeAudio(audio, player, onFirstAudio) { ahead.release() }
    }

    /** 合成与播放经队列解耦；播放端每消费一段就把预取额度还回去。 */
    private suspend fun consumeAudio(
        audio: SpeechAudioQueue,
        player: SpeechAudioOutput,
        onFirstAudio: () -> Unit,
        onChunkEnd: () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        var announced = false
        val fade = SpeechSegmentFade()
        // 音轨写满时 write 会休眠重试；可中断才能让宿主取消立即结束这里，随后关闭音轨。
        suspend fun play(bytes: ByteArray) {
            if (bytes.isNotEmpty()) runInterruptible { player.write(bytes) }
        }
        for (item in audio.items) when (item) {
            is SpeechQueueItem.Audio -> {
                audio.consumed(item.bytes.size)
                if (!announced) { announced = true; onFirstAudio() }
                play(fade.write(item.bytes))
            }
            SpeechQueueItem.ChunkEnd -> {
                play(fade.end())
                onChunkEnd()
            }
        }
    }

    /** 只保留已经整段完成的前缀：流式 Markdown 里未闭合的格式会让整段文字重写。 */
    private fun stableParagraphPrefix(text: String): String {
        val boundary = text.lastIndexOf("\n\n")
        return if (boundary <= 0) "" else text.substring(0, boundary + 2)
    }

    private suspend fun playLiveChunks(
        config: SpeechSettings,
        secrets: SpeechCredentials,
        feed: Channel<String>,
        player: SpeechAudioOutput,
        onFirstAudio: () -> Unit,
    ) = coroutineScope {
        val audio = SpeechAudioQueue()
        launch {
            try {
                // 增量只走逐段请求：整篇流式会话需要先知道全文，本地模型逐段重建引擎代价太高。
                liveSegments(feed) { segment ->
                    synthesize(config, secrets, segment) { audio.offer(it) }
                    audio.send(SpeechQueueItem.ChunkEnd)
                }
                audio.close()
            } catch (error: Throwable) {
                audio.close(error)
            }
        }
        consumeAudio(audio, player, onFirstAudio)
    }

    /**
     * 按完成段落切分后交给 [onSegment]：未闭合的段落不读，避免读取半截格式标记。
     * 结束（频道关闭）时把最后一段也交出去。
     */
    private suspend fun liveSegments(feed: Channel<String>, onSegment: suspend (String) -> Unit) {
        var emitted = 0
        var stableLength = 0
        var latest = ""
        suspend fun emit(markdown: String, final: Boolean) {
            latest = markdown
            val stable = if (final) markdown else stableParagraphPrefix(markdown)
            if (stable.length <= stableLength) return
            stableLength = stable.length
            val readableText = withContext(Dispatchers.Default) { SpeechText.readable(stable) }
            val end = if (final) {
                readableText.length
            } else {
                val boundary = readableText.indexOfLast { it in "。！？.!?；;\n" }
                if (boundary < 0) 0 else boundary + 1
            }
            if (end <= emitted) return
            val segment = readableText.substring(emitted, end).trim()
            emitted = end
            if (segment.isNotEmpty()) onSegment(segment)
        }
        for (text in feed) emit(text, final = false)
        emit(latest, final = true)
    }

    private suspend fun runSystemTts(
        settings: SpeechSettings,
        produceText: suspend (suspend (String) -> Unit) -> Unit,
    ) {
        val nativeFallback: suspend (String) -> Unit = { text ->
            val native = nativeSynthesize ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统朗读不可用")
            native(settings, text)
        }
        PluginTtsPlayback.speak(
            settings = settings,
            produceText = produceText,
            nativeFallback = nativeFallback,
            createOutput = createOutput,
            host = pluginHost(),
        )
    }

    fun feedLive(text: String) {
        liveFeed?.trySend(text)
    }

    fun endLive() {
        liveFeed?.close()
        liveFeed = null
    }


    fun stop() {
        generation++
        liveFeed?.close(); liveFeed = null
        output?.close(); output = null
        job?.cancel(); job = null
        lease?.close(); lease = null
        if (playbackActive) afterPlayback()
        playbackActive = false
        mutableState.value = SpeechPlaybackState()
    }
}

private sealed interface SpeechQueueItem {
    class Audio(val bytes: ByteArray) : SpeechQueueItem
    data object ChunkEnd : SpeechQueueItem
}

/** 合成端写入、播放端读取的音频队列；字节上限防止网络比播放快太多时内存失控。 */
private class SpeechAudioQueue {
    val items = Channel<SpeechQueueItem>(Channel.UNLIMITED)
    private val queuedBytes = AtomicLong()

    fun offer(bytes: ByteArray) {
        reserve(bytes.size)
        if (items.trySend(SpeechQueueItem.Audio(bytes)).isFailure) {
            queuedBytes.addAndGet(-bytes.size.toLong())
            throw backpressure()
        }
    }

    suspend fun offerSuspend(bytes: ByteArray) {
        reserve(bytes.size)
        try {
            items.send(SpeechQueueItem.Audio(bytes))
        } catch (error: Throwable) {
            queuedBytes.addAndGet(-bytes.size.toLong())
            throw error
        }
    }

    suspend fun send(item: SpeechQueueItem) = items.send(item)

    fun consumed(bytes: Int) {
        queuedBytes.addAndGet(-bytes.toLong())
    }

    fun close(error: Throwable? = null) = items.close(error)

    private fun reserve(bytes: Int) {
        if (queuedBytes.addAndGet(bytes.toLong()) > MAX_QUEUED_AUDIO_BYTES) {
            queuedBytes.addAndGet(-bytes.toLong())
            throw backpressure()
        }
    }

    private fun backpressure() = SpeechFailure(
        SpeechErrorCode.BACKPRESSURE,
        AppStrings.get(R.string.voice_i18n_socket_receive_backpressure, "语音数据处理不及时，请重试"),
    )
}

private const val PREFETCH_CHUNKS = 2
private const val MAX_QUEUED_AUDIO_BYTES = 64L * 1024L * 1024L

internal interface SpeechAudioOutput : Closeable {
    fun write(bytes: ByteArray)
    fun finish()
    fun drained(): Boolean
}
