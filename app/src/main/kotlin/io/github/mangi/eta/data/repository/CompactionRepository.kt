package io.github.mangi.eta.data.repository

import android.content.Context

/** 上下文压缩摘要插件接管设置；空串表示使用内置摘要链路。 */
internal object CompactionRepository {
    private const val PREFS = "eta_compaction_settings"
    private const val KEY_PROVIDER = "compaction_plugin_key"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun providerKey(): String {
        val app = appContext ?: return ""
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PROVIDER, "").orEmpty()
    }

    fun setProviderKey(key: String): Boolean {
        val app = appContext ?: return false
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PROVIDER, key.trim())
            .commit()
    }
}
