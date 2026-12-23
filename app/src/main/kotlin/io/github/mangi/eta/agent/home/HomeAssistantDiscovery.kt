package io.github.mangi.eta.agent.home

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.Collections
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Home Assistant 在局域网里用 Zeroconf 广播 `_home-assistant._tcp`，
 * 官方 App 就是这样找到实例的。Android 的系统 DNS 通常解析不了 `.local`，
 * 所以这里直接问 NsdManager，拿到真实 IP 与端口，避免用户手填 `homeassistant.local` 后一直失败。
 */
internal object HomeAssistantDiscovery {
    private const val SERVICE_TYPE = "_home-assistant._tcp"
    private const val DEFAULT_TIMEOUT_MS = 6000L

    data class Instance(
        val name: String,
        val host: String,
        val port: Int,
        val url: String,
    )

    suspend fun discover(
        context: Context,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<Instance> = withContext(Dispatchers.IO) {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return@withContext emptyList()
        val found = Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                found += serviceInfo
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { nsd.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        val started = runCatching {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.isSuccess
        if (!started) return@withContext emptyList()
        delay(timeoutMs)
        runCatching { nsd.stopServiceDiscovery(listener) }

        val snapshot = synchronized(found) { found.toList() }
        val instances = LinkedHashMap<String, Instance>()
        // 逐个解析，避免并发 resolve 触发 FAILURE_ALREADY_ACTIVE。
        for (info in snapshot) {
            val resolved = runCatching { resolve(nsd, info) }.getOrNull() ?: continue
            val host = resolved.host?.hostAddress ?: continue
            val port = resolved.port
            if (port <= 0) continue
            val key = "$host:$port"
            if (key !in instances) {
                instances[key] = Instance(
                    name = resolved.serviceName.ifBlank { host },
                    host = host,
                    port = port,
                    url = "http://$host:$port",
                )
            }
        }
        instances.values.toList()
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { continuation ->
            var resumed = false
            fun finish(result: NsdServiceInfo?) {
                if (!resumed && continuation.isActive) {
                    resumed = true
                    continuation.resume(result)
                }
            }
            runCatching {
                nsd.resolveService(
                    info,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            finish(null)
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            finish(serviceInfo)
                        }
                    },
                )
            }.onFailure { finish(null) }
        }
}
