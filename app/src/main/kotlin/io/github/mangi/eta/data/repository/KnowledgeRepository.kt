package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.knowledge.KnowledgeChunker
import io.github.mangi.eta.agent.knowledge.KnowledgeDocument
import io.github.mangi.eta.agent.knowledge.KnowledgeFormat
import io.github.mangi.eta.agent.knowledge.KnowledgeIngest
import io.github.mangi.eta.agent.knowledge.KnowledgeOrigin
import io.github.mangi.eta.agent.knowledge.KnowledgeStore
import io.github.mangi.eta.agent.knowledge.KnowledgeTextExtractor
import io.github.mangi.eta.agent.knowledge.KnowledgeTools
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.plugin.KnowledgeParsers
import io.github.mangi.eta.plugin.PluginKnowledgeRequest
import io.github.mangi.eta.plugin.PluginProviderHub
import java.io.File
import java.io.InputStream
import org.json.JSONObject

/**
 * 知识资料库的进程内入口，与档案层的 [MemoryArchiveRepository] 并排。
 *
 * 目录、配额与索引完全独立（`filesDir/knowledge`，单文件 64 MiB、总量 1 GiB）；
 * 用户导入立即生效，Agent 收录一律待确认，确认动作只走这里与存储层，模型没有直接生效的口子。
 */
internal object KnowledgeRepository {
    @Volatile
    private lateinit var store: KnowledgeStore
    @Volatile
    private var appContext: Context? = null

    private const val PREFS = "eta_knowledge_settings"
    private const val KEY_PARSER = "parser_key"
    private const val MAX_PLUGIN_DOCUMENT_BYTES = 32 * 1024 * 1024

    fun init(context: Context) {
        if (!::store.isInitialized) {
            appContext = context.applicationContext
            store = KnowledgeStore(context.applicationContext.filesDir)
        }
        // 上次进程被杀在"资料已删、副本还没回收"之间时，这里把没人引用的副本与块文件补删掉。
        runCatching { store.cleanupOrphanedFiles() }
    }

    /** 薄壳，每次调用新建；[webFetch] 是本轮 fetch_url 的同一条通道，网页收录逐页走它。 */
    fun tools(webFetch: (JSONObject) -> JSONObject): KnowledgeTools =
        KnowledgeTools(
            storeRef(),
            KnowledgeIngest(storeRef(), webFetch, pluginParser = ::parseWithPlugin),
            queryWords = { query ->
                val app = appContext
                if (app == null) null else io.github.mangi.eta.agent.nlp.VivoNlpSegmenter.queryWords(app, query)
            },
        )

    fun documents(): List<KnowledgeDocument> = storeRef().documents()

    fun usage(): KnowledgeStore.Usage = storeRef().usage()

    /** 用户在知识库页直接导入文件：复制进私有目录、解析切块后立即生效。 */
    fun addUserFile(
        displayName: String,
        mime: String?,
        sourceLocator: String,
        open: () -> InputStream,
    ): KnowledgeDocument = KnowledgeIngest(storeRef(), pluginParser = ::parseWithPlugin).file(
        displayName = displayName,
        mime = mime,
        sourceLocator = sourceLocator,
        origin = KnowledgeOrigin.User,
        open = open,
    )

    fun confirmPending(id: String): KnowledgeDocument = storeRef().confirmPending(id)

    fun delete(id: String): KnowledgeDocument = storeRef().delete(id)

    /** 知识库页选择的插件文档解析器 key（`ownerId/parserId`）；空串表示只用内置解析。 */
    fun parserKey(): String {
        val app = appContext ?: return ""
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PARSER, "").orEmpty()
    }

    fun setParserKey(key: String): Boolean {
        val app = appContext ?: return false
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PARSER, key.trim())
            .commit()
    }

    /**
     * 优先把导入文件交给所选外部插件解析；插件不可用、失败或超过一次性句柄上限时返回 null，
     * 调用方继续走内置解析链，保证入库不因插件故障中断。
     */
    private fun parseWithPlugin(file: File, displayName: String, mime: String?): KnowledgeTextExtractor.Extracted? {
        val key = parserKey()
        if (key.isBlank()) return null
        val binding = KnowledgeParsers.find(key) ?: return null
        if (file.length() <= 0 || file.length() > MAX_PLUGIN_DOCUMENT_BYTES) return null
        return try {
            val hint = KnowledgeTextExtractor.formatHint(file)
            val result = binding.second.parser.parse(
                PluginKnowledgeRequest(
                    bytes = file.readBytes(),
                    displayName = displayName,
                    mimeType = mime.orEmpty(),
                    formatHint = hint.wire,
                ),
                { false },
            )
            val format = result.format?.let(KnowledgeFormat::from) ?: hint
            PluginProviderHub.recordSuccess(PluginProviderHub.Domain.KNOWLEDGE, key)
            KnowledgeTextExtractor.Extracted(
                format = format,
                segments = result.segments.map { KnowledgeChunker.Segment(it.locator, it.text) },
                notes = result.notes,
            )
        } catch (failure: Throwable) {
            PluginProviderHub.recordFailure(
                PluginProviderHub.Domain.KNOWLEDGE,
                key,
                "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(160)}",
            )
            AndroidAgentLogger.warn(
                "knowledge plugin parser failed: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(160)}",
            )
            null
        }
    }

    private fun storeRef(): KnowledgeStore {
        check(::store.isInitialized) {
            "KnowledgeRepository.init(context) must be called in Application.onCreate()"
        }
        return store
    }
}