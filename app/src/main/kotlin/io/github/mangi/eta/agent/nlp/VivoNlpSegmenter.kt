package io.github.mangi.eta.agent.nlp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * vivo 系统分词服务（com.vivo.aiservice 的 NlpService）客户端。
 *
 * 这是未公开的内部接口：2026-11-30 真机探针实测普通第三方应用无钥匙可绑定，
 * 交易 6 对 "sgement" 返回词表（源于系统接口探测记录）。
 * 没有文档就没有兼容承诺，系统随时可能改掉它，所以这里只做检索增强：
 * 任何失败（绑不上、超时、返回形状不对、整句覆盖不齐）一律回 null，
 * 调用方退回二字组分词，不报错、不重试轰炸（失败后有一个冷却窗口）。
 */
internal object VivoNlpSegmenter {

    private const val SERVICE_PACKAGE = "com.vivo.aiservice"
    private const val SERVICE_CLASS = "com.vivo.aiservice.nlp.NlpService"
    private const val SERVICE_ACTION = "com.vivo.aiservice.action.NLP_SERVICE"
    private const val DESCRIPTOR = "com.vivo.aiservice.nlp.INLPRequestNew"

    /** parseTextFast 的交易码；探针实测 6 对 "sgement" 返回 code=0 和词表。 */
    private const val TRANSACTION_PARSE_TEXT_FAST = 6

    /** 冷启动 aiservice 可能要绑一会儿，给足但封顶：整条链路仍在工具线程上，不占主线程。 */
    private const val BIND_TIMEOUT_MILLIS = 1_500L
    private const val TRANSACT_TIMEOUT_MILLIS = 1_000L

    /** 失败后的冷却窗口：服务坏了或版本改了，反复绑只是白白给每次检索加延迟。 */
    private const val FAILURE_COOLDOWN_MILLIS = 60_000L

    @Volatile
    private var lastFailureElapsed = 0L

    /** 首次成功打一条 info：release 包里 debug 被整体剥掉，没有这条就没法真机取证。 */
    @Volatile
    private var loggedFirstSuccess = false

    /**
     * 给检索用的查询整词表；拿不到就回 null，调用方退回默认二字组。
     *
     * 主线程直接回 null：绑定回调投递在 main looper，主线程等 latch 是自己锁死自己。
     */
    fun queryWords(context: Context?, query: String): List<String>? {
        if (context == null || query.isBlank()) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        if (inCooldown()) return null
        if (!servicePresent(context)) return null
        val raw = segment(context, query)
        if (raw == null) {
            markFailure()
            AndroidAgentLogger.warn("vivo-nlp: segment failed, fall back to bigrams (query ${query.length} chars)")
            return null
        }
        val words = normalize(raw)
        // 覆盖不齐说明服务对这句的处理不是"切分"（改字、丢词、返回了别的结构），
        // 宁可用保守的二字组，也不拿一份对不上账的词表去收窄检索。
        if (!coversQuery(query, words)) {
            markFailure()
            AndroidAgentLogger.warn("vivo-nlp: words do not cover query, fall back to bigrams")
            return null
        }
        if (!loggedFirstSuccess) {
            loggedFirstSuccess = true
            AndroidAgentLogger.info("vivo-nlp: segmented into ${words.size} words (first success)")
        }
        AndroidAgentLogger.debug { "vivo-nlp: segmented into ${words.size} words" }
        return words
    }

    /** 设备上的系统分词服务在不在。非 vivo 机器上是 false，能力表里就不该出现这一项。 */
    fun servicePresent(context: Context): Boolean = runCatching {
        context.packageManager.resolveService(
            Intent(SERVICE_ACTION).setComponent(ComponentName(SERVICE_PACKAGE, SERVICE_CLASS)),
            0,
        ) != null
    }.getOrDefault(false)

    private fun inCooldown(): Boolean =
        lastFailureElapsed > 0 && SystemClock.elapsedRealtime() - lastFailureElapsed < FAILURE_COOLDOWN_MILLIS

    private fun markFailure() {
        lastFailureElapsed = SystemClock.elapsedRealtime()
    }

    private fun segment(context: Context, text: String): List<String>? {
        val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(SERVICE_PACKAGE, SERVICE_CLASS))
        val connected = CountDownLatch(1)
        val binderRef = AtomicReference<IBinder>(null)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                binderRef.set(service)
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = connected.countDown()
            override fun onBindingDied(name: ComponentName) = connected.countDown()
            override fun onNullBinding(name: ComponentName) = connected.countDown()
        }
        val requested = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!requested) return null
        return try {
            if (!connected.await(BIND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) return null
            val binder = binderRef.get() ?: return null
            transactWithDeadline(binder, text, context.packageName)
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    /** transact 本身没有超时参数：挂死的对端会扣住调用线程，所以另起线程等 deadlines。 */
    private fun transactWithDeadline(binder: IBinder, text: String, callerPackage: String): List<String>? {
        val result = AtomicReference<List<String>?>(null)
        val done = CountDownLatch(1)
        val worker = Thread({
            result.set(runCatching { transact(binder, text, callerPackage) }.getOrNull())
            done.countDown()
        }, "vivo-nlp-transact")
        worker.isDaemon = true
        worker.start()
        if (!done.await(TRANSACT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) return null
        return result.get()
    }

    /** 写入顺序照抄实测通过的探针（NlpProbeActivity.fastCall）：字段错位服务会直接回非零码。 */
    private fun transact(binder: IBinder, text: String, callerPackage: String): List<String>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(text)
            data.writeString("eta")
            data.writeString(callerPackage)
            data.writeString("sgement")
            data.writeString("")
            data.writeString("ner")
            if (!binder.transact(TRANSACTION_PARSE_TEXT_FAST, data, reply, 0)) return null
            reply.readException()
            if (reply.readInt() != 0) return null
            val out = ArrayList<String>()
            reply.readStringList(out)
            if (out.isEmpty()) null else out
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** 有的实现把整串带分隔符塞回一个元素：切成真实词表，空串剔除。 */
    private fun normalize(raw: List<String>): List<String> =
        raw.flatMap { it.split(' ', '\t', '，', ',').filter { piece -> piece.isNotBlank() } }

    /**
     * 词表必须原样覆盖查询里的全部文字字符（大小写无关）：
     * 多字少字都算服务没按 "sgement" 的口径回答，退回默认分词。
     */
    internal fun coversQuery(query: String, words: List<String>): Boolean {
        if (words.isEmpty()) return false
        val fromQuery = query.lowercase().filter { it.isLetterOrDigit() }.toList().sorted()
        val fromWords = words.joinToString("").lowercase().filter { it.isLetterOrDigit() }.toList().sorted()
        return fromQuery == fromWords
    }
}
