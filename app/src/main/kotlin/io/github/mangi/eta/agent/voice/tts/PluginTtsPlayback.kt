package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginTtsProviderContribution
import io.github.mangi.eta.plugin.PluginTtsRequest
import io.github.mangi.eta.plugin.PluginTtsSession
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val MAX_PLUGIN_TTS_BYTES = 64L * 1024L * 1024L

internal object PluginTtsPlayback {
    suspend fun speak(
        settings: SpeechSettings,
        produceText: suspend (suspend (String) -> Unit) -> Unit,
        nativeFallback: (suspend (String) -> Unit)?,
        createOutput: () -> SpeechAudioOutput,
        host: PluginHost? = EtaKernel.pluginHost(),
        preferredKey: String? = null,
    ) {
        suspend fun playNativeText(text: String, unavailable: Throwable? = null) {
            val native = nativeFallback ?: throw (unavailable ?: SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统朗读不可用"))
            currentCoroutineContext().ensureActive()
            native(text)
        }

        suspend fun playNatively(unavailable: Throwable) {
            val native = nativeFallback ?: throw unavailable
            currentCoroutineContext().ensureActive()
            produceText { text ->
                playNativeText(text, unavailable)
            }
        }

        val activeHost = host
        val wantedKey = preferredKey?.trim()?.takeIf { it.isNotEmpty() }
        val binding = activeHost?.activeExtensionsWithOwner(ExtensionPoints.TTS_PROVIDERS)
            ?.firstNotNullOfOrNull { (ownerId, contribution) ->
                if (wantedKey != null && "$ownerId/${contribution.id}" != wantedKey) return@firstNotNullOfOrNull null
                val generation = activeHost.activationGeneration(ownerId) ?: return@firstNotNullOfOrNull null
                val grants = activeHost.grantedCapabilities(ownerId)
                val leaseCapability = if (PluginCapability.TTS in grants) PluginCapability.TTS else PluginCapability.SERVICES
                TtsProviderBinding(activeHost, ownerId, generation, leaseCapability, contribution).takeIf { it.isActive() }
            }
        if (binding == null) {
            playNatively(SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统朗读不可用"))
            return
        }

        var openedSession: PluginTtsSession? = null
        val providerSession = try {
            withContext(Dispatchers.IO) {
                if (!binding.isActive()) null else {
                    PluginCrashGuard.run(binding.ownerId) { binding.contribution.provider.openSession() }
                        .also { openedSession = it }
                }
            }
        } catch (failure: Throwable) {
            runCatching { openedSession?.close() }
            if (failure is CancellationException || failure is AgentRunCancelledException) throw failure
            currentCoroutineContext().ensureActive()
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("TTS provider interrupted").also { it.initCause(failure) }
            }
            val stillActive = binding.isActive()
            if (stillActive) binding.host.recordCrash(binding.ownerId, binding.generation, failure)
            if (failure !is Exception) throw failure
            playNatively(if (stillActive) failure else AgentRunCancelledException())
            return
        }
        if (providerSession == null || !binding.isActive()) {
            runCatching { providerSession?.close() }
            playNatively(AgentRunCancelledException())
            return
        }
        val output = try {
            createOutput()
        } catch (failure: Throwable) {
            runCatching { providerSession.close() }
            throw failure
        }
        val lease = PluginTtsLease(binding, providerSession, output)
        val registration = binding.host.registerOwnedResource(
            binding.ownerId,
            binding.generation,
            setOf(binding.leaseCapability),
            lease,
        )
        if (registration == null) {
            // 注册失败时宿主会关闭资源；只有注册成功后，撤销才应取消播放协程。
            playNatively(AgentRunCancelledException())
            return
        }
        lease.attachJob(currentCoroutineContext()[Job])
        lease.attachRegistration(registration)
        val audioBytes = AtomicLong()
        val pcmWriteStarted = AtomicBoolean(false)
        val outputFailure = AtomicReference<Throwable?>()
        val pendingNativeTexts = mutableListOf<String>()
        var usingNative = false
        try {
            lease.checkActive()
            val request = PluginTtsRequest(
                text = "",
                language = settings.language,
                voice = settings.systemTts.voice,
                speed = settings.systemTts.speed,
            )
            produceText { text ->
                if (usingNative) {
                    playNativeText(text)
                } else {
                    pendingNativeTexts += text
                    lease.checkActive()
                    try {
                        withContext(Dispatchers.IO) {
                            providerSession.synthesize(request.copy(text = text)) { pcm ->
                                lease.checkActive()
                                outputFailure.get()?.let { throw it }
                                val nextBytes = audioBytes.addAndGet(pcm.size.toLong())
                                if (nextBytes > MAX_PLUGIN_TTS_BYTES) {
                                    throw SpeechFailure(SpeechErrorCode.BACKPRESSURE, "插件语音输出超过 64 MiB 上限")
                                }
                                if (pcm.isNotEmpty()) {
                                    try {
                                        runInterruptible { output.write(pcm) }
                                    } catch (failure: Throwable) {
                                        outputFailure.set(failure)
                                        throw failure
                                    }
                                    pcmWriteStarted.set(true)
                                }
                                lease.checkActive()
                            }
                        }
                    } catch (failure: Throwable) {
                        if (failure is CancellationException || failure is AgentRunCancelledException) throw failure
                        currentCoroutineContext().ensureActive()
                        if (failure is InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw CancellationException("TTS provider interrupted").also { it.initCause(failure) }
                        }
                        outputFailure.get()?.let { throw it }
                        val stillActive = binding.isActive()
                        if (!stillActive) throw AgentRunCancelledException()
                        if (!pcmWriteStarted.get() && failure is Exception) {
                            lease.close(cancelJob = false)
                            binding.host.recordCrash(binding.ownerId, binding.generation, failure)
                            usingNative = true
                            val priorTexts = pendingNativeTexts.toList()
                            pendingNativeTexts.clear()
                            priorTexts.forEach { playNativeText(it, failure) }
                        } else {
                            binding.host.recordCrash(binding.ownerId, binding.generation, failure)
                            throw failure
                        }
                    }
                    outputFailure.get()?.let { throw it }
                    if (!usingNative) lease.checkActive()
                }
            }
            outputFailure.get()?.let { throw it }
            if (!usingNative && !pcmWriteStarted.get()) {
                val failure = SpeechFailure(SpeechErrorCode.AUDIO, "插件语音未输出音频")
                lease.close(cancelJob = false)
                binding.host.recordCrash(binding.ownerId, binding.generation, failure)
                usingNative = true
                val priorTexts = pendingNativeTexts.toList()
                pendingNativeTexts.clear()
                priorTexts.forEach { playNativeText(it, failure) }
            }
            if (!usingNative) {
                lease.checkActive()
                output.finish()
                withTimeout(180_000) {
                    while (!output.drained()) {
                        lease.checkActive()
                        delay(20)
                    }
                }
                lease.checkActive()
            }
        } finally {
            lease.close(cancelJob = false)
        }
    }

    private data class TtsProviderBinding(
        val host: PluginHost,
        val ownerId: String,
        val generation: Long,
        val leaseCapability: String,
        val contribution: PluginTtsProviderContribution,
    ) {
        fun isActive(): Boolean = leaseCapability in host.grantedCapabilities(ownerId) &&
            host.isActiveContribution(ownerId, generation, ExtensionPoints.TTS_PROVIDERS, contribution)
    }

    private class PluginTtsLease(
        private val binding: TtsProviderBinding,
        private val session: PluginTtsSession,
        private val output: SpeechAudioOutput,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        @Volatile private var job: Job? = null
        @Volatile private var registration: AutoCloseable? = null

        fun attachJob(value: Job?) {
            job = value
            if (closed.get()) value?.cancel(CancellationException("TTS provider was revoked"))
        }

        fun attachRegistration(value: AutoCloseable) {
            registration = value
            if (closed.get()) runCatching { value.close() }
        }

        fun checkActive() {
            if (!isActive()) {
                close()
                throw AgentRunCancelledException()
            }
        }

        private fun isActive(): Boolean = !closed.get() && binding.isActive()

        fun close(cancelJob: Boolean = true) {
            if (!closed.compareAndSet(false, true)) return
            if (cancelJob) job?.cancel(CancellationException("TTS provider was revoked"))
            job = null
            runCatching { session.close() }
            runCatching { output.close() }
            registration?.let { runCatching { it.close() } }
            registration = null
        }

        override fun close() = close(cancelJob = true)
    }
}
