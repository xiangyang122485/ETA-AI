package io.github.mangi.eta.plugin

import android.content.Context
import java.net.URI

/**
 * GitHub 下载加速：只改写真实的 GitHub 下载域名，其它请求保持直连。
 * 前缀列表来自 2026-12-30 实测可用且内容一致的公共镜像，可按顺序回退，全部失败后回退直连。
 */
object GitHubDownloadMirror {
    private const val PREFS_NAME = "eta_plugin_download_mirror"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PREFIXES = "prefixes"

    val builtInPrefixes: List<String> = listOf(
        "https://ghproxy.net/",
        "https://gh-proxy.com/",
        "https://ghproxy.imciel.com/",
        "https://gh-proxy.org/",
        "https://gh.dpik.top/",
        "https://ghproxy.vip/",
    )

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var prefixes: List<String> = builtInPrefixes

    fun initialize(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        enabled = prefs.getBoolean(KEY_ENABLED, false)
        val stored = prefs.getString(KEY_PREFIXES, null)
        prefixes = sanitizePrefixes(stored?.lines().orEmpty()).ifEmpty { builtInPrefixes }
    }

    fun isEnabled(context: Context): Boolean {
        initializeIfNeeded(context)
        return enabled
    }

    /** 进程内初始化后的当前开关，离线请求客户端不必每次都带 Context。 */
    fun isEnabled(): Boolean = enabled

    fun currentPrefixes(context: Context): List<String> {
        initializeIfNeeded(context)
        return prefixes
    }

    fun setEnabled(context: Context, value: Boolean) {
        initializeIfNeeded(context)
        enabled = value
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun setPrefixes(context: Context, values: List<String>) {
        initializeIfNeeded(context)
        val cleaned = sanitizePrefixes(values).ifEmpty { builtInPrefixes }
        prefixes = cleaned
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PREFIXES, cleaned.joinToString("\n")).apply()
    }

    fun sanitizePrefixes(values: List<String>): List<String> = values
        .map { it.trim().trimEnd('/') + "/" }
        .filter { value ->
            value.startsWith("https://") && runCatching { URI(value).host }.getOrNull()?.isNotBlank() == true
        }
        .distinct()

    fun urlCandidates(url: String): List<String> {
        if (!enabled || !isGitHubDownloadUrl(url)) return listOf(url)
        val current = prefixes
        if (current.isEmpty()) return listOf(url)
        return current.map { prefix -> prefix + url } + url
    }

    fun isGitHubDownloadUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        return host == "github.com" ||
            host == "raw.githubusercontent.com" ||
            host == "objects.githubusercontent.com" ||
            host == "codeload.github.com" ||
            host.endsWith(".githubusercontent.com")
    }

    private fun initializeIfNeeded(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_ENABLED) && prefixes === builtInPrefixes && !enabled) {
            initialize(context)
        }
    }
}
