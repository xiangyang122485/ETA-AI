package io.github.mangi.eta.agent.voice.tts

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import io.github.mangi.eta.data.model.QwenSpeechConfig
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.PluginTtsProvider
import io.github.mangi.eta.plugin.PluginTtsProviderContribution
import io.github.mangi.eta.plugin.PluginTtsRequest
import io.github.mangi.eta.plugin.PluginTtsSession
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.voice.audio.SpeechAudioLease
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechPlaybackTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val outputs = mutableListOf<FakeOutput>()
    private var canceled = 0
    private val playback = SpeechPlaybackController(context, scope,
        streamSynthesize = null,
        synthesize = { _, _, _, audio ->
            try { audio(byteArrayOf(1, 2)); awaitCancellation() }
            finally { canceled++ }
        },
        createOutput = { FakeOutput().also(outputs::add) },
    )
    @After fun close() { playback.stop(); scope.cancel() }

    private fun start(id: String) {
        playback.speak(id, "回答正文", SpeechSettings(tts = TtsProvider.QWEN), SpeechCredentials(qwenTts = "test-key"))
        val deadline = System.nanoTime() + 3_000_000_000
        while (playback.state.value.loading && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        assertNull(playback.state.value.error)
        assertFalse(playback.state.value.loading)
        assertEquals(id, playback.state.value.messageId)
    }

    @Test fun newPlaybackCancelsOldSynthesisAndClosesItsPlayer() {
        start("old")
        start("new")
        assertEquals(1, canceled)
        assertTrue(outputs.first().closed)
        assertFalse(outputs.last().closed)
        playback.stop()
        assertEquals(2, canceled)
        assertTrue(outputs.last().closed)
        assertNull(playback.state.value.messageId)
    }

    @Test fun microphoneLeaseInterruptsPlayback() {
        start("answer")
        val microphone = SpeechAudioLease(context) {}
        try {
            microphone.acquire(playback = false)
            assertTrue(outputs.single().closed)
            assertEquals(1, canceled)
            assertNull(playback.state.value.messageId)
        } finally { microphone.close() }
    }

    @Test fun microphoneWinsWhileOldPlaybackIsStillPreparing() {
        playback.speak("preparing", "尚未合成的回答", SpeechSettings(tts = TtsProvider.QWEN), SpeechCredentials(qwenTts = "test-key"))
        val microphone = SpeechAudioLease(context) {}
        try {
            microphone.acquire(playback = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(playback.state.value.messageId)
            assertTrue(outputs.all { it.closed })
        } finally { microphone.close() }
    }

    @Test fun ownerCancellationClosesAudioWithoutExplicitStop() {
        start("answer")
        scope.cancel()
        // 播放端在 IO 线程，取消后需等它退出再回到主线程收尾。
        val deadline = System.nanoTime() + 3_000_000_000
        while (!outputs.single().closed && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        assertTrue(outputs.single().closed)
        assertNull(playback.state.value.messageId)
    }

    @Test fun unpluggingHeadphonesStopsSynthesisAndPlayback() {
        start("answer")
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(outputs.single().closed)
        assertNull(playback.state.value.messageId)
    }

    @Test fun successfulSynthesisFinishesInputBeforeWaitingForPlayback() {
        val output = FakeOutput()
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = null,
            synthesize = { _, _, _, audio -> audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            controller.speak("short", "简短回答", SpeechSettings(tts = TtsProvider.QWEN), SpeechCredentials(qwenTts = "test-key"))
            val deadline = System.nanoTime() + 3_000_000_000
            while (!output.closed && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertTrue(output.finished)
            assertTrue(output.closed)
            assertNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun synthesisIsNotPacedByPlaybackAndPrefetchesBoundedChunks() {
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val synthesized = java.util.concurrent.atomic.AtomicInteger()
        val output = object : SpeechAudioOutput {
            @Volatile var finished = false
            @Volatile var closed = false
            override fun write(bytes: ByteArray) { writing.countDown(); release.await() }
            override fun finish() { finished = true }
            override fun drained() = true
            override fun close() { closed = true }
        }
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = null,
            synthesize = { _, _, _, audio -> synthesized.incrementAndGet(); audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            val text = "很长的回答。".repeat(250)
            val chunkCount = SpeechText.chunks(SpeechText.readable(text)).size
            assertTrue(chunkCount > 2)
            controller.speak("long", text, SpeechSettings(tts = TtsProvider.QWEN), SpeechCredentials(qwenTts = "test-key"))
            idleUntil { writing.count == 0L && synthesized.get() >= 2 }
            assertEquals(2, synthesized.get())
            release.countDown()
            idleUntil { output.closed }
            assertEquals(chunkCount, synthesized.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { release.countDown(); controller.stop() }
    }

    @Test fun cloudPcmCanOutpacePlaybackWithoutFalseBackpressureFailure() {
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val emitted = java.util.concurrent.atomic.AtomicInteger()
        val output = object : SpeechAudioOutput {
            @Volatile var finished = false
            @Volatile var closed = false
            override fun write(bytes: ByteArray) { writing.countDown(); release.await() }
            override fun finish() { finished = true }
            override fun drained() = true
            override fun close() { closed = true }
        }
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = null,
            synthesize = { _, _, _, audio ->
                repeat(20) { audio(byteArrayOf(1, 2)); emitted.incrementAndGet() }
            },
            createOutput = { output },
        )
        try {
            controller.speak("cloud", "云端朗读", SpeechSettings(tts = TtsProvider.EDGE), SpeechCredentials())
            val deadline = System.nanoTime() + 3_000_000_000
            while (emitted.get() < 20 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(20, emitted.get())
            assertNull(controller.state.value.error)
            release.countDown()
            while (!output.closed && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { release.countDown(); controller.stop() }
    }

    private fun speakUntilClosed(
        controller: SpeechPlaybackController,
        output: FakeOutput,
        text: String,
        provider: TtsProvider = TtsProvider.QWEN,
    ) {
        controller.speak("stream", text, SpeechSettings(tts = provider),
            SpeechCredentials(
                qwenTts = "test-key",
                geminiTts = "test-key",
                minimaxTts = "test-key",
                mimoTts = "test-key",
                openaiTts = "test-key",
            ))
        val deadline = System.nanoTime() + 3_000_000_000
        while (!output.closed && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
    }

    @Test fun streamingSessionReceivesWholeAnswerOnce() {
        val output = FakeOutput()
        val sessions = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = { _, _, chunks, audio -> sessions += chunks; audio(byteArrayOf(1, 2)) },
            synthesize = { _, _, _, _ -> segments.incrementAndGet() },
            createOutput = { output },
        )
        try {
            val text = "很长的回答。".repeat(250)
            speakUntilClosed(controller, output, text)
            assertEquals(1, sessions.size)
            assertEquals(SpeechText.chunks(SpeechText.readable(text)), sessions.single())
            assertEquals(0, segments.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun streamingFailureBeforeAudioFallsBackToSegments() {
        val output = FakeOutput()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = { _, _, _, _ -> throw SpeechFailure(SpeechErrorCode.NETWORK, "unavailable") },
            synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            speakUntilClosed(controller, output, "第一句。第二句。")
            assertEquals(1, segments.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun streamingAuthOrConfigFailureDoesNotFallBackToSegments() {
        for (code in listOf(SpeechErrorCode.AUTHENTICATION, SpeechErrorCode.CONFIGURATION, SpeechErrorCode.RATE_LIMITED)) {
            val output = FakeOutput()
            val segments = java.util.concurrent.atomic.AtomicInteger()
            val controller = SpeechPlaybackController(context, scope,
                streamSynthesize = { _, _, _, _ -> throw SpeechFailure(code, "terminal-$code") },
                synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
                createOutput = { output },
            )
            try {
                speakUntilClosed(controller, output, "第一句。第二句。")
                assertEquals(0, segments.get())
                assertEquals("terminal-$code", controller.state.value.error)
                assertFalse(output.finished)
            } finally { controller.stop() }
        }
    }

    @Test fun streamingFailureAfterAudioReportsErrorWithoutRestarting() {
        val output = FakeOutput()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = { _, _, _, audio ->
                audio(byteArrayOf(1, 2))
                throw SpeechFailure(SpeechErrorCode.NETWORK, "dropped")
            },
            synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            speakUntilClosed(controller, output, "第一句。第二句。")
            assertEquals(0, segments.get())
            assertEquals("dropped", controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun pluginOpenFailureFallsBackOnceAndRecordsCrash() = kotlinx.coroutines.runBlocking {
        val expectedFailure = IllegalStateException("open failed")
        val host = ttsHost(PluginTtsProvider { throw expectedFailure })
        val nativeTexts = mutableListOf<String>()
        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> emit("first"); emit("second") },
            nativeFallback = { nativeTexts += it },
            createOutput = { error("Open failure must not start a PCM output") },
            host = host,
        )
        assertEquals(listOf("first", "second"), nativeTexts)
        assertEquals(1, host.status().single().crashCount)
    }

    @Test fun pluginSynthesisFailureBeforePcmSwitchesTheSameTextProducerToNative() = kotlinx.coroutines.runBlocking {
        assertPluginFallbackPreservesTextOrder(failOnFirstChunk = true)
    }

    @Test fun silentPluginChunkSwitchesTheSameTextProducerToNativeInOrder() = kotlinx.coroutines.runBlocking {
        assertPluginFallbackPreservesTextOrder(failOnFirstChunk = false)
    }

    private suspend fun assertPluginFallbackPreservesTextOrder(failOnFirstChunk: Boolean) {
        val pluginTexts = mutableListOf<String>()
        val nativeTexts = mutableListOf<String>()
        var closeCount = 0
        var producerCalls = 0
        val output = RecordingOutput()
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                    pluginTexts += request.text
                    if (failOnFirstChunk && request.text == "first") {
                        throw IllegalStateException("synthesis failed before PCM")
                    }
                }

                override fun close() { closeCount++ }
            }
        })
        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> producerCalls++; emit("first"); emit("second") },
            nativeFallback = {
                assertTrue(output.closed)
                assertEquals(1, closeCount)
                nativeTexts += it
            },
            createOutput = { output },
            host = host,
        )
        assertEquals(1, producerCalls)
        assertEquals(if (failOnFirstChunk) listOf("first") else listOf("first", "second"), pluginTexts)
        assertEquals(listOf("first", "second"), nativeTexts)
        assertTrue(output.writes.isEmpty())
        assertFalse(output.finished)
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertEquals(1, host.status().single().crashCount)
    }

    @Test fun audioOutputFailureIsNotAttributedToThePlugin() = kotlinx.coroutines.runBlocking {
        val expectedFailure = IllegalStateException("audio output failed")
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) = onPcm24KhzMonoS16Le(byteArrayOf(1, 2))
                override fun close() = Unit
            }
        })
        val output = object : SpeechAudioOutput {
            override fun write(bytes: ByteArray) { throw expectedFailure }
            override fun finish() = Unit
            override fun drained() = true
            override fun close() = Unit
        }

        val failure = runCatching {
            PluginTtsPlayback.speak(
                settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                produceText = { emit -> emit("output failure") },
                nativeFallback = null,
                createOutput = { output },
                host = host,
            )
        }.exceptionOrNull()

        assertEquals(expectedFailure.message, failure?.message)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test fun swallowedAudioWriteFailureStillFailsPlaybackWithoutFallbackOrCrash() = kotlinx.coroutines.runBlocking {
        val expectedFailure = IllegalStateException("audio output failed after accepting bytes")
        var writeCalls = 0
        var closeCalls = 0
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                    repeat(2) { runCatching { onPcm24KhzMonoS16Le(byteArrayOf(1, 2)) } }
                }

                override fun close() { closeCalls++ }
            }
        })
        val output = object : SpeechAudioOutput {
            override fun write(bytes: ByteArray) { writeCalls++; throw expectedFailure }
            override fun finish() { fail("Failed output must not be finished") }
            override fun drained() = true
            override fun close() = Unit
        }
        val failure = runCatching {
            PluginTtsPlayback.speak(
                settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                produceText = { emit -> emit("audio output failure") },
                nativeFallback = { fail("Output may already have accepted PCM; do not replay") },
                createOutput = { output },
                host = host,
            )
        }.exceptionOrNull()

        assertEquals(expectedFailure::class, failure?.javaClass?.kotlin)
        assertEquals(expectedFailure.message, failure?.message)
        assertEquals(1, writeCalls)
        assertEquals(1, closeCalls)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test fun pluginSynthesisFailureAfterAnyPcmDoesNotRepeatAudioNatively() = kotlinx.coroutines.runBlocking {
        for (failInFirstChunk in listOf(true, false)) {
            val output = RecordingOutput()
            val pcm = byteArrayOf(1, 2)
            val expectedFailure = IllegalStateException("synthesis failed after PCM")
            val host = ttsHost(PluginTtsProvider {
                object : PluginTtsSession {
                    override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                        if (request.text == "first") onPcm24KhzMonoS16Le(pcm)
                        if (failInFirstChunk || request.text == "second") throw expectedFailure
                    }

                    override fun close() = Unit
                }
            }, maxCrashes = 2)
            val failure = runCatching {
                PluginTtsPlayback.speak(
                    settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                    produceText = { emit -> emit("first"); emit("second") },
                    nativeFallback = { fail("Native must not run after any plugin PCM") },
                    createOutput = { output },
                    host = host,
                )
            }.exceptionOrNull()
            assertTrue(failure is Exception)
            assertTrue(output.writes.size <= 1)
            if (output.writes.isNotEmpty()) assertArrayEquals(pcm, output.writes.single())
            assertFalse(output.finished)
            assertEquals(1, host.status().single().crashCount)
            assertTrue(host.lastCrash().orEmpty().contains("tts.fallback"))
        }
    }

    @Test fun pluginCancellationBeforePcmDoesNotFallBackOrCountAsCrash() = kotlinx.coroutines.runBlocking {
        for (cancelOnOpen in listOf(true, false)) {
            val output = RecordingOutput()
            val cancellation = kotlinx.coroutines.CancellationException("cancelled by provider")
            val host = ttsHost(PluginTtsProvider {
                if (cancelOnOpen) throw cancellation
                object : PluginTtsSession {
                    override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                        throw cancellation
                    }

                    override fun close() = Unit
                }
            })
            val failure = runCatching {
                PluginTtsPlayback.speak(
                    settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                    produceText = { emit -> emit("cancelled") },
                    nativeFallback = { fail("Cancellation must not start native TTS") },
                    createOutput = { output },
                    host = host,
                )
            }.exceptionOrNull()
            assertTrue(failure is kotlinx.coroutines.CancellationException)
            assertEquals(cancellation.message, failure?.message)
            assertEquals(!cancelOnOpen, output.closed)
            assertTrue(output.writes.isEmpty())
            assertEquals(0, host.status().single().crashCount)
        }
    }

    @Test fun pluginCapabilityRevokedBeforeLeaseRegistrationFallsBackWithoutStartingPluginPcm() = kotlinx.coroutines.runBlocking {
        val nativeTexts = mutableListOf<String>()
        val output = RecordingOutput()
        var closeCount = 0
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                    fail("Revoked TTS provider must not synthesize")
                }

                override fun close() { closeCount++ }
            }
        })
        host.status().single().let { status ->
            PluginTtsPlayback.speak(
                settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                produceText = { emit -> emit("after revoke") },
                nativeFallback = { assertTrue(output.closed); nativeTexts += it },
                createOutput = {
                    host.revokeCapabilities(status.id, setOf(PluginCapability.SERVICES))
                    output
                },
                host = host,
            )
        }
        assertEquals(listOf("after revoke"), nativeTexts)
        assertEquals(1, closeCount)
        assertTrue(output.writes.isEmpty())
        assertEquals(0, host.status().single().crashCount)
    }

    @Test fun preferredPluginTtsKeySelectsMatchingProvider() = kotlinx.coroutines.runBlocking {
        val output = RecordingOutput()
        val nativeTexts = mutableListOf<String>()
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                    onPcm24KhzMonoS16Le(byteArrayOf(1, 2))
                }

                override fun close() = Unit
            }
        })
        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> emit("selected plugin") },
            nativeFallback = { nativeTexts += it },
            createOutput = { output },
            host = host,
            preferredKey = "tts.fallback/fixture.tts",
        )
        assertTrue("selected plugin should write audio", output.writes.isNotEmpty())
        assertTrue("matching plugin should not fall back", nativeTexts.isEmpty())
        assertTrue(output.finished)
    }

    @Test fun preferredPluginTtsKeyMismatchFallsBackToNative() = kotlinx.coroutines.runBlocking {
        val output = RecordingOutput()
        val nativeTexts = mutableListOf<String>()
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit) {
                    fail("unselected plugin must not synthesize")
                }

                override fun close() = Unit
            }
        })
        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> emit("fallback text") },
            nativeFallback = { nativeTexts += it },
            createOutput = { output },
            host = host,
            preferredKey = "other.plugin/not-selected",
        )
        assertEquals(listOf("fallback text"), nativeTexts)
        assertTrue(output.writes.isEmpty())
    }

    private fun ttsHost(provider: PluginTtsProvider, maxCrashes: Int = 1): PluginHost {
        val owner = "tts.fallback"
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES), requireExplicitCapabilityGrants = true)
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS fallback fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
                maxCrashes = maxCrashes,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.TTS_PROVIDERS, PluginTtsProviderContribution("fixture.tts", provider))
                }
            },
        )
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))
        host.startAll()
        return host
    }

    @Test fun pluginSystemTtsCompletesWithoutCancellingItsCaller() = kotlinx.coroutines.runBlocking {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        val owner = "tts.success"
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        val output = FakeOutput()
        val provider = object : PluginTtsProvider {
            override fun openSession(): PluginTtsSession = object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    onPcm24KhzMonoS16Le(byteArrayOf(1, 2))
                }

                override fun close() { closeCount.incrementAndGet() }
            }
        }
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS success fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.TTS_PROVIDERS, PluginTtsProviderContribution("fixture.tts", provider))
                }
            },
        )
        host.startAll()
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))

        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> emit("完成播报") },
            nativeFallback = null,
            createOutput = { output },
            host = host,
        )

        assertFalse(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isCancelled ?: true)
        assertTrue(output.finished)
        assertTrue(output.closed)
        assertEquals(1, closeCount.get())
    }

    @Test fun pluginSystemTtsUsesGrantedProviderAndHostDisableCancelsLateAudio() {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        val owner = "tts.plugin"
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val callbackDone = java.util.concurrent.CountDownLatch(1)
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        val audioOutput = FakeOutput()
        val callbackFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val provider = object : PluginTtsProvider {
            override fun openSession(): PluginTtsSession = object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    entered.countDown()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        release.await()
                        try {
                            callbackFailure.set(runCatching { onPcm24KhzMonoS16Le(byteArrayOf(1, 2)) }.exceptionOrNull())
                        } finally {
                            callbackDone.countDown()
                        }
                    }
                }

                override fun close() { closeCount.incrementAndGet() }
            }
        }
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS provider fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.TTS_PROVIDERS, PluginTtsProviderContribution("fixture.tts", provider))
                }
            },
        )
        host.startAll()
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))
        val controller = SpeechPlaybackController(
            context = context,
            scope = scope,
            createOutput = { audioOutput },
            pluginHost = { host },
        )
        try {
            controller.speak("plugin-tts", "测试 provider 播报", SpeechSettings(tts = TtsProvider.SYSTEM), SpeechCredentials())
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (entered.count > 0 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertEquals(0L, entered.count)
            host.disable(owner)
            assertEquals(1, closeCount.get())
            release.countDown()
            assertTrue(callbackDone.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(callbackFailure.get() is io.github.mangi.eta.agent.runtime.AgentRunCancelledException)
            assertTrue(audioOutput.closed)
        } finally {
            release.countDown()
            controller.stop()
        }
    }

    @Test fun pluginSystemTtsSafeModeClosesSessionRejectsLatePcmAndFallsBackNatively() = kotlinx.coroutines.runBlocking {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        val owner = "tts.safe-mode"
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val callbackDone = java.util.concurrent.CountDownLatch(1)
        val synthesizeCount = java.util.concurrent.atomic.AtomicInteger()
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        val output = RecordingOutput()
        val provider = object : PluginTtsProvider {
            override fun openSession(): PluginTtsSession = object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    synthesizeCount.incrementAndGet()
                    entered.countDown()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        release.await()
                        try { onPcm24KhzMonoS16Le(byteArrayOf(3, 4)) }
                        finally { callbackDone.countDown() }
                    }
                }

                override fun close() { closeCount.incrementAndGet() }
            }
        }
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS safe mode fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.TTS_PROVIDERS, PluginTtsProviderContribution("fixture.tts", provider))
                }
            },
        )
        host.startAll()
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))
        val pluginPlaybackScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        val pluginPlayback = pluginPlaybackScope.async {
            PluginTtsPlayback.speak(
                settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                produceText = { emit -> emit("safe mode playback") },
                nativeFallback = { fail("An in-flight playback must not switch to native") },
                createOutput = { output },
                host = host,
            )
        }

        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            host.setSafeMode(true)
            assertTrue(output.closed)
            assertEquals(1, closeCount.get())
            release.countDown()
            assertTrue(callbackDone.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(runCatching { pluginPlayback.await() }.isFailure)
            assertTrue(output.writes.isEmpty())

            val fallbackTexts = mutableListOf<String>()
            PluginTtsPlayback.speak(
                settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                produceText = { emit -> emit("native fallback") },
                nativeFallback = { fallbackTexts += it },
                createOutput = { error("Safe mode fallback must not open plugin audio output") },
                host = host,
            )
            assertEquals(listOf("native fallback"), fallbackTexts)
            assertEquals(1, synthesizeCount.get())
        } finally {
            release.countDown()
            pluginPlayback.cancel()
            pluginPlaybackScope.cancel()
        }
    }

    @Test fun pluginTtsFailureIsAttributedToOwnerWithoutBreakingCloudPlayback() {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        val owner = "tts.crash"
        val expectedFailure = IllegalStateException("provider failed")
        val provider = object : PluginTtsProvider {
            override fun openSession(): PluginTtsSession = object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    throw expectedFailure
                }

                override fun close() {}
            }
        }
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS crash fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.TTS_PROVIDERS, PluginTtsProviderContribution("fixture.tts", provider))
                }
            },
        )
        host.startAll()
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))

        val failure = runCatching {
            kotlinx.coroutines.runBlocking {
                PluginTtsPlayback.speak(
                    settings = SpeechSettings(tts = TtsProvider.SYSTEM),
                    produceText = { emit -> emit("failing plugin playback") },
                    nativeFallback = null,
                    createOutput = { RecordingOutput() },
                    host = host,
                )
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(expectedFailure.message, failure?.message)
        assertEquals(1, host.status().single().crashCount)
        assertTrue(host.lastCrash().orEmpty().contains(owner))

        val output = RecordingOutput()
        val wroteAudio = java.util.concurrent.CountDownLatch(1)
        val cloudPlayback = SpeechPlaybackController(
            context = context,
            scope = scope,
            streamSynthesize = null,
            synthesize = { _, _, _, audio -> audio(byteArrayOf(5, 6)) },
            createOutput = { output.also { it.onWrite = { wroteAudio.countDown() } } },
        )
        try {
            cloudPlayback.speak("cloud-after-plugin-failure", "云端播放继续", SpeechSettings(tts = TtsProvider.QWEN), SpeechCredentials(qwenTts = "test-key"))
            idleUntil { wroteAudio.count == 0L }
            assertEquals(0L, wroteAudio.count)
            assertTrue(output.writes.isNotEmpty())
            assertNull(cloudPlayback.state.value.error)
        } finally { cloudPlayback.stop() }
    }

    @Test fun systemTtsUsesLargeChunksInsteadOfRecreatingEnginePerSegment() {
        val segments = java.util.concurrent.CopyOnWriteArrayList<String>()
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = null,
            synthesize = { _, _, _, _ -> fail("System TTS must not use cloud synthesis") },
            nativeSynthesize = { _, text -> segments += text },
            createOutput = { error("System TTS must not create a PCM output") },
        )
        try {
            val text = "系统朗读段落。".repeat(300)
            controller.speak("system", text, SpeechSettings(tts = TtsProvider.SYSTEM), SpeechCredentials())
            val deadline = System.nanoTime() + 3_000_000_000
            while ((controller.state.value.loading || segments.isEmpty()) && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(SpeechText.chunks(text, 4_000), segments)
            assertTrue(segments.size < SpeechText.chunks(text).size)
            assertNull(controller.state.value.error)
            assertNull(controller.state.value.messageId)
        } finally { controller.stop() }
    }

    @Test fun httpProvidersUseOrderedSegmentsWithoutAttemptingWebSocketSessions() {
        for (provider in listOf(TtsProvider.GEMINI, TtsProvider.MINIMAX, TtsProvider.MIMO, TtsProvider.OPENAI_COMPATIBLE)) {
            val output = FakeOutput()
            val segments = java.util.concurrent.CopyOnWriteArrayList<String>()
            val controller = SpeechPlaybackController(context, scope,
                streamSynthesize = { _, _, _, _ -> fail("HTTP providers must not start a WebSocket session") },
                synthesize = { settings, _, text, audio ->
                    assertEquals(provider, settings.tts)
                    segments += text
                    audio(byteArrayOf(1, 2))
                },
                createOutput = { output },
            )
            try {
                val text = "这是一段较长的回答。".repeat(100)
                speakUntilClosed(controller, output, text, provider)
                assertEquals(SpeechText.chunks(text), segments)
                assertTrue(output.finished)
                assertNull(controller.state.value.error)
            } finally { controller.stop() }
        }
    }

    @Test fun customQwenNonRealtimeModelUsesSegmentedHttpWithoutWebSocketSession() {
        val output = FakeOutput()
        val segments = java.util.concurrent.CopyOnWriteArrayList<String>()
        val controller = SpeechPlaybackController(
            context,
            scope,
            streamSynthesize = { _, _, _, _ -> fail("Custom non-realtime Qwen model must not start a WebSocket session") },
            synthesize = { settings, _, text, audio ->
                assertEquals("qwen4-tts-flash", settings.qwenTts.model)
                segments += text
                audio(byteArrayOf(1, 2))
            },
            createOutput = { output },
        )
        try {
            controller.speak(
                "custom-qwen",
                "你好世界。",
                SpeechSettings(tts = TtsProvider.QWEN, qwenTts = QwenSpeechConfig(model = "qwen4-tts-flash")),
                SpeechCredentials(qwenTts = "test-key"),
            )
            val deadline = System.nanoTime() + 3_000_000_000
            while (!output.closed && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(listOf("你好世界。"), segments)
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally {
            controller.stop()
        }
    }

    @Test fun sessionAndSegmentSynthesisReceiveTheSameReadableBody() {
        val markdown = """
            # 操作说明

            开始前请确认权限，并查看[帮助说明](https://example.invalid/help)。
            下载地址：https://example.invalid/download?token=fixture

            | 内部项目 | 标记 |
            | --- | --- |
            | table_item | table_value |

            ```kotlin
            codeCommand()
            ```

            ![imageAlt](https://example.invalid/diagram.png)

            <div>htmlOnlyContent</div>

            完成后返回聊天。
        """.trimIndent()
        var previousText: String? = null
        for (provider in listOf(TtsProvider.QWEN, TtsProvider.MIMO)) {
            val output = FakeOutput()
            val submitted = java.util.concurrent.CopyOnWriteArrayList<String>()
            var sessions = 0
            var segments = 0
            val controller = SpeechPlaybackController(context, scope,
                streamSynthesize = { _, _, chunks, audio ->
                    sessions++
                    submitted.addAll(chunks)
                    audio(byteArrayOf(1, 2))
                },
                synthesize = { _, _, text, audio ->
                    segments++
                    submitted += text
                    audio(byteArrayOf(1, 2))
                },
                createOutput = { output },
            )
            try {
                speakUntilClosed(controller, output, markdown, provider)
                assertEquals(if (provider == TtsProvider.QWEN) 1 else 0, sessions)
                assertEquals(if (provider == TtsProvider.MIMO) 1 else 0, segments)
                val spoken = submitted.joinToString("\n")
                for (text in listOf(
                    "操作说明", "开始前请确认权限", "帮助说明", "完成后返回聊天",
                )) {
                    assertTrue(spoken.contains(text))
                }
                for (text in listOf(
                    "https://", "example.invalid", "codeCommand",
                    "内部项目", "标记", "table_item", "table_value", "表格",
                    "imageAlt", "htmlOnlyContent", "链接见正文", "请查看正文", "图片见正文", "内容见正文",
                )) {
                    assertFalse(spoken.contains(text))
                }
                previousText?.let { assertEquals(it, spoken) }
                previousText = spoken
                assertTrue(output.finished)
                assertNull(controller.state.value.error)
            } finally { controller.stop() }
        }
    }

    @Test fun httpProviderFailureIsNotRetriedOrSentToAnotherProvider() {
        for (provider in listOf(TtsProvider.GEMINI, TtsProvider.MINIMAX, TtsProvider.MIMO, TtsProvider.OPENAI_COMPATIBLE)) {
            val output = FakeOutput()
            var attempts = 0
            val controller = SpeechPlaybackController(context, scope,
                synthesize = { settings, _, _, audio ->
                    assertEquals(provider, settings.tts)
                    attempts++
                    audio(byteArrayOf(1, 2))
                    throw SpeechFailure(SpeechErrorCode.NETWORK, "连接中断")
                },
                createOutput = { output },
            )
            try {
                speakUntilClosed(controller, output, "回答正文。".repeat(150), provider)
                assertEquals(1, attempts)
                assertEquals("连接中断", controller.state.value.error)
                assertFalse(output.finished)
            } finally { controller.stop() }
        }
    }

    @Test fun localPcmCanOutpacePlaybackWithoutFailing() {
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val emitted = java.util.concurrent.atomic.AtomicInteger()
        val output = object : SpeechAudioOutput {
            @Volatile var finished = false
            @Volatile var closed = false
            override fun write(bytes: ByteArray) { writing.countDown(); release.await() }
            override fun finish() { finished = true }
            override fun drained() = true
            override fun close() { closed = true }
        }
        val controller = SpeechPlaybackController(context, scope,
            streamSynthesize = null,
            localSynthesize = { _, _, audio, _, _ ->
                repeat(20) { audio(byteArrayOf(1, 2)); emitted.incrementAndGet() }
            },
            createOutput = { output },
        )
        try {
            controller.speak("local", "本地朗读", SpeechSettings(tts = TtsProvider.KOKORO), SpeechCredentials())
            val deadline = System.nanoTime() + 3_000_000_000
            while (emitted.get() < 20 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(20, emitted.get())
            assertNull(controller.state.value.error)
            release.countDown()
            while (!output.closed && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(20, emitted.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { release.countDown(); controller.stop() }
    }

    private class RecordingOutput : SpeechAudioOutput {
        val writes = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        @Volatile var closed = false
        @Volatile var finished = false
        @Volatile var onWrite: (() -> Unit)? = null

        override fun write(bytes: ByteArray) {
            check(!closed)
            writes += bytes.copyOf()
            onWrite?.invoke()
        }

        override fun finish() { check(!closed); finished = true }
        override fun drained() = true
        override fun close() { closed = true }
    }

    private class FakeOutput : SpeechAudioOutput {
        var closed = false
        var finished = false
        override fun write(bytes: ByteArray) { check(!closed) }
        override fun finish() { check(!closed); finished = true }
        override fun drained(): Boolean { check(finished); return true }
        override fun close() { closed = true }
    }
}
