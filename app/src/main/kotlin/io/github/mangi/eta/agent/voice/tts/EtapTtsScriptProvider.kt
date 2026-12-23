package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.plugin.PluginTtsProvider
import io.github.mangi.eta.plugin.PluginTtsProviderContribution
import io.github.mangi.eta.plugin.PluginTtsRequest
import io.github.mangi.eta.plugin.PluginTtsSession
import io.github.mangi.eta.plugin.EtapTtsStreamProtocol
import io.github.mangi.eta.plugin.IsolatedQuickJsRunner
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext

/** Host-owned adapter seam; the loader supplies the isolated binary-stream executor. */
internal fun interface EtapTtsStreamExecutor {
    suspend fun execute(
        ownerId: String,
        generation: Long,
        script: String,
        request: PluginTtsRequest,
        isCancelled: () -> Boolean,
        onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
    )
}

/** Factory intentionally contains no QuickJS or Android references; execution stays host-owned. */
internal object EtapTtsScriptProviderFactory {
    fun isolatedExecutor(context: Context): EtapTtsStreamExecutor = EtapTtsStreamExecutor {
            ownerId, generation, script, request, isCancelled, onPcm ->
        val arguments = JSONObject()
            .put("text", request.text)
            .put("language", request.language)
            .put("voice", request.voice)
            .put("speed", request.speed)
            .toString()
        withContext(Dispatchers.IO) {
            IsolatedQuickJsRunner.streamTts(
                context = context.applicationContext,
                ownerId = ownerId,
                generation = generation,
                script = script,
                argumentsJson = arguments,
                isCancelled = isCancelled,
            ) { _, pcm ->
                if (isCancelled()) throw CancellationException("TTS execution revoked")
                runBlocking { onPcm(pcm) }
            }
        }
    }

    fun contribution(
        id: String,
        ownerId: String,
        generation: Long,
        script: String,
        executor: EtapTtsStreamExecutor,
    ): PluginTtsProviderContribution {
        require(script.isNotBlank()) { "ETAP_TTS_SCRIPT_EMPTY" }
        return PluginTtsProviderContribution(
            id = id,
            provider = PluginTtsProvider {
                EtapTtsScriptSession(ownerId, generation, script, executor)
            },
        )
    }
}

private class EtapTtsScriptSession(
    private val ownerId: String,
    private val generation: Long,
    private val script: String,
    private val executor: EtapTtsStreamExecutor,
) : PluginTtsSession {
    private val closed = AtomicBoolean(false)
    private val activeJob = AtomicReference<Job?>()

    override suspend fun synthesize(
        request: PluginTtsRequest,
        onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
    ) {
        check(!closed.get()) { "TTS_SESSION_CLOSED" }
        val parentJob = currentCoroutineContext()[Job]
        val streamJob = SupervisorJob(parentJob)
        activeJob.set(streamJob)
        try {
            withContext(streamJob) {
                executor.execute(
                    ownerId = ownerId,
                    generation = generation,
                    script = script,
                    request = request,
                    isCancelled = { closed.get() || !streamJob.isActive },
                    onPcm24KhzMonoS16Le = { pcm ->
                        if (closed.get() || !streamJob.isActive) throw CancellationException("TTS session closed")
                        require(pcm.isNotEmpty() && pcm.size <= EtapTtsStreamProtocol.MAX_CHUNK_BYTES) {
                            "TTS_PCM_CHUNK_SIZE_INVALID"
                        }
                        onPcm24KhzMonoS16Le(pcm)
                    },
                )
            }
        } finally {
            activeJob.compareAndSet(streamJob, null)
            streamJob.cancel()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeJob.getAndSet(null)?.cancel(CancellationException("TTS session closed"))
    }
}
