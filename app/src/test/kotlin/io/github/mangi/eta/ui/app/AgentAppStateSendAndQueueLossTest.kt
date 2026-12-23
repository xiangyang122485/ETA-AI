package io.github.mangi.eta.ui.app

import android.app.Application
import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentChatUiState
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import io.github.mangi.eta.ui.state.AgentAppState
import io.github.mangi.eta.ui.state.AgentConversationStore

/**
 * 排队消息与输入框正文在「被拒绝的那一次提交」里不许消失。
 * 输入框在把正文交给 AgentAppState 之前就已清空本地文本，因此被拒绝的提交只有写回状态才看得见。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS", application = Application::class)
class AgentAppStateSendAndQueueLossTest {
    private lateinit var context: Context
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(RuntimeEnvironment.getApplication()).declareActionUnbindable(AgentRuntimeWire.ACTION_BIND)
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @After
    fun tearDown() {
        Prefs.localAgentPreferences()?.edit()?.remove(Prefs.Keys.AGENT_TERMINAL_TOOLS)?.commit()
        scope.cancel()
        awaitCondition { job.isCompleted }
        EtaDatabase.closeForTests()
    }

    @Test
    fun steeringAMessageWhileTheContextIsCompactingLeavesTheWholeQueueInPlace() {
        // 可达来源：排队两条 → 点停止（队列保留、回合结束）→ 点「压缩上下文」（只有 !isStreaming 时允许）
        // → 队列卡片上的「立即插话」按钮仍然在（AgentChatQueueStrip 只按 immediateInterrupt 决定显隐）。
        // 修改前 promoteToInterrupt 会把这一条弹出队列，而「立即打断」和「立刻发出」两条路当时都不成立，
        // 卡片就此消失且什么都没发。
        val state = loadedState()
        state.force("first") {
            copy(
                isStreaming = true,
                isCompacting = true,
                queuedMessages = listOf(queued("b", "乙排队消息"), queued("c", "丙排队消息")),
            )
        }

        state.steerQueuedMessage("c")

        assertEquals(listOf("b", "c"), state.homeState.queuedMessages.map { it.id })
        assertFalse(state.homeState.queuedMessages.any { it.immediateInterrupt })
        assertEquals(3, state.homeState.messages.size)
    }

    @Test
    fun steeringAMessageWhileStreamingStillMovesItToTheFrontOfTheQueue() {
        val state = loadedState()
        state.force("first") {
            copy(
                isStreaming = true,
                queuedMessages = listOf(queued("b", "乙排队消息"), queued("c", "丙排队消息")),
            )
        }

        state.steerQueuedMessage("c")

        // 没有可引导的活动回合时，插话退回队首等这一轮结束，不丢消息也不误标「立即打断」。
        assertEquals(listOf("c", "b"), state.homeState.queuedMessages.map { it.id })
        assertFalse(state.homeState.queuedMessages.first().immediateInterrupt)
    }

    @Test
    fun aSendRejectedWhileTheConversationIsLoadingPutsTheTextBackInTheInputBox() {
        // 可达来源：切到一个还在读取历史的会话，输入框的 canSend 只看正文和附件，所以发送按钮可点。
        // 输入框已经把正文清空，因此需要写回。
        val state = loadedState()
        val versionBefore = state.homeState.inputSyncVersion
        state.force("first") { copy(isConversationLoaded = false) }

        state.sendCurrentMessage("这段正文不能丢", draftWasCleared = true)

        assertEquals("这段正文不能丢", state.homeState.input)
        assertEquals(versionBefore + 1, state.homeState.inputSyncVersion)
        assertEquals(3, state.homeState.messages.size)
    }

    @Test
    fun aSendRejectedOnBehalfOfASuggestionChipLeavesTheInputBoxAlone() {
        // 同一道闸门、只差提交方有没有清空过输入框：建议芯片替用户发出正文，本身不动输入框，
        // 而框里的草稿只活在本地 TextFieldState 里。这时写回 homeState.input 并抬版本号，
        // 输入框就会接受这次外部写入，把用户正在打的草稿换成芯片正文。
        val state = loadedState()
        val versionBefore = state.homeState.inputSyncVersion
        state.force("first") { copy(isConversationLoaded = false) }

        state.sendCurrentMessage("芯片替用户发的正文", draftWasCleared = false)

        assertEquals("", state.homeState.input)
        assertEquals(versionBefore, state.homeState.inputSyncVersion)
        assertEquals(3, state.homeState.messages.size)
    }

    @Test
    fun aSendRejectedByTheTerminalToolsGatePutsTheTextBackInTheInputBox() {
        // 可达来源：带着本地路径引用发送，而「终端工具」开关关闭。界面只按正文和附件数量放行，
        // 真正的闸门在 AgentAppState；修改前这里弹完说明就 return，打好的整段正文消失。
        Prefs.initLocal(context)
        val previous = Prefs.localAgentPreferences()!!.getBoolean(Prefs.Keys.AGENT_TERMINAL_TOOLS, true)
        Prefs.localAgentPreferences()!!.edit()
            .putBoolean(Prefs.Keys.AGENT_TERMINAL_TOOLS, false)
            .commit()
        try {
            val state = loadedState()
            val versionBefore = state.homeState.inputSyncVersion
            state.force("first") {
                copy(pendingFileReferences = listOf(
                    PendingFileReferenceUi(
                        id = "file-1",
                        reference = AgentFileReference("notes.txt", "/sdcard/Download/notes.txt", AgentFileReferenceKind.File),
                    ),
                ))
            }
            val toastCountBefore = ShadowToast.shownToastCount()

            state.sendCurrentMessage("看看这个文件里的日期", draftWasCleared = true)

            assertEquals(
                context.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                ShadowToast.getTextOfLatestToast(),
            )
            assertEquals(toastCountBefore + 1, ShadowToast.shownToastCount())
            assertEquals("看看这个文件里的日期", state.homeState.input)
            assertEquals(versionBefore + 1, state.homeState.inputSyncVersion)
            assertEquals(3, state.homeState.messages.size)
            assertEquals(0, state.homeState.queuedMessages.size)
        } finally {
            Prefs.localAgentPreferences()!!.edit().putBoolean(Prefs.Keys.AGENT_TERMINAL_TOOLS, previous).commit()
        }
    }

    @Test
    fun anImageAttachedFromTheOpenConversationIsAddedToItsPendingImages() {
        val state = loadedState()
        val toastCountBefore = ShadowToast.shownToastCount()

        state.attachImage("https://example.invalid/photo.png")

        awaitAttachmentSettled(state, toastCountBefore)
        assertEquals(1, state.homeState.pendingImages.size)
        assertEquals(toastCountBefore, ShadowToast.shownToastCount())
    }

    @Test
    fun anImageStillBeingAttachedWhenTheConversationSwitchesIsNotAddedAndSaysSo() {
        val state = loadedState()
        val toastCountBefore = ShadowToast.shownToastCount()

        state.attachImage("https://example.invalid/photo.png")
        state.forceOwnerVersion { it + 1 }

        awaitAttachmentSettled(state, toastCountBefore)
        assertEquals("切换会话后不应把图片加进新会话", 0, state.homeState.pendingImages.size)
        assertEquals(toastCountBefore + 1, ShadowToast.shownToastCount())
        assertEquals(
            context.getString(R.string.state_ui_conversation_switched_selected_image_not_added_3ac15f),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    private fun loadedState(): AgentAppState {
        seed("first" to conversation("first"))
        val state = AgentAppState(context, scope)
        awaitLoaded(state, "first")
        return state
    }

    private fun queued(id: String, content: String) = QueuedMessageUi(id = id, content = content)

    /**
     * 图片在后台线程读取，落回主线程时才写状态。这里只等「这一轮落定」——要么加上了一张，要么弹了一条说明；
     * 具体是哪一种由调用方的断言判定，避免守卫失效时先撞上超时而不是撞上事实。
     */
    private fun awaitAttachmentSettled(state: AgentAppState, toastCountBefore: Int) {
        awaitCondition {
            state.homeState.pendingImages.isNotEmpty() || ShadowToast.shownToastCount() > toastCountBefore
        }
    }

    private fun AgentAppState.force(conversationId: String, transform: AgentChatHomeUiState.() -> AgentChatHomeUiState) {
        val next = homeState.transform()
        AgentAppState::class.java.getDeclaredMethod(
            "updateConversation",
            String::class.java,
            AgentChatUiState::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(this, conversationId, next, false)
    }

    private fun AgentAppState.forceOwnerVersion(transform: (Long) -> Long) {
        // 附件所有权版本已随附件逻辑搬到 AgentAttachmentController 里。
        val controller = AgentAppState::class.java.getDeclaredField("attachmentController")
            .apply { isAccessible = true }
            .get(this)
        val field = controller.javaClass.getDeclaredField("ownerVersion")
            .apply { isAccessible = true }
        field.setLong(controller, transform(field.getLong(controller)))
    }

    private fun conversation(id: String): AgentChatHomeUiState {
        val messages = (0 until 3).map { index -> UserMessageUi("$id-$index", "$id-message-$index-end") }
        val history = messages.map { message ->
            AgentModelClient.ConversationMessage(role = "user", content = message.content, messageId = message.id)
        }
        return AgentChatHomeUiState(
            messages = messages, history = history, journal = history,
            input = "", isStreaming = false, thinkingEnabled = false,
        )
    }

    private fun seed(vararg conversations: Pair<String, AgentChatHomeUiState>) = runBlocking {
        val states = linkedMapOf(*conversations)
        AgentConversationStore.save(
            context, states.keys.first(), states,
            states.keys.associateWith { it },
            states.keys.associateWith { 1L },
        )
    }

    private fun awaitLoaded(state: AgentAppState, id: String) {
        awaitCondition {
            state.conversationPaneState.selectedConversationId == id &&
                state.homeState.isConversationLoaded && !state.isLoadingConversation
        }
        assertFalse(state.conversationLoadFailed)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue("异步发送链路未在限定时间内完成", condition())
    }
}
