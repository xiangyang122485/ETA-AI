package io.github.mangi.eta.data.repository

import android.content.Context

/** 连接器目录来源设置：空串使用内置目录，否则使用选定外部插件返回的整份目录。 */
internal object ConnectorCatalogRepository {
    private const val PREFS = "eta_connector_catalog_settings"
    private const val KEY_PROVIDER = "provider_key"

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
