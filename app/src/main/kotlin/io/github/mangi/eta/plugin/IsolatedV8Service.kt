package io.github.mangi.eta.plugin

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import com.eclipsesource.v8.JavaCallback
import com.eclipsesource.v8.V8
import com.eclipsesource.v8.V8Array
import com.eclipsesource.v8.V8ArrayBuffer
import com.eclipsesource.v8.V8Object
import com.eclipsesource.v8.V8TypedArray
import com.eclipsesource.v8.utils.V8ObjectUtils
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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

internal object IsolatedV8Protocol {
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

    const val SCRIPT_FD = "script_fd"
    const val RESULT_FD = "result_fd"
    const val MODULES_FD = "modules_fd"
    const val STREAM_TOKEN = "stream_token"
    const val STREAM_OWNER = "stream_owner"
    const val STREAM_GENERATION = "stream_generation"
    const val STREAM_SEQUENCE = "stream_sequence"
    const val PCM_BYTES = "pcm_bytes"
    const val ARGUMENTS = "arguments"
    const val HAS_RESULT = "has_result"
    const val ERROR = "error"
    const val HOST_RPC_ENABLED = "host_rpc_enabled"
    const val HOST_CALL_ID = "host_call_id"
    const val HOST_CALL_METHOD = "host_call_method"
    const val HOST_CALL_PAYLOAD = "host_call_payload"
    const val HOST_CALL_RESULT_JSON = "host_call_result_json"

    const val EXECUTION_LIMIT_MS = 30_000L
    /** 隔离进程空闲回收时间；与 Operit2 的按需 worker 策略对齐，活跃期保持热 isolate，空闲后释放。 */
    const val PROCESS_RETIRE_MS = 45_000L
    /** 客户端空闲连接回收时间，必须早于服务端兜底回收，避免回收后系统又拉起绑定。 */
    const val WORKER_IDLE_MS = 30_000L
    /** 同一热 isolate 连续成功服务多少次后主动换新，避免长期运行积累的堆与全局污染。 */
    const val GUEST_RUNTIME_RECYCLE_CALLS = 64
    const val HOST_CALL_TIMEOUT_MS = 15_000L
    const val TTS_ACK_TIMEOUT_MS = 15_000L
    const val MAX_HOST_CALLS_PER_EXECUTION = 32
    const val MAX_HOST_CALL_PAYLOAD_BYTES = 256 * 1024
    const val MAX_HOST_CALL_RESULT_BYTES = 512 * 1024
    const val MAX_ARGUMENT_BYTES = 512 * 1024
    const val MAX_RESULT_BYTES = 2 * 1024 * 1024
    const val MAX_MODULES_BYTES = 4 * 1024 * 1024
    const val ASYNC_PENDING_SENTINEL = "__ETA_ASYNC_PENDING__"
    const val ASYNC_PUMP_BUDGET_MS = 25_000L
    const val MAX_ASYNC_STEPS = 200_000
    const val MAX_ASYNC_IDLE_STEPS = 32
    const val HEAP_LIMIT_MB = 128

    fun validateRequest(scriptBytes: ByteArray, arguments: String): String? = when {
        scriptBytes.size > EtapRuntimeQuotas.V8.maxScriptBytes -> "SCRIPT_TOO_LARGE"
        arguments.toByteArray(Charsets.UTF_8).size > MAX_ARGUMENT_BYTES -> "ARGUMENTS_TOO_LARGE"
        runCatching { JSONObject(arguments) }.isFailure -> "ARGUMENTS_INVALID"
        else -> null
    }
}

internal class IsolatedV8Service : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val retired = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val responseSent = AtomicBoolean(false)
    private val idleRetire = Runnable { retireNow() }
    private val activeHostBridge = AtomicReference<HostCallBridge?>()
    private val activeTts = AtomicReference<TtsServiceStream?>()
    private val endpoint by lazy { Messenger(IncomingHandler()) }

    // 以下字段只在单线程 worker 上读写：一个隔离进程内共享一个热 V8 Isolate，
    // 每次执行前重建 prelude、模块和 args，并清掉上一次执行往 globalThis 留下的键。
    private var guestRuntime: V8? = null
    private var guestBaselineKeys: Set<String>? = null
    private var guestExecutions = 0

    private class HostCallBridge(private val replyTo: Messenger) {
        private val pending = ConcurrentHashMap<String, CountDownLatch>()
        private val responses = ConcurrentHashMap<String, Pair<String?, String?>>()
        private val callCount = AtomicInteger(0)

        fun call(method: String, payload: String): String {
            if (!METHOD_PATTERN.matches(method) || method.length > 64) {
                throw IllegalArgumentException("HOST_METHOD_INVALID")
            }
            if (payload.toByteArray(Charsets.UTF_8).size > IsolatedV8Protocol.MAX_HOST_CALL_PAYLOAD_BYTES) {
                throw IllegalArgumentException("HOST_CALL_PAYLOAD_TOO_LARGE")
            }
            if (callCount.incrementAndGet() > IsolatedV8Protocol.MAX_HOST_CALLS_PER_EXECUTION) {
                throw IllegalStateException("HOST_CALL_LIMIT")
            }
            val callId = UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            pending[callId] = latch
            try {
                val request = Message.obtain(null, IsolatedV8Protocol.HOST_CALL)
                request.data = Bundle().apply {
                    putString(IsolatedV8Protocol.HOST_CALL_ID, callId)
                    putString(IsolatedV8Protocol.HOST_CALL_METHOD, method)
                    putString(IsolatedV8Protocol.HOST_CALL_PAYLOAD, payload)
                }
                try {
                    replyTo.send(request)
                } catch (error: RemoteException) {
                    throw IllegalStateException("HOST_CALL_UNAVAILABLE")
                }
                if (!latch.await(IsolatedV8Protocol.HOST_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("HOST_CALL_TIMEOUT")
                }
                val response = responses.remove(callId) ?: throw IllegalStateException("HOST_CALL_NO_RESPONSE")
                response.second?.let { throw IllegalStateException(it) }
                val resultJson = response.first ?: "null"
                if (resultJson.toByteArray(Charsets.UTF_8).size > IsolatedV8Protocol.MAX_HOST_CALL_RESULT_BYTES) {
                    throw IllegalStateException("HOST_CALL_RESULT_TOO_LARGE")
                }
                return resultJson
            } finally {
                pending.remove(callId)
            }
        }

        fun acknowledge(message: Message) {
            val data = message.data
            val callId = data.getString(IsolatedV8Protocol.HOST_CALL_ID) ?: return
            val latch = pending[callId] ?: return
            responses[callId] = data.getString(IsolatedV8Protocol.HOST_CALL_RESULT_JSON) to
                data.getString(IsolatedV8Protocol.ERROR)
            latch.countDown()
        }

        companion object {
            private val METHOD_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        // bindIsolatedService 会创建隔离 UID 进程；个别 ROM 即使声明了 isolatedProcess 也可能不分配隔离 UID，
        // 此时继续抛异常只会让调用方看到 SERVICE_DIED。记录诊断信息并继续绑定，插件至少能正常执行。
        if (!Process.isIsolated()) {
            android.util.Log.w("EtaV8", "isolated V8 service bound without isolated uid: pid=${Process.myPid()} uid=${Process.myUid()}")
        }
        return endpoint.binder
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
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

    private inner class IncomingHandler : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            when (message.what) {
                IsolatedV8Protocol.EXECUTE -> execute(message)
                IsolatedV8Protocol.TTS_OPEN -> executeTts(message)
                IsolatedV8Protocol.TTS_ACK -> acknowledgeTts(message)
                IsolatedV8Protocol.TTS_CANCEL -> cancelTts(message)
                IsolatedV8Protocol.HOST_CALL_RESULT -> activeHostBridge.get()?.acknowledge(message)
                // ACK 只表示客户端收到结果，可继续复用当前隔离进程；取消才立即回收。
                IsolatedV8Protocol.ACK -> Unit
                IsolatedV8Protocol.CANCEL -> retireNow()
                else -> super.handleMessage(message)
            }
        }

        private fun execute(message: Message) {
            if (!busy.compareAndSet(false, true)) {
                // 不触碰正在执行请求的 responseSent/busy 状态，只回一条忙响应。
                message.replyTo?.let { replyTo ->
                    val reply = Message.obtain(null, IsolatedV8Protocol.RESULT)
                    reply.data = Bundle().apply {
                        putBoolean(IsolatedV8Protocol.HAS_RESULT, false)
                        putString(IsolatedV8Protocol.ERROR, "SERVICE_BUSY")
                    }
                    runCatching { replyTo.send(reply) }
                }
                return
            }
            mainHandler.removeCallbacks(idleRetire)
            responseSent.set(false)
            val replyTo = message.replyTo ?: run {
                busy.set(false)
                return
            }
            val data = message.data
            val scriptFd = data.parcelable<ParcelFileDescriptor>(IsolatedV8Protocol.SCRIPT_FD)
            val resultFd = data.parcelable<ParcelFileDescriptor>(IsolatedV8Protocol.RESULT_FD)
            val modulesFd = data.parcelable<ParcelFileDescriptor>(IsolatedV8Protocol.MODULES_FD)
            val arguments = data.getString(IsolatedV8Protocol.ARGUMENTS).orEmpty()
            if (scriptFd == null || resultFd == null) {
                closeQuietly(modulesFd)
                closeQuietly(resultFd)
                closeQuietly(scriptFd)
                sendResult(replyTo, false, "SCRIPT_TRANSFER_INVALID")
                return
            }
            val executionWatchdog = Runnable {
                sendResult(replyTo, false, "PLUGIN_EXECUTION_TIMEOUT")
            }
            mainHandler.postDelayed(executionWatchdog, IsolatedV8Protocol.EXECUTION_LIMIT_MS)
            val hostBridge = if (data.getBoolean(IsolatedV8Protocol.HOST_RPC_ENABLED, false)) {
                HostCallBridge(replyTo).also { activeHostBridge.set(it) }
            } else null
            worker.execute {
                val scriptBytes = runCatching { readBounded(scriptFd, EtapRuntimeQuotas.V8.maxScriptBytes + 1) }
                closeQuietly(scriptFd)
                val script = scriptBytes.getOrNull()
                val validation = if (script == null) "SCRIPT_TRANSFER_INVALID" else {
                    IsolatedV8Protocol.validateRequest(script, arguments)
                }
                val modulesBytes = if (modulesFd == null) null else {
                    runCatching { readBounded(modulesFd, IsolatedV8Protocol.MAX_MODULES_BYTES + 1) }
                        .getOrNull()
                        .also { closeQuietly(modulesFd) }
                }
                val modules = if (modulesFd == null) emptyMap() else parseModules(modulesBytes)
                val transferError: String? = validation ?: if (script == null) "SCRIPT_TRANSFER_INVALID" else null
                if (transferError != null || script == null || modules == null) {
                    closeQuietly(resultFd)
                    mainHandler.post {
                        mainHandler.removeCallbacks(executionWatchdog)
                        sendResult(replyTo, false, transferError ?: "MODULES_INVALID")
                    }
                    return@execute
                }
                val response = runCatching {
                    evaluate(String(script, Charsets.UTF_8), arguments, hostBridge, modules)
                }
                val value = response.getOrNull()
                val encoded = value?.takeIf { it.toByteArray(Charsets.UTF_8).size <= IsolatedV8Protocol.MAX_RESULT_BYTES }
                val writeError = if (encoded != null) {
                    runCatching { writeResult(resultFd, encoded) }.exceptionOrNull()
                } else null
                closeQuietly(resultFd)
                val error = when {
                    response.isFailure -> normalizeError(response.exceptionOrNull())
                    value != null && encoded == null -> "RESULT_TOO_LARGE"
                    writeError != null -> "RESULT_WRITE_FAILED"
                    encoded == null -> "EMPTY_RESULT"
                    else -> null
                }
                mainHandler.post {
                    mainHandler.removeCallbacks(executionWatchdog)
                    if (hostBridge != null) activeHostBridge.compareAndSet(hostBridge, null)
                    sendResult(replyTo, encoded != null && error == null, error)
                }
            }
        }

        private fun executeTts(message: Message) {
            if (!busy.compareAndSet(false, true)) return retireNow()
            mainHandler.removeCallbacks(idleRetire)
            responseSent.set(false)
            val replyTo = message.replyTo ?: run {
                busy.set(false)
                return
            }
            val data = message.data
            val token = data.getString(IsolatedV8Protocol.STREAM_TOKEN).orEmpty()
            val owner = data.getString(IsolatedV8Protocol.STREAM_OWNER).orEmpty()
            val generation = data.getLong(IsolatedV8Protocol.STREAM_GENERATION, -1L)
            val scriptFd = data.parcelable<ParcelFileDescriptor>(IsolatedV8Protocol.SCRIPT_FD)
            val arguments = data.getString(IsolatedV8Protocol.ARGUMENTS).orEmpty()
            if (token.length !in 1..128 || !owner.matches(Regex("^[a-z0-9][a-z0-9._-]{1,63}$")) || generation <= 0L || scriptFd == null) {
                closeQuietly(scriptFd)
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
            mainHandler.postDelayed(watchdog, IsolatedV8Protocol.EXECUTION_LIMIT_MS)
            worker.execute {
                val scriptBytes = runCatching { readBounded(scriptFd, EtapRuntimeQuotas.V8.maxScriptBytes + 1) }
                closeQuietly(scriptFd)
                val script = scriptBytes.getOrNull()
                val invalid = if (script == null) "SCRIPT_TRANSFER_INVALID" else {
                    IsolatedV8Protocol.validateRequest(script, arguments)
                }
                if (invalid != null || script == null) {
                    mainHandler.post {
                        mainHandler.removeCallbacks(watchdog)
                        sendTtsTerminal(replyTo, token, owner, generation, invalid ?: "SCRIPT_TRANSFER_INVALID")
                    }
                    return@execute
                }
                val failure = runCatching { evaluateTts(String(script, Charsets.UTF_8), arguments, stream) }.exceptionOrNull()
                mainHandler.post {
                    mainHandler.removeCallbacks(watchdog)
                    val code = if (stream.cancelled.get()) "TTS_STREAM_CANCELLED" else failure?.let(::normalizeError)
                    sendTtsTerminal(replyTo, token, owner, generation, code)
                }
            }
        }

        private fun acknowledgeTts(message: Message) {
            val stream = activeTts.get() ?: return
            val data = message.data
            if (data.getString(IsolatedV8Protocol.STREAM_TOKEN) != stream.token ||
                data.getString(IsolatedV8Protocol.STREAM_OWNER) != stream.owner ||
                data.getLong(IsolatedV8Protocol.STREAM_GENERATION, -1L) != stream.generation
            ) return
            val pending = stream.pending.get() ?: return
            if (data.getLong(IsolatedV8Protocol.STREAM_SEQUENCE, -1L) == pending.first) pending.second.countDown()
        }

        private fun cancelTts(message: Message) {
            val stream = activeTts.get() ?: return
            val data = message.data
            if (data.getString(IsolatedV8Protocol.STREAM_TOKEN) != stream.token ||
                data.getString(IsolatedV8Protocol.STREAM_OWNER) != stream.owner ||
                data.getLong(IsolatedV8Protocol.STREAM_GENERATION, -1L) != stream.generation
            ) return
            stream.cancelled.set(true)
            stream.pending.get()?.second?.countDown()
            retireNow()
        }

        private fun sendTtsTerminal(replyTo: Messenger, token: String, owner: String, generation: Long, error: String?) {
            val terminal = Message.obtain(null, if (error == null) IsolatedV8Protocol.TTS_COMPLETE else IsolatedV8Protocol.TTS_ERROR)
            terminal.data = Bundle().apply {
                putString(IsolatedV8Protocol.STREAM_TOKEN, token)
                putString(IsolatedV8Protocol.STREAM_OWNER, owner)
                putLong(IsolatedV8Protocol.STREAM_GENERATION, generation)
                putString(IsolatedV8Protocol.ERROR, error)
            }
            runCatching { replyTo.send(terminal) }.onFailure { retireNow() }
            busy.set(false)
            mainHandler.removeCallbacks(idleRetire)
            mainHandler.postDelayed(idleRetire, IsolatedV8Protocol.PROCESS_RETIRE_MS)
        }

        private fun sendResult(replyTo: Messenger, hasResult: Boolean, error: String?) {
            if (!responseSent.compareAndSet(false, true)) return
            val reply = Message.obtain(null, IsolatedV8Protocol.RESULT)
            reply.data = Bundle().apply {
                putBoolean(IsolatedV8Protocol.HAS_RESULT, hasResult)
                putString(IsolatedV8Protocol.ERROR, error)
            }
            runCatching { replyTo.send(reply) }.onFailure { retireNow() }
            // 先释放忙标记再等下一请求；消息都在主线程串行处理，不会并发进入 execute。
            busy.set(false)
            mainHandler.removeCallbacks(idleRetire)
            mainHandler.postDelayed(idleRetire, IsolatedV8Protocol.PROCESS_RETIRE_MS)
        }
    }

    private fun evaluateTts(script: String, arguments: String, stream: TtsServiceStream) {
        if (activeTts.get() !== stream) throw IllegalStateException("TTS_STREAM_UNAVAILABLE")
        val runtime = ensureGuestRuntime()
        try {
            prepareTtsRuntime(runtime, arguments)
            runtime.executeScript("(function(){ eval(" + JSONObject.quote(script) + "); })()")
            if (stream.cancelled.get()) throw IllegalStateException("TTS_STREAM_CANCELLED")
            markGuestSuccess()
        } catch (failure: Throwable) {
            recycleGuestRuntime()
            throw failure
        }
    }

    private fun ensureGuestRuntime(): V8 {
        guestRuntime?.let { return it }
        V8.setFlags("--max-old-space-size=${IsolatedV8Protocol.HEAP_LIMIT_MB}")
        val runtime = V8.createV8Runtime()
        runtime.registerJavaMethod(JavaCallback { _, parameters ->
            handleHostCall(parameters.get(0), parameters.get(1))
        }, "hostCall")
        runtime.registerJavaMethod(JavaCallback { _, parameters ->
            emitTtsPcm(parameters.get(0))
        }, "emitPcm")
        guestRuntime = runtime
        guestBaselineKeys = null
        guestExecutions = 0
        return runtime
    }

    private fun handleHostCall(rawMethod: Any?, rawPayload: Any?): String {
        val method = rawMethod as? String
            ?: throw IllegalArgumentException("HOST_CALL_METHOD_MUST_BE_STRING")
        val payload = when (rawPayload) {
            null -> "{}"
            is String -> rawPayload
            is V8Object -> jsonFromV8(rawPayload)
            else -> rawPayload.toString()
        }
        return activeHostBridge.get()?.call(method, payload)
            ?: throw IllegalStateException("HOST_CALL_UNAVAILABLE")
    }

    private fun emitTtsPcm(rawValue: Any?): Any? {
        val stream = activeTts.get() ?: throw IllegalStateException("TTS_STREAM_UNAVAILABLE")
        if (stream.cancelled.get()) throw IllegalStateException("TTS_STREAM_CANCELLED")
        val pcm = pcmBytes(rawValue)
            ?: throw IllegalArgumentException("TTS_PCM_MUST_BE_UINT8_ARRAY")
        if (pcm.isEmpty() || pcm.size > EtapTtsStreamProtocol.MAX_CHUNK_BYTES || pcm.size % 2 != 0) {
            throw IllegalArgumentException("TTS_PCM_CHUNK_SIZE_OR_ALIGNMENT_INVALID")
        }
        val sequence = stream.sequence.getAndIncrement()
        val latch = CountDownLatch(1)
        val pending = sequence to latch
        check(stream.pending.compareAndSet(null, pending)) { "TTS_PCM_ACK_PENDING" }
        try {
            val chunk: Message = Message.obtain(null, IsolatedV8Protocol.TTS_CHUNK) as Message
            chunk.data = Bundle().apply {
                putString(IsolatedV8Protocol.STREAM_TOKEN, stream.token)
                putString(IsolatedV8Protocol.STREAM_OWNER, stream.owner)
                putLong(IsolatedV8Protocol.STREAM_GENERATION, stream.generation)
                putLong(IsolatedV8Protocol.STREAM_SEQUENCE, sequence)
                putByteArray(IsolatedV8Protocol.PCM_BYTES, pcm)
            }
            stream.replyTo.send(chunk)
            if (!latch.await(IsolatedV8Protocol.TTS_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS) ||
                stream.cancelled.get()
            ) throw IllegalStateException("TTS_PCM_ACK_TIMEOUT_OR_CANCELLED")
            return null
        } finally {
            stream.pending.compareAndSet(pending, null)
        }
    }

    private fun captureGlobalKeys(runtime: V8): Set<String> {
        val array = runtime.executeArrayScript("Object.getOwnPropertyNames(globalThis)")
        return try {
            val keys = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val key = array.getString(index)
                if (!key.isNullOrEmpty()) keys.add(key)
            }
            keys.add("hostCall")
            keys.add("emitPcm")
            keys
        } finally {
            runCatching { array.close() }
        }
    }

    /** 清掉上一次插件执行留在 globalThis 上的属性，保留标准全局与宿主桥接函数。 */
    private fun scrubGuestGlobals(runtime: V8, baseline: Set<String>) {
        if (baseline.isEmpty()) return
        val keep = buildString {
            append("(function(){var keep=Object.create(null);")
            baseline.forEach { key -> append("keep[").append(JSONObject.quote(key)).append("]=true;") }
            append("Object.getOwnPropertyNames(globalThis).forEach(function(k){")
            append("if(!keep[k]){try{delete globalThis[k]}catch(e){}}});})()")
        }
        runtime.executeScript(keep)
    }

    private fun prepareGuestRuntime(runtime: V8, arguments: String, modules: Map<String, String>) {
        val baseline = guestBaselineKeys
        if (baseline != null) scrubGuestGlobals(runtime, baseline)
        runtime.executeScript(V8NodeCompat.PRELUDE)
        if (guestBaselineKeys == null) {
            guestBaselineKeys = captureGlobalKeys(runtime)
        }
        val modulesJson = JSONObject().apply {
            modules.forEach { (path, source) -> put(path, source) }
        }.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        runtime.executeScript("__etaAsyncReset();")
        runtime.executeScript("__etaSetModules(" + modulesJson + ");")
        runtime.executeScript("var args = JSON.parse(" + JSONObject.quote(arguments) + ");")
    }

    private fun prepareTtsRuntime(runtime: V8, arguments: String) {
        val baseline = guestBaselineKeys
        if (baseline != null) scrubGuestGlobals(runtime, baseline)
        else guestBaselineKeys = captureGlobalKeys(runtime)
        runtime.executeScript("if (typeof __etaAsyncReset === 'function') __etaAsyncReset();")
        runtime.executeScript("var args = JSON.parse(" + JSONObject.quote(arguments) + ");")
    }

    private fun markGuestSuccess() {
        guestExecutions++
        val runtime = guestRuntime ?: return
        if (guestExecutions >= IsolatedV8Protocol.GUEST_RUNTIME_RECYCLE_CALLS) {
            recycleGuestRuntime()
        } else if (guestExecutions % 16 == 0) {
            runCatching { runtime.lowMemoryNotification() }
        }
    }

    private fun recycleGuestRuntime() {
        val runtime = guestRuntime
        guestRuntime = null
        guestBaselineKeys = null
        guestExecutions = 0
        if (runtime != null) runCatching { runtime.close() }
    }

    private fun pcmBytes(value: Any?): ByteArray? = when (value) {
        is ByteArray -> value
        is V8TypedArray -> {
            val buffer = value.getBuffer()
            try {
                val all = ByteArray(buffer.limit())
                buffer.get(all)
                val offset = runCatching { value.getInteger("byteOffset") }.getOrDefault(0)
                val length = value.length()
                if (offset >= 0 && length >= 0 && offset + length <= all.size) {
                    all.copyOfRange(offset, offset + length)
                } else {
                    all
                }
            } finally {
                runCatching { buffer.close() }
            }
        }
        is V8ArrayBuffer -> {
            val bytes = ByteArray(value.limit())
            value.get(bytes)
            bytes
        }
        is V8Array -> ByteArray(value.length()) { index -> value.getInteger(index).toByte() }
        else -> null
    }

    private fun parseModules(bytes: ByteArray?): Map<String, String>? {
        if (bytes == null || bytes.size > IsolatedV8Protocol.MAX_MODULES_BYTES) return null
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (json.length() > 256) return null
        val modules = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = json.opt(key)
            if (key.isEmpty() || key.length > 200 || value !is String) return null
            modules[key] = value
        }
        return modules
    }

    private fun evaluate(
        script: String,
        arguments: String,
        hostBridge: HostCallBridge?,
        modules: Map<String, String> = emptyMap(),
    ): String {
        val runtime = ensureGuestRuntime()
        try {
            prepareGuestRuntime(runtime, arguments, modules)
            val encoded = runtime.executeScript(V8NodeCompat.wrapScript(script))
            val result = if (encoded == IsolatedV8Protocol.ASYNC_PENDING_SENTINEL) {
                awaitAsyncResult(runtime)
            } else {
                when (encoded) {
                    null -> "null"
                    is String -> encoded.ifBlank { "null" }
                    else -> JSONObject.quote(encoded.toString())
                }
            }
            markGuestSuccess()
            return result
        } catch (failure: Throwable) {
            recycleGuestRuntime()
            throw failure
        }
    }

    private fun awaitAsyncResult(runtime: V8): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(IsolatedV8Protocol.ASYNC_PUMP_BUDGET_MS)
        var idle = 0
        var steps = 0
        while (true) {
            if (System.nanoTime() >= deadline || steps++ >= IsolatedV8Protocol.MAX_ASYNC_STEPS) {
                throw PluginException("ASYNC_TIMEOUT", "ASYNC_TIMEOUT: async plugin exceeded its execution budget")
            }
            val raw = runtime.executeScript("__etaAsyncStep()")
            val step = raw as? String
                ?: throw PluginException("ASYNC_UNSETTLED", "ASYNC_UNSETTLED: async pump returned an invalid state")
            when {
                step.startsWith("F") -> return step.substring(1).ifBlank { "null" }
                step.startsWith("R") -> {
                    val reason = step.substring(1).take(500).ifBlank { "async task rejected" }
                    throw PluginException("ASYNC_REJECTED", "ASYNC_REJECTED: $reason")
                }
                step == "W" -> idle = 0
                else -> {
                    idle++
                    if (idle >= IsolatedV8Protocol.MAX_ASYNC_IDLE_STEPS) {
                        throw PluginException("ASYNC_UNSETTLED", "ASYNC_UNSETTLED: async plugin promise never settled")
                    }
                }
            }
        }
    }

    private fun jsonFromV8(value: V8Object): String {
        return try {
            JSONObject.wrap(V8ObjectUtils.toMap(value)).toString()
        } finally {
            runCatching { value.close() }
        }
    }

    private fun normalizeError(failure: Throwable?): String {
        val message = generateSequence(failure) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return KNOWN_ERRORS.firstOrNull { message.contains(it) } ?: failure?.javaClass?.simpleName ?: "PLUGIN_EXECUTION_FAILED"
    }

    private fun readBounded(fd: ParcelFileDescriptor, limit: Int): ByteArray {
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            val output = ByteArrayOutputStream(minOf(limit, 16 * 1024))
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= limit) { "SCRIPT_TOO_LARGE" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }

    private fun writeResult(fd: ParcelFileDescriptor, value: String) {
        ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
            output.write(value.toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    private fun closeQuietly(fd: ParcelFileDescriptor?) {
        runCatching { fd?.close() }
    }

    private fun retireNow() {
        if (retired.compareAndSet(false, true)) {
            runCatching { mainHandler.removeCallbacksAndMessages(null) }
            Process.killProcess(Process.myPid())
        }
    }

    private companion object {
        val KNOWN_ERRORS = listOf(
            "NODE_ASYNC_NOT_SUPPORTED",
            "ERR_NODE_BUILTIN_UNSUPPORTED",
            "MODULE_NOT_FOUND",
            "ERR_ESM_TRANSFORM_FAILED",
            "ASYNC_REJECTED",
            "ASYNC_TIMEOUT",
            "ASYNC_UNSETTLED",
            "MODULES_INVALID",
            "HOST_CALL_LIMIT",
            "HOST_CALL_TIMEOUT",
            "HOST_CALL_UNAVAILABLE",
            "HOST_CALL_PAYLOAD_TOO_LARGE",
            "HOST_CALL_RESULT_TOO_LARGE",
            "HOST_METHOD_INVALID",
            "HOST_CALL_NO_RESPONSE",
        )
    }
}

@Suppress("DEPRECATION")
private inline fun <reified T> Bundle.parcelable(key: String): T? = getParcelable(key) as? T

/**
 * 可复用的隔离 V8 工作进程槽位。
 *
 * 每次插件脚本执行都新建隔离进程会重复冷启动并映射 37MB 的 V8 库；这里按槽位复用绑定，
 * 服务端一次只接受一个请求，空闲超时后由客户端主动取消并解绑，避免常驻进程堆积。
 */
private class IsolatedV8WorkerSlot(
    private val context: Context,
    val instanceName: String,
) {
    @Volatile var binder: IBinder? = null
    @Volatile var messenger: Messenger? = null
    @Volatile var dead: Boolean = false
    @Volatile var disconnectedReason: String? = null
    @Volatile var onDeath: (() -> Unit)? = null
    @Volatile var idleTask: java.util.concurrent.ScheduledFuture<*>? = null
    private val connected = CountDownLatch(1)

    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            messenger = Messenger(service)
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) = markDead("SERVICE_DIED")

        override fun onBindingDied(name: ComponentName) = markDead("SERVICE_DIED")

        override fun onNullBinding(name: ComponentName) = markDead("SERVICE_UNAVAILABLE")
    }

    fun bind(): Boolean {
        val accepted = runCatching {
            context.bindIsolatedService(
                Intent(context, IsolatedV8Service::class.java),
                Context.BIND_AUTO_CREATE,
                instanceName,
                context.mainExecutor,
                connection,
            )
        }.getOrDefault(false)
        if (!accepted) {
            dead = true
            disconnectedReason = "SERVICE_UNAVAILABLE"
            return false
        }
        val ready = runCatching { connected.await(8, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!ready || dead || binder == null) {
            dead = true
            if (disconnectedReason == null) disconnectedReason = "SERVICE_UNAVAILABLE"
            return false
        }
        return true
    }

    private fun markDead(reason: String) {
        dead = true
        if (disconnectedReason == null) disconnectedReason = reason
        connected.countDown()
        onDeath?.invoke()
    }

    fun unbind() {
        runCatching { context.unbindService(connection) }
    }
}

private object IsolatedV8WorkerPool {
    private const val MAX_WORKERS = 2
    private val lock = java.lang.Object()
    private val idle = ArrayDeque<IsolatedV8WorkerSlot>()
    private var totalWorkers = 0
    private val reaper = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "eta-v8-pool").apply { isDaemon = true }
    }

    private fun popIdleLocked(): IsolatedV8WorkerSlot? {
        while (idle.isNotEmpty()) {
            val candidate = idle.removeLast()
            candidate.idleTask?.cancel(false)
            candidate.idleTask = null
            if (!candidate.dead && candidate.messenger != null) return candidate
            totalWorkers -= 1
            candidate.unbind()
        }
        return null
    }

    fun acquire(context: Context): IsolatedV8WorkerSlot {
        val appContext = context.applicationContext
        var create = false
        var slot: IsolatedV8WorkerSlot?
        synchronized(lock) {
            slot = popIdleLocked()
            if (slot == null) {
                if (totalWorkers < MAX_WORKERS) {
                    totalWorkers += 1
                    create = true
                } else {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30L)
                    while (slot == null) {
                        val remainingNanos = deadline - System.nanoTime()
                        if (remainingNanos <= 0L) {
                            throw PluginException("SERVICE_BUSY", "isolated V8 workers are busy")
                        }
                        val waitMs = minOf(TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L), 1_000L)
                        try {
                            lock.wait(waitMs)
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw PluginException("PLUGIN_EXECUTION_CANCELLED", "waiting for V8 worker was interrupted", interrupted)
                        }
                        slot = popIdleLocked()
                    }
                }
            }
        }
        if (slot != null) return slot
        if (create) {
            val created = IsolatedV8WorkerSlot(appContext, isolatedInstanceName())
            if (created.bind()) return created
            created.unbind()
            synchronized(lock) {
                totalWorkers -= 1
                lock.notifyAll()
            }
            throw PluginException("SERVICE_UNAVAILABLE", "ISOLATED_SERVICE_BIND_FAILED")
        }
        throw PluginException("SERVICE_UNAVAILABLE", "ISOLATED_SERVICE_BIND_FAILED")
    }

    fun release(slot: IsolatedV8WorkerSlot, reusable: Boolean) {
        slot.onDeath = null
        var discard = false
        synchronized(lock) {
            if (!reusable || slot.dead) {
                slot.dead = true
                totalWorkers -= 1
                discard = true
                lock.notifyAll()
            } else {
                slot.idleTask = reaper.schedule({
                    var retire = false
                    synchronized(lock) {
                        if (idle.remove(slot)) {
                            slot.dead = true
                            totalWorkers -= 1
                            retire = true
                            lock.notifyAll()
                        }
                    }
                    if (retire) {
                        runCatching { slot.messenger?.send(Message.obtain(null, IsolatedV8Protocol.CANCEL)) }
                        slot.unbind()
                    }
                }, IsolatedV8Protocol.WORKER_IDLE_MS, TimeUnit.MILLISECONDS)
                idle.addLast(slot)
                lock.notifyAll()
            }
        }
        if (discard) {
            runCatching { slot.messenger?.send(Message.obtain(null, IsolatedV8Protocol.CANCEL)) }
            slot.unbind()
        }
    }
}

internal object IsolatedV8Runner {
    fun evaluate(
        context: Context,
        pluginId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean = { false },
        hostCallHandler: ((String, String) -> String)? = null,
        modules: Map<String, String> = emptyMap(),
    ): String {
        var lastFailure: PluginException? = null
        for (attempt in 0 until 2) {
            try {
                return evaluateOnce(context, pluginId, generation, script, argumentsJson, isCancelled, hostCallHandler, modules)
            } catch (failure: PluginException) {
                // 隔离进程可能被系统回收/回收竞争打断：换一个隔离实例重试一次，
                // 不把这种瞬时基础设施失败记成插件崩溃而直接停用插件。
                if (attempt == 0 && failure.code in setOf("SERVICE_DIED", "SERVICE_UNAVAILABLE", "SERVICE_BUSY") && !isCancelled()) {
                    lastFailure = failure
                } else {
                    throw failure
                }
            }
        }
        throw lastFailure ?: PluginException("SERVICE_DIED", "isolated V8 service unavailable")
    }

    private fun evaluateOnce(
        context: Context,
        pluginId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean = { false },
        hostCallHandler: ((String, String) -> String)? = null,
        modules: Map<String, String> = emptyMap(),
    ): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "V8 execution must not block the main thread" }
        require(Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(pluginId))
        val scriptBytes = script.toByteArray(Charsets.UTF_8)
        val invalid = IsolatedV8Protocol.validateRequest(scriptBytes, argumentsJson)
        require(invalid == null) { invalid ?: "V8_REQUEST_INVALID" }
        val modulesBytes = if (modules.isEmpty()) null else JSONObject().apply {
            modules.forEach { (path, source) -> put(path, source) }
        }.toString().toByteArray(Charsets.UTF_8)
        require(modulesBytes == null || modulesBytes.size <= IsolatedV8Protocol.MAX_MODULES_BYTES) { "MODULES_TOO_LARGE" }

        val rpcDir = File(context.cacheDir, "etap-v8-rpc").apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "")
        val scriptFile = File(rpcDir, "$token.js")
        val resultFile = File(rpcDir, "$token.result")
        val modulesFile = File(rpcDir, "$token.modules.json")
        var scriptFd: ParcelFileDescriptor? = null
        var resultFd: ParcelFileDescriptor? = null
        var modulesFd: ParcelFileDescriptor? = null
        val completed = CountDownLatch(1)
        val hasResult = AtomicBoolean(false)
        val failure = AtomicReference<String?>()
        val messengerRef = AtomicReference<Messenger?>()
        val sent = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val responseSettled = AtomicBoolean(false)
        val callId = UUID.randomUUID().toString()
        val hostExecutor: java.util.concurrent.ExecutorService? =
            hostCallHandler?.let {
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "eta-plugin-v8-host-rpc").apply { isDaemon = true }
                }
            }
        val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            private fun sendHostResponse(callId: String, resultJson: String?, error: String?) {
                val target = messengerRef.get() ?: return
                val response = Message.obtain(null, IsolatedV8Protocol.HOST_CALL_RESULT)
                response.data = Bundle().apply {
                    putString(IsolatedV8Protocol.HOST_CALL_ID, callId)
                    putString(IsolatedV8Protocol.HOST_CALL_RESULT_JSON, resultJson)
                    putString(IsolatedV8Protocol.ERROR, error)
                }
                runCatching { target.send(response) }
            }

            override fun handleMessage(message: Message) {
                when (message.what) {
                    IsolatedV8Protocol.RESULT -> {
                        if (responseSettled.compareAndSet(false, true)) {
                            hasResult.set(message.data.getBoolean(IsolatedV8Protocol.HAS_RESULT, false))
                            failure.set(message.data.getString(IsolatedV8Protocol.ERROR))
                            runCatching { messengerRef.get()?.send(Message.obtain(null, IsolatedV8Protocol.ACK)) }
                            completed.countDown()
                        }
                    }

                    IsolatedV8Protocol.HOST_CALL -> {
                        val hostCallId = message.data.getString(IsolatedV8Protocol.HOST_CALL_ID) ?: return
                        val method = message.data.getString(IsolatedV8Protocol.HOST_CALL_METHOD).orEmpty()
                        val payload = message.data.getString(IsolatedV8Protocol.HOST_CALL_PAYLOAD).orEmpty()
                        val executor = hostExecutor
                        val callback = hostCallHandler
                        if (callback == null || executor == null || responseSettled.get()) {
                            sendHostResponse(hostCallId, null, "HOST_CALL_UNAVAILABLE")
                            return
                        }
                        if (method.length > 64 ||
                            payload.toByteArray(Charsets.UTF_8).size > IsolatedV8Protocol.MAX_HOST_CALL_PAYLOAD_BYTES
                        ) {
                            sendHostResponse(hostCallId, null, "HOST_CALL_PAYLOAD_INVALID")
                            return
                        }
                        executor.execute {
                            val response = runCatching { callback(method, payload) }.getOrElse { error ->
                                EtaHostRpc.failure(
                                    "HOST_SERVICE_FAILED",
                                    error.message?.take(240) ?: "host call failed",
                                )
                            }
                            if (response.toByteArray(Charsets.UTF_8).size > IsolatedV8Protocol.MAX_HOST_CALL_RESULT_BYTES) {
                                sendHostResponse(hostCallId, null, "HOST_CALL_RESULT_TOO_LARGE")
                            } else {
                                sendHostResponse(hostCallId, response, null)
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
                runCatching { messenger.send(Message.obtain(null, IsolatedV8Protocol.CANCEL)) }
            }
        }
        if (isCancelled()) throw AgentRunCancelledException()
        if (!IsolatedJsCalls.register(pluginId, generation, callId, cancelCall)) {
            throw PluginException("PLUGIN_DISABLED", "plugin $pluginId is no longer active")
        }
        var workerSlot: IsolatedV8WorkerSlot? = null
        var reusableWorker = false
        try {
            scriptFile.writeBytes(scriptBytes)
            if (!resultFile.exists()) resultFile.createNewFile()
            scriptFd = ParcelFileDescriptor.open(scriptFile, ParcelFileDescriptor.MODE_READ_ONLY)
            resultFd = ParcelFileDescriptor.open(resultFile, ParcelFileDescriptor.MODE_READ_WRITE)
            if (modulesBytes != null) {
                modulesFile.writeBytes(modulesBytes)
                modulesFd = ParcelFileDescriptor.open(modulesFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            val slot = IsolatedV8WorkerPool.acquire(context)
            workerSlot = slot
            val messenger = slot.messenger ?: throw PluginException("SERVICE_UNAVAILABLE", "ISOLATED_SERVICE_BIND_FAILED")
            messengerRef.set(messenger)
            slot.onDeath = {
                if (responseSettled.compareAndSet(false, true)) {
                    failure.set(slot.disconnectedReason ?: "SERVICE_DIED")
                    completed.countDown()
                }
            }
            if (cancelled.get() || responseSettled.get()) {
                runCatching { messenger.send(Message.obtain(null, IsolatedV8Protocol.CANCEL)) }
                throw AgentRunCancelledException()
            }
            if (sent.compareAndSet(false, true)) {
                val request = Message.obtain(null, IsolatedV8Protocol.EXECUTE)
                request.replyTo = replyMessenger
                request.data = Bundle().apply {
                    putParcelable(IsolatedV8Protocol.SCRIPT_FD, scriptFd)
                    putParcelable(IsolatedV8Protocol.RESULT_FD, resultFd)
                    modulesFd?.let { putParcelable(IsolatedV8Protocol.MODULES_FD, it) }
                    putString(IsolatedV8Protocol.ARGUMENTS, argumentsJson)
                    putBoolean(IsolatedV8Protocol.HOST_RPC_ENABLED, hostCallHandler != null)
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
            val deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(IsolatedV8Protocol.EXECUTION_LIMIT_MS + 5_000L)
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
            val error = failure.get()
            // 只有服务正常回包且进程仍存活时才回收连接；超时、取消、服务死亡都丢弃该实例。
            reusableWorker = !slot.dead && error != "PLUGIN_EXECUTION_TIMEOUT" &&
                error != "PLUGIN_DISABLED" && error != "PLUGIN_EXECUTION_CANCELLED" &&
                error != "SERVICE_DIED" && error != "SERVICE_UNAVAILABLE" && error != "SERVICE_BUSY"
            if (error != null) {
                if (error == "PLUGIN_EXECUTION_CANCELLED" || error == "PLUGIN_DISABLED") {
                    throw AgentRunCancelledException()
                }
                throw PluginException(error, "isolated V8 execution failed: $error")
            }
            if (!hasResult.get()) return "null"
            val bytes = FileInputStream(resultFile).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > IsolatedV8Protocol.MAX_RESULT_BYTES) {
                        throw PluginException("RESULT_TOO_LARGE", "isolated V8 result exceeds limit")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } catch (interrupted: InterruptedException) {
            cancelled.set(true)
            reusableWorker = false
            messengerRef.get()?.let { messenger ->
                runCatching { messenger.send(Message.obtain(null, IsolatedV8Protocol.CANCEL)) }
            }
            Thread.currentThread().interrupt()
            throw PluginException("PLUGIN_EXECUTION_CANCELLED", "plugin $pluginId execution was cancelled", interrupted)
        } finally {
            IsolatedJsCalls.remove(pluginId, callId)
            workerSlot?.let { IsolatedV8WorkerPool.release(it, reusableWorker) }
            runCatching { scriptFd?.close() }
            runCatching { resultFd?.close() }
            runCatching { modulesFd?.close() }
            runCatching { scriptFile.delete() }
            runCatching { resultFile.delete() }
            runCatching { modulesFile.delete() }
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
        check(Looper.myLooper() != Looper.getMainLooper()) { "V8 execution must not block the main thread" }
        require(Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(ownerId))
        val scriptBytes = script.toByteArray(Charsets.UTF_8)
        require(IsolatedV8Protocol.validateRequest(scriptBytes, argumentsJson) == null)
        val rpcDir = File(context.cacheDir, "etap-v8-rpc").apply { mkdirs() }
        val token = UUID.randomUUID().toString()
        val callId = token
        val scriptFile = File(rpcDir, "tts-${token.replace("-", "")}.js")
        var scriptFd: ParcelFileDescriptor? = null
        val completed = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        val messengerRef = AtomicReference<Messenger?>()
        val settled = AtomicBoolean(false)
        val sent = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val streamState = EtapTtsStreamProtocol(token, ownerId, generation)
        val callbackWorker = Executors.newSingleThreadExecutor()
        fun sendCancel() {
            val cancel: Message = Message.obtain(null, IsolatedV8Protocol.TTS_CANCEL) as Message
            cancel.data = Bundle().apply {
                putString(IsolatedV8Protocol.STREAM_TOKEN, token)
                putString(IsolatedV8Protocol.STREAM_OWNER, ownerId)
                putLong(IsolatedV8Protocol.STREAM_GENERATION, generation)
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
        if (!IsolatedJsCalls.register(ownerId, generation, callId, cancelCall)) {
            throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
        }
        val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                val data = message.data
                when (message.what) {
                    IsolatedV8Protocol.TTS_CHUNK -> {
                        val chunkToken = data.getString(IsolatedV8Protocol.STREAM_TOKEN)
                        val chunkOwner = data.getString(IsolatedV8Protocol.STREAM_OWNER)
                        val chunkGeneration = data.getLong(IsolatedV8Protocol.STREAM_GENERATION, -1L)
                        val sequence = data.getLong(IsolatedV8Protocol.STREAM_SEQUENCE, -1L)
                        val bytes = data.getByteArray(IsolatedV8Protocol.PCM_BYTES)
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
                                val ack: Message = Message.obtain(null, IsolatedV8Protocol.TTS_ACK) as Message
                                ack.data = Bundle().apply {
                                    putString(IsolatedV8Protocol.STREAM_TOKEN, token)
                                    putString(IsolatedV8Protocol.STREAM_OWNER, ownerId)
                                    putLong(IsolatedV8Protocol.STREAM_GENERATION, generation)
                                    putLong(IsolatedV8Protocol.STREAM_SEQUENCE, sequence)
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
                    IsolatedV8Protocol.TTS_COMPLETE, IsolatedV8Protocol.TTS_ERROR -> {
                        if (data.getString(IsolatedV8Protocol.STREAM_TOKEN) != token ||
                            data.getString(IsolatedV8Protocol.STREAM_OWNER) != ownerId ||
                            data.getLong(IsolatedV8Protocol.STREAM_GENERATION, -1L) != generation
                        ) {
                            failure.compareAndSet(null, "TTS_TERMINAL_PROTOCOL_INVALID")
                        } else if (message.what == IsolatedV8Protocol.TTS_ERROR) {
                            failure.compareAndSet(null, data.getString(IsolatedV8Protocol.ERROR) ?: "TTS_STREAM_FAILED")
                        }
                        if (settled.compareAndSet(false, true)) completed.countDown()
                    }
                }
            }
        })
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                val messenger = Messenger(service)
                messengerRef.set(messenger)
                if (cancelled.get() || settled.get()) return sendCancel()
                if (!sent.compareAndSet(false, true)) return
                val open: Message = Message.obtain(null, IsolatedV8Protocol.TTS_OPEN) as Message
                open.replyTo = replyMessenger
                open.data = Bundle().apply {
                    putString(IsolatedV8Protocol.STREAM_TOKEN, token)
                    putString(IsolatedV8Protocol.STREAM_OWNER, ownerId)
                    putLong(IsolatedV8Protocol.STREAM_GENERATION, generation)
                    putParcelable(IsolatedV8Protocol.SCRIPT_FD, scriptFd)
                    putString(IsolatedV8Protocol.ARGUMENTS, argumentsJson)
                }
                runCatching { messenger.send(open) }.onFailure {
                    failure.set("SERVICE_UNAVAILABLE")
                    settled.set(true)
                    completed.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                failure.compareAndSet(null, "SERVICE_DIED"); settled.set(true); completed.countDown()
            }

            override fun onBindingDied(name: ComponentName) {
                failure.compareAndSet(null, "SERVICE_DIED"); settled.set(true); completed.countDown()
            }

            override fun onNullBinding(name: ComponentName) {
                failure.compareAndSet(null, "SERVICE_UNAVAILABLE"); settled.set(true); completed.countDown()
            }
        }
        var bound = false
        try {
            scriptFile.writeBytes(scriptBytes)
            scriptFd = ParcelFileDescriptor.open(scriptFile, ParcelFileDescriptor.MODE_READ_ONLY)
            bound = context.bindIsolatedService(
                Intent(context, IsolatedV8Service::class.java),
                Context.BIND_AUTO_CREATE,
                isolatedInstanceName(),
                context.mainExecutor,
                connection,
            )
            check(bound) { "ISOLATED_SERVICE_BIND_FAILED" }
            val deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(IsolatedV8Protocol.EXECUTION_LIMIT_MS + 5_000L)
            while (!completed.await(100L, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) { cancelCall(); throw AgentRunCancelledException() }
                if (System.nanoTime() >= deadline) {
                    cancelCall()
                    throw PluginException("PLUGIN_EXECUTION_TIMEOUT", "TTS script exceeded its execution budget")
                }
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
            IsolatedJsCalls.remove(ownerId, callId)
            if (bound) runCatching { context.unbindService(connection) }
            runCatching { scriptFd?.close() }
            runCatching { scriptFile.delete() }
        }
    }

}
