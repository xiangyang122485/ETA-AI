package io.github.mangi.eta.ui.screens.device

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class LanService(
    val name: String,
    val kind: String,
    val host: String,
    val port: Int,
)

private val SERVICE_TYPES = listOf(
    "_home-assistant._tcp" to "Home Assistant",
    "_esphomelib._tcp" to "ESPHome",
    "_hap._tcp" to "HomeKit",
    "_matter._tcp" to "Matter",
    "_ipp._tcp" to "IPP",
    "_ipps._tcp" to "IPP (TLS)",
    "_printer._tcp" to "LPD",
    "_pdl-datastream._tcp" to "JetDirect",
    "_googlecast._tcp" to "Google Cast",
    "_airplay._tcp" to "AirPlay",
)

/**
 * 局域网 mDNS 发现：只找 HA、打印机、投屏这类标准服务，不扫描端口、不探测私有协议。
 */
@Composable
internal fun LanDiscoveryScreen(
    onBack: () -> Unit,
    onConnectHomeAssistant: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val nsd = remember(context) {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    var results by remember { mutableStateOf(emptyList<LanService>()) }
    var scanning by remember { mutableStateOf(false) }
    var scanToken by remember { mutableStateOf(0) }
    val activeListeners = remember { mutableListOf<NsdManager.DiscoveryListener>() }

    DisposableEffect(Unit) {
        onDispose {
            activeListeners.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }
        }
    }

    LaunchedEffect(scanToken) {
        val manager = nsd ?: return@LaunchedEffect
        scanning = true
        results = emptyList()
        val found = ConcurrentHashMap<String, LanService>()
        activeListeners.clear()

        SERVICE_TYPES.forEach { (type, kind) ->
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    found.remove(keyOf(serviceInfo, kind))
                    results = found.values.sortedWith(compareBy({ it.kind }, { it.name }))
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    runCatching {
                        manager.resolveService(
                            serviceInfo,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(
                                    info: NsdServiceInfo,
                                    errorCode: Int,
                                ) = Unit

                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    val host = info.hostAddresses
                                        .firstOrNull()
                                        ?.hostAddress
                                        ?: return
                                    found[keyOf(info, kind)] = LanService(
                                        name = info.serviceName ?: host,
                                        kind = kind,
                                        host = host,
                                        port = info.port,
                                    )
                                    results = found.values.sortedWith(
                                        compareBy({ it.kind }, { it.name }),
                                    )
                                }
                            },
                        )
                    }
                }
            }
            activeListeners += listener
            runCatching {
                manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }

        delay(5_000)
        activeListeners.forEach { runCatching { manager.stopServiceDiscovery(it) } }
        scanning = false
    }

    ScaffoldPage(title = stringResource(R.string.lan_discovery_title), onBack = onBack) {
        item(key = "intro") {
            Text(
                text = stringResource(R.string.lan_discovery_summary),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
        }
        item(key = "scan") {
            EtaTextButton(
                text = stringResource(
                    if (scanning) {
                        R.string.lan_discovery_scanning
                    } else {
                        R.string.lan_discovery_rescan
                    },
                ),
                onClick = { if (!scanning) scanToken += 1 },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
        if (!scanning && results.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.lan_discovery_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
                )
            }
        }
        results.groupBy { it.kind }.forEach { (kind, list) ->
            item(key = "title_$kind") {
                EtaPreferenceGroupTitle(kind)
            }
            item(key = "group_$kind") {
                EtaPreferenceGroup {
                    list.forEachIndexed { index, service ->
                        if (index > 0) EtaPreferenceDivider()
                        val address = "${service.host}:${service.port}"
                        EtaArrowPreference(
                            title = service.name,
                            summary = if (kind == "Home Assistant") {
                                "$address · ${context.getString(R.string.lan_discovery_ha_action)}"
                            } else {
                                address
                            },
                            onClick = {
                                if (kind == "Home Assistant") {
                                    onConnectHomeAssistant("http://$address")
                                } else {
                                    clipboard.setText(AnnotatedString(address))
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.lan_discovery_copied),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        )
                    }
                }
            }
        }
        item(key = "hint") {
            Text(
                text = stringResource(R.string.lan_discovery_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
        }
    }
}

private fun keyOf(info: NsdServiceInfo, kind: String): String {
    val host = info.hostAddresses.firstOrNull()?.hostAddress.orEmpty()
    return "$kind|${info.serviceName}|$host:${info.port}"
}
