package io.github.mangi.eta.agent.adb

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class AdbAccessStatus {
    DISABLED,
    SEARCHING,
    PAIRING,
    PAIR_FAILED,
    NEEDS_PAIRING,
    UNAVAILABLE,
    CONNECTING,
    CONNECTED,
    NEEDS_AUTHORIZE,
    DISCONNECTED,
    FAILED,
}

internal data class AdbAccessState(
    val enabled: Boolean = false,
    val status: AdbAccessStatus = AdbAccessStatus.DISABLED,
    val endpoint: String = "",
    val deviceLabel: String = "",
    /** 连接成功后实测到的执行身份；命令结果要能说明"这条是谁跑的"。 */
    val principal: String = "",
    val detail: String = "",
    val isBusy: Boolean = false,
) {
    val isConnected: Boolean get() = status == AdbAccessStatus.CONNECTED

    /** 逐字段合并：给了新值的换掉，没给的保持现状。见 [AdbAccess.set] 为什么必须在 CAS 里做。 */
    fun mergedWith(
        status: AdbAccessStatus? = null,
        endpoint: String? = null,
        principal: String? = null,
        detail: String? = null,
        isBusy: Boolean? = null,
    ): AdbAccessState = copy(
        status = status ?: this.status,
        endpoint = endpoint ?: this.endpoint,
        principal = principal ?: this.principal,
        detail = detail ?: this.detail,
        isBusy = isBusy ?: this.isBusy,
    )
}

/**
 * adb 执行入口：显式开启后自己发现本机 adbd 端口、建长连接，并把过程收敛成状态。
 *
 * 关闭状态下这里对手机是零影响——不生成密钥、不打开 KeyStore、不发 mDNS 查询，
 * 只有用户明确打开开关才做这些有副作用的事。
 */
internal object AdbAccess {
    private const val PREFERENCES = "eta_adb_access"
    private const val ENABLED = "enabled"
    private const val DISCOVERY_TIMEOUT_MS = 15_000L
    private const val PAIR_DISCOVERY_TIMEOUT_MS = 30_000L
    private const val PROBE_TIMEOUT_MS = 15_000L
    private const val PROBE_MAX_OUTPUT = 256

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val mutableState = MutableStateFlow(AdbAccessState())
    val state: StateFlow<AdbAccessState> = mutableState.asStateFlow()

    private var preferences: SharedPreferences? = null
    private var hostContext: Context? = null
    private var key: AdbKey? = null
    private var session: AdbSession? = null
    /** 正在跑的发现/连接任务；连点开关时复用它，避免排队抢锁。 */
    private var connectJob: Job? = null

    /** 上次开始连接的时刻；前台自动重连用它做节流，避免每次回到应用都白等一次 15 秒发现。 */
    @Volatile private var lastAttemptAt = 0L

    val isEnabled: Boolean get() = mutableState.value.enabled
    val isConnected: Boolean get() = mutableState.value.isConnected

    /** 只读开关，不做任何有副作用的初始化。 */
    fun initialize(context: Context) {
        hostContext = context.applicationContext
        val enabled = preferences(context).getBoolean(ENABLED, false)
        mutableState.value = AdbAccessState(enabled = enabled)
        if (enabled) retry()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
        if (enabled) {
            mutableState.update { it.copy(enabled = true) }
            retry()
        } else {
            // 主线程只翻转开关与展示状态，收 socket / 等锁都放到后台：
            // 连接/发现过程持有 lock 最长 15–30 秒，在这里同步取锁会把 UI 线程按死，
            // 用户看到的就是"关掉无线调试后再点开关，页面卡住或直接闪退"。
            mutableState.value = AdbAccessState(enabled = false)
            scope.launch { releaseBlocking("已关闭 adb 执行身份", requireDisabled = true) }
        }
    }

    /** 重新发现端口并连接；无线调试每次开启都会换端口，所以这一步省不掉。 */
    fun retry(): Job {
        // 连点开关/无障碍回连会叠出多条发现任务，它们抢同一把锁、各自连一次；在飞的任务还没结束就复用。
        connectJob?.takeIf { it.isActive }?.let { return it }
        return scope.launch { connectBlocking() }.also { connectJob = it }
    }

    /**
     * 回到前台时补一次连接：进程还活着但会话已断，原来只有冷启动才会重连。
     * 20 秒内试过就不重复，避免每次从设置页回来都挂起一次端口发现。
     */
    fun autoReconnect() {
        if (!isEnabled || isConnected) return
        if (connectJob?.isActive == true) return
        if (SystemClock.elapsedRealtime() - lastAttemptAt < 20_000) return
        retry()
    }

    /**
     * 用手机"配对设备"给出的 6 位码，把本机的 adb 公钥登记进 adbd。
     *
     * 无 Root 的机器上 adbd 只认已登记的 key：陌生 key 会在 TLS 阶段直接被拒
     * （SSLV3_ALERT_CERTIFICATE_UNKNOWN），所以这一步是启用执行身份的前置条件。
     * 配对码和它的端口只在手机那个对话框开着的时候有效。
     */
    fun pair(code: String): Job = scope.launch { pairBlocking(code) }

    /** 配对成功后立刻接着连一次，让用户在一个动作里看到最终状态。 */
    private fun pairBlocking(rawCode: String): Boolean {
        val context = hostContext ?: return false
        val code = adbPairCodeOf(rawCode) ?: run {
            set(detail = "配对码需要 6 位纯数字", isBusy = false)
            return false
        }
        set(status = AdbAccessStatus.PAIRING, isBusy = true, detail = "")
        return runCatching {
            val port = discoverPort(context, AdbMdns.TLS_PAIRING, PAIR_DISCOVERY_TIMEOUT_MS) {
                "没找到配对端口，请在系统设置里打开\"无线调试\"→\"配对设备\"并保持那个页面"
            }
            // 与命令执行共用一把锁：配到一半被重连插进来，adbd 那边两条 TLS 会互相踢。
            synchronized(lock) {
                AdbPairingClient(AdbMdns.CONNECT_HOST, port, code, adbKey(context).identity).use { it.start() }
            }
        }.fold(
            onSuccess = {
                AndroidAgentLogger.info("Agent adb pairing outcome=paired")
                connectBlocking()
                mutableState.value.isConnected
            },
            onFailure = { error ->
                fail(adbPairingStatusFor((error as? AdbException)?.code.orEmpty()), describe(error), error)
                false
            },
        )
    }

    /** 执行身份被关掉之外的断开：连接留给下一次 acquire 现场重建。 */
    fun disconnect() {
        scope.launch { releaseBlocking("连接已释放，执行命令时会重新发现端口并重连") }
    }

    /**
     * 给命令执行器用：优先复用现有连接，连接已经死了就当场重连一次。
     *
     * 返回 null 只有一种含义——当前没开启这个身份。调用方必须显式处理，
     * 不能悄悄退回普通身份去跑特权命令。
     */
    fun acquireSession(): AdbSession? = synchronized(lock) {
        if (!isEnabled) return null
        session?.takeIf { it.isAlive }?.let { return it }
        connectBlocking()
        session?.takeIf { it.isAlive }
    }
    /** 未开启或连不上时返回带错误码的结果，让工具拿到明确说法而不是异常。 */
    fun execute(
        command: String,
        timeoutMillis: Long = AdbSession.DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = AdbSession.DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): AdbSession.Result {
        val active = acquireSession() ?: return AdbSession.Result.failed(
            unavailableCode(),
            if (isEnabled) "adb 连接不可用：${state.value.detail}" else "adb 执行身份未开启",
        )
        return active.execute(command, timeoutMillis, maxOutputBytes, input)
    }

    /** 与 [execute] 同一条连接，但 stdout 保持字节；PNG 之类经 UTF-8 往返就毁了。 */
    fun executeBytes(
        command: String,
        timeoutMillis: Long = AdbSession.DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = AdbSession.DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): AdbSession.ByteResult {
        val active = acquireSession() ?: return AdbSession.ByteResult.failed(
            unavailableCode(),
            if (isEnabled) "adb 连接不可用：${state.value.detail}" else "adb 执行身份未开启",
        )
        return active.executeBytes(command, timeoutMillis, maxOutputBytes, input)
    }

    /**
     * 连不上时按最后一次连接失败的结论给码。
     *
     * 配对/授权失效与单纯连不上是两种处置：前者要人拿配对码去登记，后者只要开无线调试。
     * 以前一律报 ADB_UNREACHABLE，工具层就把"配对掉了"说成"连不上"，人也无从修。
     */
    private fun unavailableCode(): String = when (state.value.status) {
        AdbAccessStatus.NEEDS_PAIRING -> AdbException.CODE_KEY_UNTRUSTED
        AdbAccessStatus.NEEDS_AUTHORIZE -> AdbException.CODE_AUTH_DENIED
        else -> AdbException.CODE_UNREACHABLE
    }

    /**
     * 一次完整的"发现端口 + 连接 + 自证身份"，成功才把连接存下来复用。
     *
     * 整段都在 [lock] 里：UI 的"重试"和工具的执行可能同时进来，两条并发各建一条
     * socket 会互相把对方的 session 关掉。命令因此串行，这正是单连接复用想要的效果。
     */
    private fun connectBlocking(): AdbSession? = synchronized(lock) {
        if (!isEnabled) return null
        val context = hostContext ?: return null
        lastAttemptAt = SystemClock.elapsedRealtime()
        set(status = AdbAccessStatus.SEARCHING, isBusy = true, detail = "")
        // 重连前先收掉旧连接：两条 TLS 同时挂着时 adbd 只认最新那条，
        // 旧连接就成了"界面显示已连接、实际已断"的来源。
        runCatching { session?.close() }
        session = null
        val port = try {
            discoverConnectPort(context)
        } catch (e: Throwable) {
            return fail(AdbAccessStatus.UNAVAILABLE, describe(e), e)
        }
        set(status = AdbAccessStatus.CONNECTING)
        val connected = try {
            AdbSession.connect(AdbMdns.CONNECT_HOST, port, adbKey(context).identity)
        } catch (e: AdbException) {
            return fail(adbStatusFor(e.code), describe(e), e)
        } catch (e: Throwable) {
            return fail(AdbAccessStatus.FAILED, describe(e), e)
        }
        val probe = runCatching { connected.execute("id -u", PROBE_TIMEOUT_MS, PROBE_MAX_OUTPUT) }
            .getOrNull()
        if (probe == null || !probe.ok) {
            runCatching { connected.close() }
            val detail = probe?.let { "连接后自检失败：[${it.errorCode}] ${it.stderr.trim()}" }
                ?: "连接后自检异常"
            return fail(AdbAccessStatus.FAILED, detail)
        }
        // 发现/连接期间用户可能已经关掉了开关：这条连接不能再写回状态，也不能留着。
        if (!isEnabled) {
            runCatching { connected.close() }
            return null
        }
        val principal = adbPrincipalOf(probe.stdout)
        val label = deviceLabelOf(connected.remoteBanner)
        // 先挂断线通知再写回状态：连上后又立刻被系统踢掉的窗口期里，界面也不能停在"已连接"。
        connected.onTerminated { onSessionTerminated(connected) }
        session = connected
        mutableState.value = AdbAccessState(
            enabled = true,
            status = AdbAccessStatus.CONNECTED,
            endpoint = "${AdbMdns.CONNECT_HOST}:$port",
            deviceLabel = label,
            principal = principal,
            detail = "",
            isBusy = false,
        )
        AndroidAgentLogger.info("Agent adb access outcome=connected port=$port principal=$principal label=${label.take(40)}")
        connected
    }

    /** 无线 adbd 的端口随机且每次重连都换，所以只能现场问 mDNS，不能记下来复用。 */
    private fun discoverConnectPort(context: Context): Int = discoverPort(
        context,
        AdbMdns.TLS_CONNECT,
        DISCOVERY_TIMEOUT_MS,
    ) { "没找到本机无线调试的 adbd 端口，请在系统设置里开启\"无线调试\"" }

    private fun discoverPort(
        context: Context,
        serviceType: String,
        timeoutMs: Long,
        missingHint: () -> String,
    ): Int {
        loopbackDiscoveryFailure(LocalNetworkPermission.accessState(context))?.let {
            throw AdbException(it, AdbException.CODE_UNREACHABLE)
        }
        val found = LinkedBlockingQueue<Int>()
        val mdns = AdbMdns(context, serviceType, onPort = { found.offer(it) })
        mdns.start()
        try {
            return found.poll(timeoutMs, TimeUnit.MILLISECONDS)
                ?: throw AdbException(missingHint(), AdbException.CODE_UNREACHABLE)
        } finally {
            mdns.stop()
        }
    }

    private fun adbKey(context: Context): AdbKey = synchronized(lock) {
        key ?: AdbKey(context).also { key = it }
    }

    private fun fail(status: AdbAccessStatus, detail: String, error: Throwable? = null): Nothing? {
        releaseBlocking(detail, status = status)
        AndroidAgentLogger.warn("Agent adb access outcome=failed status=$status detail=${detail.take(400)}")
        if (error != null) AndroidAgentLogger.error("Agent adb access failure chain", error)
        return null
    }

    private fun releaseBlocking(
        detail: String,
        status: AdbAccessStatus = AdbAccessStatus.DISCONNECTED,
        requireDisabled: Boolean = false,
    ) {
        synchronized(lock) {
            // 关开关后被用户立刻又打开：这条释放已经过期，不能把新连接的状态清掉。
            if (requireDisabled && isEnabled) return
            runCatching { session?.close() }
            session = null
            set(status = status, endpoint = "", principal = "", detail = detail, isBusy = false)
        }
    }

    /**
     * 读循环发现对端断开时，把界面状态同步成真实结论。
     *
     * 只认当前这条 session：重连时旧连接的迟到通知不能把新连接的状态清掉。
     */
    private fun onSessionTerminated(closed: AdbSession) {
        synchronized(lock) {
            if (session !== closed) return
            session = null
            if (!isEnabled) return
            set(
                status = AdbAccessStatus.DISCONNECTED,
                endpoint = "",
                principal = "",
                detail = "连接已被系统断开，可点重连",
            )
        }
        AndroidAgentLogger.warn("Agent adb access outcome=terminated")
    }

    /**
     * 状态合并必须一次做完：这里原来先读 `mutableState.value` 再整体写回，
     * 而写这条状态的线程不止一个——连接/释放走 `lock`，配对那条（`pairBlocking`）不走。
     * 交错起来会整份丢更新：最典型的是配对线程把 `isBusy=true` 写在 `release` 之后，
     * 界面上那个"正在连接"的转圈就再也停不下来，而设备侧其实早就断了。
     */
    private fun set(
        status: AdbAccessStatus? = null,
        endpoint: String? = null,
        principal: String? = null,
        detail: String? = null,
        isBusy: Boolean? = null,
    ) {
        mutableState.update {
            it.mergedWith(
                status = status,
                endpoint = endpoint,
                principal = principal,
                detail = detail,
                isBusy = isBusy,
            )
        }
    }

    private fun describe(error: Throwable): String = generateSequence(error) { it.cause }
        // Conscrypt 的 TLS 错误正文里带换行，logd 会把它拆成多条、还会截断，压成一行才留得住细节。
        .joinToString(" <- ") {
            val code = (it as? AdbException)?.let { adb -> "[${adb.code}] " } ?: ""
            "$code${it::class.java.simpleName} ${it.message?.replace('\n', ' ')?.trim() ?: ""}"
        }
        .take(500)

    private fun preferences(context: Context): SharedPreferences = synchronized(lock) {
        preferences ?: context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .also { preferences = it }
    }
}

/**
 * Android 17 起 NsdManager 发 mDNS 要「局域网访问」运行时权限；没有权限时发现一定会超时，
 * 不能让它落成「无线调试没开」——那会把我们没权限说成他没开功能。
 */
internal fun loopbackDiscoveryFailure(state: LocalNetworkPermission.AccessState): String? =
    if (state == LocalNetworkPermission.AccessState.DENIED) {
        "系统还没有授予 Eta「局域网访问」，收不到无线调试的 mDNS 广播（这不是无线调试没开）；" +
            "请先在权限检查里授予「局域网访问」，再回来重试"
    } else {
        null
    }

/** 授权类失败要在 UI 上引导用户去手机上点确认，其他失败只需要把错误如实显示出来。 */
internal fun adbStatusFor(errorCode: String): AdbAccessStatus = when (errorCode) {
    AdbException.CODE_KEY_UNTRUSTED -> AdbAccessStatus.NEEDS_PAIRING
    AdbException.CODE_AUTH_DENIED, AdbException.CODE_NO_KEY -> AdbAccessStatus.NEEDS_AUTHORIZE
    AdbException.CODE_UNREACHABLE -> AdbAccessStatus.UNAVAILABLE
    // 配对失败的正文由 AdbPairingClient 按形状给（码不一致/包头不合规/通道被关），这里只负责把它
    // 归到"配对失败："这一行下，不再另外编一句结论——以前 `start()` 只回一个布尔，三种形状
    // 出来都是同一句"手机拒绝了这次配对：配对码可能已经过期"，而码输错时让人重开页面毫无用处。
    AdbException.CODE_PAIRING_FAILED -> AdbAccessStatus.PAIR_FAILED
    else -> AdbAccessStatus.FAILED
}

/**
 * 配对这一步的失败归到哪个状态。
 *
 * 与 [adbStatusFor] 分开是因为兜底方向相反：连接路径上认不出的错误如实显示成"连接失败"，
 * 而配对路径上用户刚按的是「配对」，不带 ADB 码的异常（ConnectException、IOException）
 * 也必须留在"配对失败："这一行下，否则会把人引去查连接，而他要做的是核对页面上的 6 位数字。
 */
internal fun adbPairingStatusFor(errorCode: String): AdbAccessStatus = when (errorCode) {
    AdbException.CODE_UNREACHABLE -> AdbAccessStatus.UNAVAILABLE
    AdbException.CODE_AUTH_DENIED, AdbException.CODE_NO_KEY -> AdbAccessStatus.NEEDS_AUTHORIZE
    else -> AdbAccessStatus.PAIR_FAILED
}

/** adbd 的横幅形如 `device::ro.product.name=TESTDEV;ro.product.model=...;features=...`，从中挑一个能认出来的名字。 */
internal fun deviceLabelOf(banner: String): String {
    if (banner.isBlank()) return ""
    val properties = banner.substringAfter("::", banner)
        .split(';')
        .mapNotNull { entry ->
            val key = entry.substringBefore('=').trim()
            val value = entry.substringAfter('=', "").trim()
            if (key.contains('.') && value.isNotEmpty()) key to value else null
        }
        .toMap()
    return listOf("ro.product.marketname", "ro.product.model", "ro.product.name")
        .firstNotNullOfOrNull { properties[it] }
        .orEmpty()
}

/** adbd 起来时几乎总是 2000（shell），但被 root 过的 ROM 会回 0，得如实报出去。 */
internal fun adbPrincipalOf(idOutput: String): String {
    val uid = idOutput.trim().toIntOrNull() ?: return ""
    return if (uid == 0) "uid=0(root)" else "uid=$uid(shell)"
}

/**
 * 配对码只接受 6 位纯数字；界面上带空格的输入（"123 456"）在这里归一。
 * 长度不对就返回 null，让调用方给出提示而不是把残缺的码发给 adbd。
 */
internal fun adbPairCodeOf(raw: String): String? = raw.filter { it.isDigit() }.takeIf { it.length == 6 }
