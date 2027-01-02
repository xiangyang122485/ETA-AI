package io.github.mangi.eta.ui.screens.browser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import io.github.mangi.eta.agent.browser.BrowserAssistanceCoordinator
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.browser.browserPagePool
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** WebView 保持在固定窗口内，进出动画由系统合成窗口，避免整页绘制裁剪介入网页渲染。 */
class AgentBrowserActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.takeIf { it.isNotBlank() }
        if (sessionKey == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        val conversationKey = browserPagePool.conversationOf(sessionKey)
        lifecycleScope.launch {
            val initialAppearance = AppearanceSettingsRepository.settings()
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = initialAppearance)
                AgentAppTheme(
                    appearance = appearance,
                    provideGlassHost = true,
                    // 浏览器窗口内嵌硬件加速 WebView，动态挂载/卸载根级 layerBackdrop 离屏录制会引发网页闪烁；
                    // 保留 TopLayer 与弹窗宿主，菜单与对话框使用 Miuix 实色容器 + 描边阴影回退。
                    captureSceneBackdrop = false,
                    onResolvedDarkModeChange = { isDark ->
                        val style = if (isDark) {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                        }
                        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                    },
                ) {
                    BrowserWindow(
                        conversationKey = conversationKey,
                        initialKey = sessionKey,
                        onBack = ::finish,
                    )
                }
            }
        }
    }

    companion object {
        private const val EXTRA_SESSION_KEY = "io.github.mangi.eta.extra.BROWSER_SESSION_KEY"

        fun createIntent(context: Context, sessionKey: String): Intent {
            require(sessionKey.isNotBlank())
            return Intent(context, AgentBrowserActivity::class.java).putExtra(EXTRA_SESSION_KEY, sessionKey)
        }
    }
}

@Composable
private fun BrowserWindow(conversationKey: String, initialKey: String, onBack: () -> Unit) {
    var pages by remember(conversationKey) { mutableStateOf(browserPagePool.pages(conversationKey)) }
    var activeKey by rememberSaveable(conversationKey) {
        mutableStateOf(
            initialKey.takeIf { key -> browserPagePool.pages(conversationKey).any { it.key == key } }
                ?: conversationKey,
        )
    }
    val assistance by BrowserAssistanceCoordinator.active.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // 协助请求可能落在另一页：把它带到前面，否则用户在别的页签上看不到横幅，代理只能一直等。
    LaunchedEffect(assistance?.sessionKey, pages) {
        val target = assistance?.sessionKey ?: return@LaunchedEffect
        if (target != activeKey && pages.any { it.key == target }) activeKey = target
    }
    LaunchedEffect(activeKey) { browserPagePool.noteActive(conversationKey, activeKey) }
    // 进程重建后记住的页可能已经被关掉：落回代理页，别给已关闭的键新建会话。
    val shownKey = activeKey.takeIf { key -> pages.any { it.key == key } } ?: conversationKey
    LaunchedEffect(shownKey) {
        if (shownKey != activeKey) activeKey = shownKey
    }

    // 协助挂着的页被顶掉或随清数据关掉时，横幅也跟着消失；不中止的话代理会空等到超时。
    LaunchedEffect(pages, assistance?.sessionKey) {
        val pending = assistance ?: return@LaunchedEffect
        if (browserPagePool.conversationOf(pending.sessionKey) != conversationKey) return@LaunchedEffect
        if (pages.none { it.key == pending.sessionKey }) {
            BrowserAssistanceCoordinator.finish(pending.id, completed = false)
        }
    }

    // 离开一页就别让协助在看不见的地方继续等：与退出浏览器同一口径，按未完成中止。
    fun leave(sessionKey: String) {
        val pending = BrowserAssistanceCoordinator.active.value
        if (pending?.sessionKey == sessionKey) BrowserAssistanceCoordinator.finish(pending.id, completed = false)
    }

    fun selectTab(key: String) {
        if (key == activeKey) return
        leave(activeKey)
        activeKey = key
    }

    fun newTab() {
        val created = browserPagePool.openUserPage(conversationKey)
        pages = browserPagePool.pages(conversationKey)
        if (created != activeKey) leave(activeKey)
        activeKey = created
    }

    fun closeTab(key: String) {
        leave(key)
        if (key == conversationKey) {
            // 代理页不能从页池里删：多页时「关闭网页」只把它重置回空白。
            scope.launch(Dispatchers.IO) {
                BrowserSessionRegistry.get(key).resetFromUser()
            }
            return
        }
        if (key == activeKey) {
            val current = browserPagePool.pages(conversationKey)
            val index = current.indexOfFirst { it.key == key }
            val next = current.getOrNull(index - 1)?.key
                ?: current.getOrNull(index + 1)?.key
                ?: conversationKey
            activeKey = next
        }
        browserPagePool.closePage(conversationKey, key)
        pages = browserPagePool.pages(conversationKey)
    }

    AgentBrowserScreen(
        session = BrowserSessionRegistry.get(shownKey),
        onBack = onBack,
        tabs = pages,
        activeTabKey = shownKey,
        onSelectTab = ::selectTab,
        onNewTab = ::newTab,
        onCloseTab = ::closeTab,
        onDataCleared = {
            scope.launch {
                pages.filter { !it.isAgentPage }.forEach { browserPagePool.closePage(conversationKey, it.key) }
                pages = browserPagePool.pages(conversationKey)
                activeKey = conversationKey
            }
        },
    )
}
