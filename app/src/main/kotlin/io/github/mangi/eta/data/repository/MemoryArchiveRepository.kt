package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.memory.MemoryArchiveEntry
import io.github.mangi.eta.agent.memory.MemoryArchiveKind
import io.github.mangi.eta.agent.memory.MemoryArchiveSource
import io.github.mangi.eta.agent.memory.MemoryArchiveStatus
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.agent.memory.MemoryArchiveTools
import io.github.mangi.eta.agent.memory.MemoryResource
import io.github.mangi.eta.agent.memory.MemoryResourceType
import java.io.InputStream

/**
 * 档案层的进程内入口，和精选层 `AgentMemoryRepository` 并排放。
 *
 * 那份管每轮都注入的 `MEMORY.md`，这份管只按需召回的档案；两者共用 `filesDir/memory` 目录，
 * 各写各的文件，清掉档案不会影响精选记忆，反过来也一样。
 */
internal object MemoryArchiveRepository {
    @Volatile
    private lateinit var store: MemoryArchiveStore
    @Volatile
    private var appContext: Context? = null
    private val cleanupScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    fun init(context: Context) {
        if (!::store.isInitialized) {
            appContext = context.applicationContext
            store = MemoryArchiveStore(context.applicationContext.filesDir)
        }
        // 上次进程被杀在"条目已删、副本还没回收"之间时，这里把没人引用的副本补删掉。
        // 扫描目录 + 读索引不该占着冷启动主线程，放后台线程做一次即可。
        if (!cleanupScheduled.compareAndSet(false, true)) return
        Thread({
            runCatching { store.cleanupOrphanedResources() }
        }, "eta-memory-archive-cleanup").apply { isDaemon = true }.start()
    }

    /** 薄壳，每次调用新建：状态全在 store 的文件缓存里，工具对象没有生命周期。 */
    fun tools(): MemoryArchiveTools = MemoryArchiveTools(storeRef(), queryWords = { query ->
        val app = appContext
        if (app == null) null else io.github.mangi.eta.agent.nlp.VivoNlpSegmenter.queryWords(app, query)
    })

    fun entries(): List<MemoryArchiveEntry> = storeRef().entries()

    fun usage(): MemoryArchiveStore.ResourceUsage = storeRef().resourceUsage()

    /** 用户在记忆页直接添加文件或图片：复制进私有目录后立即生效。 */
    fun addUserResource(
        text: String,
        type: MemoryResourceType,
        displayName: String,
        mime: String?,
        open: () -> InputStream,
        nowMillis: Long = System.currentTimeMillis(),
    ): MemoryArchiveEntry {
        require(type != MemoryResourceType.Link) { "Link resources use addUserLink" }
        val store = storeRef()
        val resource = store.importResource(type, displayName, mime, open)
        return try {
            store.remember(
                kind = MemoryArchiveKind.Fact,
                text = text,
                tags = emptyList(),
                supersedes = emptyList(),
                sourceConversation = null,
                nowMillis = nowMillis,
                resource = resource,
                source = MemoryArchiveSource.User,
                status = MemoryArchiveStatus.Active,
            )
        } catch (failure: Throwable) {
            // 条目没写成时副本也没有引用者；失败原因原样交回，不在这里换成一个笼统错误。
            store.cleanupOrphanedResources()
            throw failure
        }
    }

    /** 用户添加链接：只存规范化后的地址与说明，不抓取正文。 */
    fun addUserLink(
        text: String,
        url: String,
        title: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): MemoryArchiveEntry = storeRef().remember(
        kind = MemoryArchiveKind.Fact,
        text = text,
        tags = emptyList(),
        supersedes = emptyList(),
        sourceConversation = null,
        nowMillis = nowMillis,
        resource = MemoryResource(
            type = MemoryResourceType.Link,
            locator = url,
            title = title.orEmpty(),
        ),
        source = MemoryArchiveSource.User,
        status = MemoryArchiveStatus.Active,
    )

    fun confirmPending(id: String): MemoryArchiveEntry = storeRef().confirmPending(id)

    fun forget(id: String): MemoryArchiveEntry = storeRef().forget(id)

    private fun storeRef(): MemoryArchiveStore {
        check(::store.isInitialized) {
            "MemoryArchiveRepository.init(context) must be called in Application.onCreate()"
        }
        return store
    }
}
