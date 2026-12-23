package io.github.mangi.eta.agent.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * 通过 NSD/mDNS 找到本机 adbd 广播出来的端口。
 *
 * 无线调试每次开启都会换一个随机端口，所以这一步不是可选的优化：没有发现结果就不知道
 * 该连哪个端口。这里刻意只接受"广播地址属于本机、且该端口在本地确实已被占用"的服务，
 * 这样既能确认它是本机 adbd，也能保证之后用 127.0.0.1 连得上。
 *
 * 用的是 [NsdManager.discoverServices] 而不是 API 34 新推的 registerServiceInfoCallback：
 * 前者只是被标记废弃、并未移除，且这套写法在真机 adbd 上验证过，minSdk 33 也只用一个 API。
 */
internal class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val onPort: (Int) -> Unit,
    private val onLost: () -> Unit = {},
) {

    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)
    private var running = false
    private var registered = false
    private var serviceName: String? = null
    private val discoveryListener = DiscoveryListener()

    fun start() {
        if (running) return
        running = true
        if (registered) return
        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            running = false
            AndroidAgentLogger.warn("AdbMdns start outcome=failed service=$serviceType error=${e::class.java.simpleName}")
        }
    }

    fun stop() {
        if (!running) return
        running = false
        if (!registered) return
        try {
            nsdManager.stopServiceDiscovery(discoveryListener)
        } catch (e: Exception) {
            AndroidAgentLogger.warn("AdbMdns stop outcome=failed service=$serviceType error=${e::class.java.simpleName}")
        }
    }

    /**
     * 外层回调处理刻意不叫 onServiceFound/onServiceLost：内部类里同名方法会优先解析到自己，
     * 真机上就因此无限递归把 App 崩了（StackOverflowError）。
     */
    private fun handleServiceFound(info: NsdServiceInfo) {
        // resolve 在同一台机器上重复注册同一个 listener 会抛异常，所以每个服务单独给一个实例。
        try {
            nsdManager.resolveService(info, ResolveListener())
        } catch (e: Exception) {
            AndroidAgentLogger.warn("AdbMdns resolve outcome=failed name=${info.serviceName} error=${e::class.java.simpleName}")
        }
    }

    private fun handleServiceLost(info: NsdServiceInfo) {
        if (info.serviceName == serviceName) {
            serviceName = null
            onLost()
        }
    }

    private fun handleServiceResolved(resolved: NsdServiceInfo) {
        if (!running) return
        val address = resolved.host?.hostAddress ?: return
        val port = resolved.port
        if (port <= 0) return
        if (!isLocalAddress(address)) return
        if (!isAdbdListeningLocally(port)) return
        serviceName = resolved.serviceName
        onPort(port)
    }

    /** 广播的 IP 必须落在本机某个网卡的地址上，否则这不是本机 adbd 的服务。 */
    private fun isLocalAddress(address: String): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .any { it.hostAddress == address }
    }.getOrDefault(false)

    /** 端口能绑上说明本机没人监听，绑不上（被 adbd 占了）才是我们要连的那个。 */
    private fun isAdbdListeningLocally(port: Int): Boolean = try {
        ServerSocket().use {
            it.bind(InetSocketAddress(LOOPBACK, port), 1)
            false
        }
    } catch (e: IOException) {
        true
    }

    private inner class DiscoveryListener : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            registered = true
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            registered = false
            running = false
            AndroidAgentLogger.warn("AdbMdns discovery outcome=failed service=$serviceType code=$errorCode")
        }

        override fun onDiscoveryStopped(serviceType: String) {
            registered = false
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            AndroidAgentLogger.warn("AdbMdns discovery_stop outcome=failed service=$serviceType code=$errorCode")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            this@AdbMdns.handleServiceFound(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            this@AdbMdns.handleServiceLost(serviceInfo)
        }
    }

    private inner class ResolveListener : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            AndroidAgentLogger.warn("AdbMdns resolve outcome=failed name=${serviceInfo.serviceName} code=$errorCode")
        }

        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            this@AdbMdns.handleServiceResolved(serviceInfo)
        }
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        private const val LOOPBACK = "127.0.0.1"

        /** 配对成功后 adbd 监听的就是本回环地址上的随机端口，直接用它当连接目标。 */
        const val CONNECT_HOST = LOOPBACK
    }
}
