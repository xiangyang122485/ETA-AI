package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.knowledge.KnowledgeDocument
import io.github.mangi.eta.agent.knowledge.KnowledgeIngest
import io.github.mangi.eta.agent.knowledge.KnowledgeOrigin
import io.github.mangi.eta.agent.knowledge.KnowledgeStore
import io.github.mangi.eta.agent.knowledge.KnowledgeTools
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
            KnowledgeIngest(storeRef(), webFetch),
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
    ): KnowledgeDocument = KnowledgeIngest(storeRef()).file(
        displayName = displayName,
        mime = mime,
        sourceLocator = sourceLocator,
        origin = KnowledgeOrigin.User,
        open = open,
    )

    fun confirmPending(id: String): KnowledgeDocument = storeRef().confirmPending(id)

    fun delete(id: String): KnowledgeDocument = storeRef().delete(id)

    private fun storeRef(): KnowledgeStore {
        check(::store.isInitialized) {
            "KnowledgeRepository.init(context) must be called in Application.onCreate()"
        }
        return store
    }
}