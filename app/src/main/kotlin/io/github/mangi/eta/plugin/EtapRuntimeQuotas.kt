package io.github.mangi.eta.plugin

/** 单个运行时档位的 ETAP 包体配额；公共安全上限另由加载器统一兜底。 */
internal data class EtapRuntimeQuota(
    val runtime: PluginRuntime,
    val maxArchiveBytes: Long,
    val maxExpandedBytes: Int,
    val maxScriptBytes: Int,
    val maxEntries: Int,
)

/**
 * ETAP 分层配额：标准插件统一使用 V8 档，脚本、整包与解压载荷分开计数。
 * 后续运行时/执行环境大载荷继续走独立 artifact 配额，不占用脚本额度。
 */
internal object EtapRuntimeQuotas {
    val V8 = EtapRuntimeQuota(
        runtime = PluginRuntime.V8,
        maxArchiveBytes = 128L * 1024 * 1024,
        maxExpandedBytes = 256 * 1024 * 1024,
        maxScriptBytes = 16 * 1024 * 1024,
        maxEntries = 16384,
    )

    fun forRuntime(runtime: PluginRuntime): EtapRuntimeQuota = when (runtime) {
        PluginRuntime.V8 -> V8
        else -> throw IllegalArgumentException("ETAP_RUNTIME_UNSUPPORTED")
    }
}
