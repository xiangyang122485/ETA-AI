package io.github.mangi.eta.plugin

import android.app.Service
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.kernel.EtaHostRpc
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import com.whl.quickjs.android.QuickJSLoader
import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.JSObject
import com.whl.quickjs.wrapper.QuickJSContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

internal object IsolatedQuickJsProtocol {
    const val EXECUTE = 1
    const val CANCEL = 2
    const val RESULT = 3
    const val ACK = 4
    const val TTS_OPEN = 5
    const val TTS_CHUNK = 6
    const val TTS_ACK = 7
    const val TTS_COMPLETE = 8
    const val TTS_ERROR = 9
    const val TTS_CANCEL = 10
    const val HOST_CALL = 11
    const val HOST_CALL_RESULT = 12
    const val STREAM_TOKEN = "stream_token"
    const val STREAM_OWNER = "stream_owner"
    const val STREAM_GENERATION = "stream_generation"
    const val STREAM_SEQUENCE = "stream_sequence"
    const val PCM_BYTES = "pcm_bytes"
    const val SCRIPT = "script"
    const val ARGUMENTS = "arguments"
    const val RESULT_JSON = "result_json"
    const val ERROR = "error"
    const val HOST_RPC_ENABLED = "host_rpc_enabled"
    const val HOST_CALL_ID = "host_call_id"
    const val HOST_CALL_METHOD = "host_call_method"
    const val HOST_CALL_PAYLOAD = "host_call_payload"
    const val HOST_CALL_RESULT_JSON = "host_call_result_json"
    const val MAX_SCRIPT_BYTES = 512 * 1024
    const val MAX_ARGUMENT_BYTES = 512 * 1024
    const val MAX_RESULT_BYTES = 512 * 1024
    const val MAX_REQUEST_BYTES = 512 * 1024
    const val HEAP_LIMIT_BYTES = 32 * 1024 * 1024
    const val STACK_LIMIT_BYTES = 256 * 1024
    const val EXECUTION_LIMIT_MS = 15_000L
    const val PROCESS_RETIRE_MS = 1_000L
    const val TTS_ACK_TIMEOUT_MS = 15_000L
    const val HOST_CALL_TIMEOUT_MS = 15_000L
    const val MAX_HOST_CALLS_PER_EXECUTION = 32
    const val MAX_HOST_CALL_PAYLOAD_BYTES = 256 * 1024
    const val MAX_HOST_CALL_RESULT_BYTES = 512 * 1024

    fun validateRequest(script: String, arguments: String): String? = when {
        script.toByteArray(Charsets.UTF_8).size > MAX_SCRIPT_BYTES -> "SCRIPT_TOO_LARGE"
        arguments.toByteArray(Charsets.UTF_8).size > MAX_ARGUMENT_BYTES -> "ARGUMENTS_TOO_LARGE"
        script.toByteArray(Charsets.UTF_8).size + arguments.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES -> "REQUEST_TOO_LARGE"
        runCatching { JSONObject(arguments) }.isFailure -> "ARGUMENTS_INVALID"
        else -> null
    }
}

internal class IsolatedQuickJsService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val retired = AtomicBoolean(false)
    private val requestAccepted = AtomicBoolean(false)
    private val responseSent = AtomicBoolean(false)
    private val activeTts = AtomicReference<TtsServiceStream?>()
    private val activeHostBridge = AtomicReference<HostCallBridge?>()
    private val endpoint by lazy { Messenger(IncomingHandler()) }

    private class HostCallBridge(private val replyTo: Messenger) {
        private val pending = ConcurrentHashMap<String, CountDownLatch>()
        private val responses = ConcurrentHashMap<String, Pair<String?, String?>>()
        private val callCount = AtomicInteger(0)

        fun call(method: String, payload: String): String {
            if (!METHOD_PATTERN.matches(method) || method.length > 64) {
                throw IllegalArgumentException("HOST_METHOD_INVALID")
            }
            if (payload.toByteArray(Charsets.UTF_8).size > IsolatedQuickJsProtocol.MAX_HOST_CALL_PAYLOAD_BYTES) {
                throw IllegalArgumentException("HOST_CALL_PAYLOAD_TOO_LARGE")
            }
            if (callCount.incrementAndGet() > IsolatedQuickJsProtocol.MAX_HOST_CALLS_PER_EXECUTION) {
                throw IllegalStateException("HOST_CALL_LIMIT")
            }
            val callId = UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            pending[callId] = latch
            try {
                val request = Message.obtain(null, IsolatedQuickJsProtocol.HOST_CALL)
                request.data = Bundle().apply {
                    putString(IsolatedQuickJsProtocol.HOST_CALL_ID, callId)
                    putString(IsolatedQuickJsProtocol.HOST_CALL_METHOD, method)
                    putString(IsolatedQuickJsProtocol.HOST_CALL_PAYLOAD, payload)
                }
                try {
                    replyTo.send(request)
                } catch (error: RemoteException) {
                    throw IllegalStateException("HOST_CALL_UNAVAILABLE")
                }
                if (!latch.await(IsolatedQuickJsProtocol.HOST_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("HOST_CALL_TIMEOUT")
                }
                val response = responses.remove(callId) ?: throw IllegalStateException("HOST_CALL_NO_RESPONSE")
                response.second?.let { throw IllegalStateException(it) }
                val resultJson = response.first ?: "null"
                if (resultJson.toByteArray(Charsets.UTF_8).size > IsolatedQuickJsProtocol.MAX_HOST_CALL_RESULT_BYTES) {
                    throw IllegalStateException("HOST_CALL_RESULT_TOO_LARGE")
                }
                return resultJson
            } finally {
                pending.remove(callId)
            }
        }

        fun acknowledge(message: Message) {
            val data = message.data
            val callId = data.getString(IsolatedQuickJsProtocol.HOST_CALL_ID) ?: return
            val latch = pending[callId] ?: return
            responses[callId] = data.getString(IsolatedQuickJsProtocol.HOST_CALL_RESULT_JSON) to data.getString(IsolatedQuickJsProtocol.ERROR)
            latch.countDown()
        }

        companion object {
            private val METHOD_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")
        }
    }

    private class TtsServiceStream(
        val token: String,
        val owner: String,
        val generation: Long,
        val replyTo: Messenger,
    ) {
        val sequence = AtomicLong(0)
        val pending = AtomicReference<Pair<Long, CountDownLatch>?>(null)
        val cancelled = AtomicBoolean(false)
    }

    override fun onBind(intent: Intent?): IBinder {
        check(Process.isIsolated())
        return endpoint.binder
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private inner class IncomingHandler : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            when (message.what) {
                IsolatedQuickJsProtocol.EXECUTE -> execute(message)
                IsolatedQuickJsProtocol.TTS_OPEN -> executeTts(message)
                IsolatedQuickJsProtocol.TTS_ACK -> acknowledgeTts(message)
                IsolatedQuickJsProtocol.TTS_CANCEL -> cancelTts(message)
                IsolatedQuickJsProtocol.HOST_CALL_RESULT -> activeHostBridge.get()?.acknowledge(message)
                IsolatedQuickJsProtocol.CANCEL, IsolatedQuickJsProtocol.ACK -> retireNow()
                else -> super.handleMessage(message)
            }
        }

        private fun execute(message: Message) {
            if (!requestAccepted.compareAndSet(false, true)) return retireNow()
            val replyTo = message.replyTo ?: return retireNow()
            val data = message.data
            val script = data.getString(IsolatedQuickJsProtocol.SCRIPT).orEmpty()
            val arguments = data.getString(IsolatedQuickJsProtocol.ARGUMENTS).orEmpty()
            val invalidRequest = IsolatedQuickJsProtocol.validateRequest(script, arguments)
            if (invalidRequest != null) {
                sendResult(replyTo, null, invalidRequest)
                return
            }
            val executionWatchdog = Runnable {
                sendResult(replyTo, null, "PLUGIN_EXECUTION_TIMEOUT")
            }
            mainHandler.postDelayed(executionWatchdog, IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS)
            val hostBridge = if (data.getBoolean(IsolatedQuickJsProtocol.HOST_RPC_ENABLED, false)) {
                HostCallBridge(replyTo).also { activeHostBridge.set(it) }
            } else null
            worker.execute {
                val response = runCatching { evaluate(script, arguments, hostBridge) }
                val value = response.getOrNull()
                val error = response.exceptionOrNull()?.javaClass?.simpleName ?:
                    if (value == null) "EMPTY_RESULT" else null
                val encoded = value?.takeIf { it.toByteArray(Charsets.UTF_8).size <= IsolatedQuickJsProtocol.MAX_RESULT_BYTES }
                mainHandler.post {
                    mainHandler.removeCallbacks(executionWatchdog)
                    if (hostBridge != null) activeHostBridge.compareAndSet(hostBridge, null)
                    sendResult(replyTo, encoded, if (value != null && encoded == null) "RESULT_TOO_LARGE" else error)
                }
            }
        }

        private fun executeTts(message: Message) {
            if (!requestAccepted.compareAndSet(false, true)) return retireNow()
            val replyTo = message.replyTo ?: return retireNow()
            val data = message.data
            val token = data.getString(IsolatedQuickJsProtocol.STREAM_TOKEN).orEmpty()
            val owner = data.getString(IsolatedQuickJsProtocol.STREAM_OWNER).orEmpty()
            val generation = data.getLong(IsolatedQuickJsProtocol.STREAM_GENERATION, -1L)
            val script = data.getString(IsolatedQuickJsProtocol.SCRIPT).orEmpty()
            val arguments = data.getString(IsolatedQuickJsProtocol.ARGUMENTS).orEmpty()
            val invalid = IsolatedQuickJsProtocol.validateRequest(script, arguments)
            if (token.length !in 1..128 || !owner.matches(Regex("^[a-z0-9][a-z0-9._-]{1,63}$")) || generation <= 0 || invalid != null) {
                sendTtsTerminal(replyTo, token, owner, generation, "TTS_OPEN_INVALID")
                return
            }
            val stream = TtsServiceStream(token, owner, generation, replyTo)
            if (!activeTts.compareAndSet(null, stream)) return retireNow()
            val watchdog = Runnable {
                stream.cancelled.set(true)
                stream.pending.get()?.second?.countDown()
                sendTtsTerminal(replyTo, token, owner, generation, "PLUGIN_EXECUTION_TIMEOUT")
            }
            mainHandler.postDelayed(watchdog, IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS)
            worker.execute {
                val failure = runCatching { evaluateTts(script, arguments, stream) }.exceptionOrNull()
                mainHandler.post {
                    mainHandler.removeCallbacks(watchdog)
                    val code = failure?.message ?: failure?.javaClass?.simpleName
                    sendTtsTerminal(replyTo, token, owner, generation, code)
                }
            }
        }

        private fun acknowledgeTts(message: Message) {
            val stream = activeTts.get() ?: return
            val data = message.data
            if (data.getString(IsolatedQuickJsProtocol.STREAM_TOKEN) != stream.token ||
                data.getString(IsolatedQuickJsProtocol.STREAM_OWNER) != stream.owner ||
                data.getLong(IsolatedQuickJsProtocol.STREAM_GENERATION, -1L) != stream.generation
            ) return
            val pending = stream.pending.get() ?: return
            if (data.getLong(IsolatedQuickJsProtocol.STREAM_SEQUENCE, -1L) == pending.first) pending.second.countDown()
        }

        private fun cancelTts(message: Message) {
            val stream = activeTts.get() ?: return
            val data = message.data
            if (data.getString(IsolatedQuickJsProtocol.STREAM_TOKEN) != stream.token ||
                data.getString(IsolatedQuickJsProtocol.STREAM_OWNER) != stream.owner ||
                data.getLong(IsolatedQuickJsProtocol.STREAM_GENERATION, -1L) != stream.generation
            ) return
            stream.cancelled.set(true)
            stream.pending.get()?.second?.countDown()
            retireNow()
        }

        private fun sendTtsTerminal(replyTo: Messenger, token: String, owner: String, generation: Long, error: String?) {
            val terminal = Message.obtain(null, if (error == null) IsolatedQuickJsProtocol.TTS_COMPLETE else IsolatedQuickJsProtocol.TTS_ERROR)
            terminal.data = Bundle().apply {
                putString(IsolatedQuickJsProtocol.STREAM_TOKEN, token)
                putString(IsolatedQuickJsProtocol.STREAM_OWNER, owner)
                putLong(IsolatedQuickJsProtocol.STREAM_GENERATION, generation)
                putString(IsolatedQuickJsProtocol.ERROR, error)
            }
            runCatching { replyTo.send(terminal) }.onFailure { retireNow() }
            mainHandler.postDelayed({ retireNow() }, IsolatedQuickJsProtocol.PROCESS_RETIRE_MS)
        }

        private fun sendResult(replyTo: Messenger, value: String?, error: String?) {
            if (!responseSent.compareAndSet(false, true)) return
            val reply = Message.obtain(null, IsolatedQuickJsProtocol.RESULT)
            reply.data = Bundle().apply {
                putString(IsolatedQuickJsProtocol.RESULT_JSON, value)
                putString(IsolatedQuickJsProtocol.ERROR, error)
            }
            runCatching { replyTo.send(reply) }.onFailure { retireNow() }
            mainHandler.postDelayed({ retireNow() }, IsolatedQuickJsProtocol.PROCESS_RETIRE_MS)
        }
    }

    private fun evaluate(script: String, arguments: String, hostBridge: HostCallBridge? = null): String {
        QuickJSLoader.init()
        val runtime = QuickJSContext.create()
        try {
            runtime.setMemoryLimit(IsolatedQuickJsProtocol.HEAP_LIMIT_BYTES)
            runtime.setMaxStackSize(IsolatedQuickJsProtocol.STACK_LIMIT_BYTES)
            val args = runtime.parse(arguments) as? JSObject
                ?: throw IllegalStateException("QuickJS arguments must decode to an object")
            val global = runtime.globalObject
            global.setProperty("args", args)
            args.release()
            if (hostBridge != null) {
                global.setProperty("hostCall", JSCallFunction { values ->
                    val method = values.getOrNull(0) as? String
                        ?: throw IllegalArgumentException("HOST_CALL_METHOD_MUST_BE_STRING")
                    val payloadValue = values.getOrNull(1)
                    val payload = when (payloadValue) {
                        null -> "{}"
                        is String -> payloadValue
                        is JSObject -> runtime.stringify(payloadValue) ?: "{}"
                        else -> payloadValue.toString()
                    }
                    hostBridge.call(method, payload)
                })
            }
            val result = runtime.evaluate(script)
            return when (result) {
                is JSObject -> runtime.stringify(result).also { result.release() } ?: "null"
                is String -> JSONObject.quote(result)
                is Number -> JSONObject.numberToString(result)
                is Boolean -> result.toString()
                null, JSONObject.NULL -> "null"
                else -> throw IllegalStateException("unsupported QuickJS result type: ${result.javaClass.name}")
            }
        } finally {
            runtime.destroy()
        }
    }

    private fun evaluateTts(script: String, arguments: String, stream: TtsServiceStream) {
        QuickJSLoader.init()
        val runtime = QuickJSContext.create()
        try {
            runtime.setMemoryLimit(IsolatedQuickJsProtocol.HEAP_LIMIT_BYTES)
            runtime.setMaxStackSize(IsolatedQuickJsProtocol.STACK_LIMIT_BYTES)
            val args = runtime.parse(arguments) as? JSObject
                ?: throw IllegalStateException("QuickJS arguments must decode to an object")
            val global = runtime.globalObject
            global.setProperty("args", args)
            args.release()
            global.setProperty("emitPcm", JSCallFunction { values ->
                if (stream.cancelled.get()) throw IllegalStateException("TTS_STREAM_CANCELLED")
                val pcm = values.firstOrNull() as? ByteArray
                    ?: throw IllegalArgumentException("TTS_PCM_MUST_BE_UINT8_ARRAY")
                if (pcm.isEmpty() || pcm.size > EtapTtsStreamProtocol.MAX_CHUNK_BYTES || pcm.size % 2 != 0) {
                    throw IllegalArgumentException("TTS_PCM_CHUNK_SIZE_OR_ALIGNMENT_INVALID")
                }
                val sequence = stream.sequence.getAndIncrement()
                val latch = CountDownLatch(1)
                val pending = sequence to latch
                check(stream.pending.compareAndSet(null, pending)) { "TTS_PCM_ACK_PENDING" }
                try {
                    val chunk = Message.obtain(null, IsolatedQuickJsProtocol.TTS_CHUNK)
                    chunk.data = Bundle().apply {
                        putString(IsolatedQuickJsProtocol.STREAM_TOKEN, stream.token)
                        putString(IsolatedQuickJsProtocol.STREAM_OWNER, stream.owner)
                        putLong(IsolatedQuickJsProtocol.STREAM_GENERATION, stream.generation)
                        putLong(IsolatedQuickJsProtocol.STREAM_SEQUENCE, sequence)
                        putByteArray(IsolatedQuickJsProtocol.PCM_BYTES, pcm)
                    }
                    stream.replyTo.send(chunk)
                    if (!latch.await(IsolatedQuickJsProtocol.TTS_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS) ||
                        stream.cancelled.get()
                    ) throw IllegalStateException("TTS_PCM_ACK_TIMEOUT_OR_CANCELLED")
                    null
                } finally {
                    stream.pending.compareAndSet(pending, null)
                }
            })
            val result = runtime.evaluate(script)
            if (result is JSObject) result.release()
            if (stream.cancelled.get()) throw IllegalStateException("TTS_STREAM_CANCELLED")
        } finally {
            runtime.destroy()
        }
    }

    private fun retireNow() {
        if (retired.compareAndSet(false, true)) Process.killProcess(Process.myPid())
    }
}

internal object IsolatedQuickJsCalls {
    private data class Call(val generation: Long, val cancel: () -> Unit)

    private val activeGenerations = mutableMapOf<String, Long>()
    private val calls = mutableMapOf<String, MutableMap<String, Call>>()

    fun activate(pluginId: String, generation: Long) = synchronized(calls) {
        activeGenerations[pluginId] = generation
    }

    fun register(pluginId: String, generation: Long, callId: String, cancel: () -> Unit): Boolean = synchronized(calls) {
        if (activeGenerations[pluginId] != generation) return@synchronized false
        calls.getOrPut(pluginId, ::mutableMapOf)[callId] = Call(generation, cancel)
        true
    }

    fun remove(pluginId: String, callId: String) = synchronized(calls) {
        calls[pluginId]?.let { owned ->
            owned.remove(callId)
            if (owned.isEmpty()) calls.remove(pluginId)
        }
    }

    fun cancelPlugin(pluginId: String, generation: Long) {
        val owned = synchronized(calls) {
            if (activeGenerations[pluginId] != generation) return@synchronized emptyList()
            activeGenerations.remove(pluginId)
            val current = calls[pluginId] ?: return@synchronized emptyList()
            val matching = current.values.filter { it.generation == generation }.map(Call::cancel)
            current.keys.filter { current.getValue(it).generation == generation }.forEach { current.remove(it) }
            if (current.isEmpty()) calls.remove(pluginId)
            matching
        }
        owned.forEach { runCatching(it) }
    }
}

internal object IsolatedQuickJsRunner {
    fun evaluate(
        context: Context,
        pluginId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean = { false },
        hostCallHandler: ((String, String) -> String)? = null,
    ): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "QuickJS execution must not block the main thread" }
        require(Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(pluginId))
        require(IsolatedQuickJsProtocol.validateRequest(script, argumentsJson) == null)

        val completed = CountDownLatch(1)
        val result = AtomicReference<String?>()
        val failure = AtomicReference<String?>()
        val messengerRef = AtomicReference<Messenger?>()
        val sent = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val responseSettled = AtomicBoolean(false)
        val callId = UUID.randomUUID().toString()
        val hostExecutor: java.util.concurrent.ExecutorService? =
            hostCallHandler?.let {
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "eta-plugin-host-rpc").apply { isDaemon = true }
                }
            }
        val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            private fun sendHostResponse(callId: String, resultJson: String?, error: String?) {
                val target = messengerRef.get() ?: return
                val response = Message.obtain(null, IsolatedQuickJsProtocol.HOST_CALL_RESULT)
                response.data = Bundle().apply {
                    putString(IsolatedQuickJsProtocol.HOST_CALL_ID, callId)
                    putString(IsolatedQuickJsProtocol.HOST_CALL_RESULT_JSON, resultJson)
                    putString(IsolatedQuickJsProtocol.ERROR, error)
                }
                runCatching { target.send(response) }
            }

            override fun handleMessage(message: Message) {
                when (message.what) {
                    IsolatedQuickJsProtocol.RESULT -> {
                        if (responseSettled.compareAndSet(false, true)) {
                            result.set(message.data.getString(IsolatedQuickJsProtocol.RESULT_JSON))
                            failure.set(message.data.getString(IsolatedQuickJsProtocol.ERROR))
                            runCatching { messengerRef.get()?.send(Message.obtain(null, IsolatedQuickJsProtocol.ACK)) }
                            completed.countDown()
                        }
                    }

                    IsolatedQuickJsProtocol.HOST_CALL -> {
                        val callId = message.data.getString(IsolatedQuickJsProtocol.HOST_CALL_ID) ?: return
                        val method = message.data.getString(IsolatedQuickJsProtocol.HOST_CALL_METHOD).orEmpty()
                        val payload = message.data.getString(IsolatedQuickJsProtocol.HOST_CALL_PAYLOAD).orEmpty()
                        val executor = hostExecutor
                        val callback = hostCallHandler
                        if (callback == null || executor == null || responseSettled.get()) {
                            sendHostResponse(callId, null, "HOST_CALL_UNAVAILABLE")
                            return
                        }
                        if (method.length > 64 ||
                            payload.toByteArray(Charsets.UTF_8).size > IsolatedQuickJsProtocol.MAX_HOST_CALL_PAYLOAD_BYTES
                        ) {
                            sendHostResponse(callId, null, "HOST_CALL_PAYLOAD_INVALID")
                            return
                        }
                        executor.execute {
                            val response = runCatching { callback(method, payload) }.getOrElse { error ->
                                EtaHostRpc.failure(
                                    "HOST_SERVICE_FAILED",
                                    error.message?.take(240) ?: "host call failed",
                                )
                            }
                            if (response.toByteArray(Charsets.UTF_8).size > IsolatedQuickJsProtocol.MAX_HOST_CALL_RESULT_BYTES) {
                                sendHostResponse(callId, null, "HOST_CALL_RESULT_TOO_LARGE")
                            } else {
                                sendHostResponse(callId, response, null)
                            }
                        }
                    }

                    else -> super.handleMessage(message)
                }
            }
        })
        val cancelCall: () -> Unit = {
            cancelled.set(true)
            if (responseSettled.compareAndSet(false, true)) {
                failure.set("PLUGIN_DISABLED")
                completed.countDown()
            }
            messengerRef.get()?.let { messenger ->
                runCatching { messenger.send(Message.obtain(null, IsolatedQuickJsProtocol.CANCEL)) }
            }
        }
        if (isCancelled()) throw AgentRunCancelledException()
        if (!IsolatedQuickJsCalls.register(pluginId, generation, callId, cancelCall)) {
            throw PluginException("PLUGIN_DISABLED", "plugin $pluginId is no longer active")
        }
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: IBinder) {
                val messenger = Messenger(service)
                messengerRef.set(messenger)
                if (cancelled.get() || responseSettled.get()) {
                    runCatching { messenger.send(Message.obtain(null, IsolatedQuickJsProtocol.CANCEL)) }
                    return
                }
                if (!sent.compareAndSet(false, true)) return
                val request = Message.obtain(null, IsolatedQuickJsProtocol.EXECUTE)
                request.replyTo = replyMessenger
                request.data = Bundle().apply {
                    putString(IsolatedQuickJsProtocol.SCRIPT, script)
                    putString(IsolatedQuickJsProtocol.ARGUMENTS, argumentsJson)
                    putBoolean(IsolatedQuickJsProtocol.HOST_RPC_ENABLED, hostCallHandler != null)
                }
                try {
                    messenger.send(request)
                } catch (error: RemoteException) {
                    cancelled.set(true)
                    if (responseSettled.compareAndSet(false, true)) {
                        failure.set("SERVICE_UNAVAILABLE")
                        completed.countDown()
                    }
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) {
                if (responseSettled.compareAndSet(false, true)) {
                    failure.set("SERVICE_DIED")
                    completed.countDown()
                }
            }

            override fun onBindingDied(name: android.content.ComponentName) {
                if (responseSettled.compareAndSet(false, true)) {
                    failure.set("SERVICE_DIED")
                    completed.countDown()
                }
            }

            override fun onNullBinding(name: android.content.ComponentName) {
                if (responseSettled.compareAndSet(false, true)) {
                    failure.set("SERVICE_UNAVAILABLE")
                    completed.countDown()
                }
            }
        }
        val serviceIntent = Intent(context, IsolatedQuickJsService::class.java)
        val instanceName = isolatedInstanceName()
        var bound = false
        try {
            bound = context.bindIsolatedService(
                serviceIntent,
                Context.BIND_AUTO_CREATE,
                instanceName,
                context.mainExecutor,
                connection,
            )
            check(bound) { "ISOLATED_SERVICE_BIND_FAILED" }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS + 5_000L)
            while (!completed.await(100L, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    cancelCall()
                    throw AgentRunCancelledException()
                }
                if (System.nanoTime() >= deadline) {
                    cancelCall()
                    throw PluginException("PLUGIN_EXECUTION_TIMEOUT", "plugin $pluginId exceeded its execution budget")
                }
            }
            if (isCancelled()) throw AgentRunCancelledException()
            failure.get()?.let { error ->
                if (error == "PLUGIN_EXECUTION_CANCELLED") throw AgentRunCancelledException()
                throw PluginException(error, "isolated plugin execution failed: $error")
            }
            return requireNotNull(result.get()) { "isolated plugin returned no result" }
        } catch (interrupted: InterruptedException) {
            cancelled.set(true)
            messengerRef.get()?.let { messenger ->
                runCatching { messenger.send(Message.obtain(null, IsolatedQuickJsProtocol.CANCEL)) }
            }
            Thread.currentThread().interrupt()
            throw PluginException("PLUGIN_EXECUTION_CANCELLED", "plugin $pluginId execution was cancelled", interrupted)
        } finally {
            IsolatedQuickJsCalls.remove(pluginId, callId)
            runCatching { context.unbindService(connection) }
            hostExecutor?.shutdownNow()
        }
    }

    fun streamTts(
        context: Context,
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean = { false },
        onPcm: (sequence: Long, bytes: ByteArray) -> Unit,
    ) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "QuickJS execution must not block the main thread" }
        require(Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(ownerId))
        require(IsolatedQuickJsProtocol.validateRequest(script, argumentsJson) == null)
        val token = UUID.randomUUID().toString()
        val callId = token
        val completed = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        val messengerRef = AtomicReference<Messenger?>()
        val settled = AtomicBoolean(false)
        val sent = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val streamState = EtapTtsStreamProtocol(token, ownerId, generation)
        val callbackWorker = Executors.newSingleThreadExecutor()
        fun sendCancel() {
            val cancel = Message.obtain(null, IsolatedQuickJsProtocol.TTS_CANCEL)
            cancel.data = Bundle().apply {
                putString(IsolatedQuickJsProtocol.STREAM_TOKEN, token)
                putString(IsolatedQuickJsProtocol.STREAM_OWNER, ownerId)
                putLong(IsolatedQuickJsProtocol.STREAM_GENERATION, generation)
            }
            runCatching { messengerRef.get()?.send(cancel) }
        }
        val cancelCall: () -> Unit = {
            cancelled.set(true)
            failure.compareAndSet(null, "PLUGIN_EXECUTION_CANCELLED")
            settled.set(true)
            completed.countDown()
            sendCancel()
        }
        if (isCancelled()) throw AgentRunCancelledException()
        if (!IsolatedQuickJsCalls.register(ownerId, generation, callId, cancelCall)) {
            throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
        }
        val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                val data = message.data
                when (message.what) {
                    IsolatedQuickJsProtocol.TTS_CHUNK -> {
                        val chunkToken = data.getString(IsolatedQuickJsProtocol.STREAM_TOKEN)
                        val chunkOwner = data.getString(IsolatedQuickJsProtocol.STREAM_OWNER)
                        val chunkGeneration = data.getLong(IsolatedQuickJsProtocol.STREAM_GENERATION, -1L)
                        val sequence = data.getLong(IsolatedQuickJsProtocol.STREAM_SEQUENCE, -1L)
                        val bytes = data.getByteArray(IsolatedQuickJsProtocol.PCM_BYTES)
                        if (chunkToken != token || chunkOwner != ownerId || chunkGeneration != generation ||
                            bytes == null || bytes.size % 2 != 0 || cancelled.get() || isCancelled()
                        ) {
                            failure.compareAndSet(null, "TTS_PCM_PROTOCOL_INVALID")
                            sendCancel()
                            settled.set(true)
                            completed.countDown()
                            return
                        }
                        val reservedSequence = runCatching { streamState.nextChunkSequence(bytes) }.getOrNull()
                        if (reservedSequence == null || sequence != reservedSequence ||
                            !streamState.isCurrentChunk(token, ownerId, generation, sequence, bytes)
                        ) {
                            streamState.close()
                            failure.compareAndSet(null, "TTS_PCM_SEQUENCE_INVALID")
                            sendCancel()
                            settled.set(true)
                            completed.countDown()
                            return
                        }
                        callbackWorker.execute {
                            try {
                                if (cancelled.get() || isCancelled()) throw AgentRunCancelledException()
                                onPcm(sequence, bytes)
                                if (cancelled.get() || isCancelled()) throw AgentRunCancelledException()
                                check(streamState.acknowledge(token, ownerId, generation, sequence)) {
                                    "TTS_PCM_ACK_STALE"
                                }
                                val ack = Message.obtain(null, IsolatedQuickJsProtocol.TTS_ACK)
                                ack.data = Bundle().apply {
                                    putString(IsolatedQuickJsProtocol.STREAM_TOKEN, token)
                                    putString(IsolatedQuickJsProtocol.STREAM_OWNER, ownerId)
                                    putLong(IsolatedQuickJsProtocol.STREAM_GENERATION, generation)
                                    putLong(IsolatedQuickJsProtocol.STREAM_SEQUENCE, sequence)
                                }
                                messengerRef.get()?.send(ack)
                            } catch (error: Throwable) {
                                failure.compareAndSet(null, error.message ?: "TTS_PCM_SINK_FAILED")
                                cancelled.set(true)
                                sendCancel()
                                settled.set(true)
                                completed.countDown()
                            }
                        }
                    }
                    IsolatedQuickJsProtocol.TTS_COMPLETE, IsolatedQuickJsProtocol.TTS_ERROR -> {
                        if (data.getString(IsolatedQuickJsProtocol.STREAM_TOKEN) != token ||
                            data.getString(IsolatedQuickJsProtocol.STREAM_OWNER) != ownerId ||
                            data.getLong(IsolatedQuickJsProtocol.STREAM_GENERATION, -1L) != generation
                        ) {
                            failure.compareAndSet(null, "TTS_TERMINAL_PROTOCOL_INVALID")
                        } else if (message.what == IsolatedQuickJsProtocol.TTS_ERROR) {
                            failure.compareAndSet(null, data.getString(IsolatedQuickJsProtocol.ERROR) ?: "TTS_STREAM_FAILED")
                        }
                        if (settled.compareAndSet(false, true)) completed.countDown()
                    }
                }
            }
        })
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: IBinder) {
                val messenger = Messenger(service)
                messengerRef.set(messenger)
                if (cancelled.get() || settled.get()) return sendCancel()
                if (!sent.compareAndSet(false, true)) return
                val open = Message.obtain(null, IsolatedQuickJsProtocol.TTS_OPEN)
                open.replyTo = replyMessenger
                open.data = Bundle().apply {
                    putString(IsolatedQuickJsProtocol.STREAM_TOKEN, token)
                    putString(IsolatedQuickJsProtocol.STREAM_OWNER, ownerId)
                    putLong(IsolatedQuickJsProtocol.STREAM_GENERATION, generation)
                    putString(IsolatedQuickJsProtocol.SCRIPT, script)
                    putString(IsolatedQuickJsProtocol.ARGUMENTS, argumentsJson)
                }
                runCatching { messenger.send(open) }.onFailure {
                    failure.set("SERVICE_UNAVAILABLE")
                    settled.set(true)
                    completed.countDown()
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) {
                failure.compareAndSet(null, "SERVICE_DIED"); settled.set(true); completed.countDown()
            }

            override fun onBindingDied(name: android.content.ComponentName) {
                failure.compareAndSet(null, "SERVICE_DIED"); settled.set(true); completed.countDown()
            }

            override fun onNullBinding(name: android.content.ComponentName) {
                failure.compareAndSet(null, "SERVICE_UNAVAILABLE"); settled.set(true); completed.countDown()
            }
        }
        var bound = false
        try {
            bound = context.bindIsolatedService(
                Intent(context, IsolatedQuickJsService::class.java),
                Context.BIND_AUTO_CREATE,
                isolatedInstanceName(),
                context.mainExecutor,
                connection,
            )
            check(bound) { "ISOLATED_SERVICE_BIND_FAILED" }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS + 5_000L)
            while (!completed.await(100L, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) { cancelCall(); throw AgentRunCancelledException() }
                if (System.nanoTime() >= deadline) { cancelCall(); throw PluginException("PLUGIN_EXECUTION_TIMEOUT", "TTS script exceeded its execution budget") }
            }
            if (isCancelled() || cancelled.get()) throw AgentRunCancelledException()
            failure.get()?.let { throw PluginException(it, "isolated TTS execution failed: $it") }
        } catch (interrupted: InterruptedException) {
            cancelCall()
            Thread.currentThread().interrupt()
            throw PluginException("PLUGIN_EXECUTION_CANCELLED", "TTS script was cancelled", interrupted)
        } finally {
            cancelled.set(true)
            streamState.close()
            sendCancel()
            callbackWorker.shutdownNow()
            IsolatedQuickJsCalls.remove(ownerId, callId)
            if (bound) runCatching { context.unbindService(connection) }
        }
    }

    /** bindIsolatedService 要求 instanceName 只含 [A-Za-z0-9_.]，UUID 的连字符会被 AMS 判为 Illegal instanceName。 */
    internal fun isolatedInstanceName(): String = UUID.randomUUID().toString().replace("-", "")
}
