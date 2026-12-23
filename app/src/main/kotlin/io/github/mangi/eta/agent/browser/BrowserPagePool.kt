package io.github.mangi.eta.agent.browser

/**
 * 一个对话下的浏览器页池。
 *
 * 对话键本身就是代理用的那一页：所有工具只认这个键，用户开多少页都不改变代理读哪一页。
 * 用户新开的页挂在 `<对话键>#p<N>`，只影响用户看到什么。序号只增不减，关掉的键不会复活，
 * 避免新页接上旧页的 WebView 身份。
 *
 * 页池是进程内状态：进程被杀后回到代理页，用户页不跨进程恢复。
 */
internal class BrowserPagePool(
    private val removePage: (String) -> Unit = { BrowserSessionRegistry.requestRemove(it) },
    private val maxPages: Int = MAX_PAGES,
) {
    init {
        require(maxPages >= 2) { "Page pool needs room for the agent page and one user page" }
    }

    internal data class Page(val key: String, val isAgentPage: Boolean)

    private data class Slot(
        val userPages: MutableList<String> = mutableListOf(),
        var lastActive: String? = null,
        var nextIndex: Int = 1,
    )

    private val lock = Any()
    private val slots = mutableMapOf<String, Slot>()

    /** 用户页键能反查回对话键；普通对话键原样返回。 */
    fun conversationOf(sessionKey: String): String =
        if (SEPARATOR in sessionKey) sessionKey.substringBeforeLast(SEPARATOR) else sessionKey

    fun pages(conversationKey: String): List<Page> {
        synchronized(lock) {
            val slot = slots[conversationKey] ?: return listOf(Page(conversationKey, isAgentPage = true))
            return buildList {
                add(Page(conversationKey, isAgentPage = true))
                slot.userPages.forEach { add(Page(it, isAgentPage = false)) }
            }
        }
    }

    /** 新开一页；超过上限时关掉最旧的用户页，代理页永不参与淘汰。 */
    fun openUserPage(conversationKey: String): String {
        require(conversationKey.isNotBlank())
        var evicted: String? = null
        val key = synchronized(lock) {
            val slot = slots.getOrPut(conversationKey) { Slot() }
            val created = "$conversationKey$SEPARATOR${slot.nextIndex}"
            slot.nextIndex += 1
            slot.userPages += created
            slot.lastActive = created
            while (slot.userPages.size + 1 > maxPages) {
                evicted = slot.userPages.removeAt(0)
            }
            created
        }
        evicted?.let(removePage)
        return key
    }

    /** 关一页用户页；代理页不在这里关（它由对话生命周期管理）。 */
    fun closePage(conversationKey: String, key: String) {
        if (key == conversationKey) return
        synchronized(lock) {
            val slot = slots[conversationKey] ?: return
            if (!slot.userPages.remove(key)) return
            // 槽位留着：下一个键接着序号发，关掉的键不能复活。
            if (slot.lastActive == key) slot.lastActive = slot.userPages.lastOrNull()
        }
        removePage(key)
    }

    /** 对话被删：连同它下面所有用户页一起关掉。代理页由调用方另行处理。 */
    fun dropConversation(conversationKey: String) {
        val removed = synchronized(lock) {
            slots.remove(conversationKey)?.userPages?.toList().orEmpty()
        }
        removed.forEach(removePage)
    }

    fun noteActive(conversationKey: String, key: String) {
        synchronized(lock) {
            slots.getOrPut(conversationKey) { Slot() }.lastActive = key
        }
    }

    /** 下次从菜单打开浏览器时落在哪一页；页已被关掉就退回代理页。 */
    fun lastActive(conversationKey: String): String = synchronized(lock) {
        val slot = slots[conversationKey]
        val remembered = slot?.lastActive
        if (remembered != null && (remembered == conversationKey || remembered in slot.userPages)) {
            remembered
        } else {
            conversationKey
        }
    }

    companion object {
        private const val SEPARATOR = "#p"

        /** 含代理页在内的页面上限。每页一个 WebView，页数直接换内存。 */
        const val MAX_PAGES = 5
    }
}

internal val browserPagePool = BrowserPagePool()
