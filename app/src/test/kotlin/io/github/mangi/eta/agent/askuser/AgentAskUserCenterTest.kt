package io.github.mangi.eta.agent.askuser

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentAskUserCenterTest {

    @After
    fun cleanup() {
        AgentAskUserCenter.pending.value.forEach { AgentAskUserCenter.dismiss(it.id) }
    }

    @Test
    fun invalidArgumentsNeverOpenACard() {
        listOf(
            """{"questions":[{"question":"选哪个","options":[{"label":"A"}]}]}""",
            """{"questions":[]}""",
            """{"questions":[{"question":"   ","options":[{"label":"A"},{"label":"B"}]}]}""",
            (1..4).joinToString(",", prefix = """{"questions":[""", postfix = "]}") {
                """{"question":"第$it 题","options":[{"label":"A"},{"label":"B"}]}"""
            },
        ).forEach { arguments ->
            val result = JSONObject(AgentAskUserCenter.ask("r1", arguments) { false }.content)
            assertFalse(result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
            assertTrue(AgentAskUserCenter.pending.value.isEmpty())
        }
    }

    @Test
    fun theCallBlocksUntilTheUserAnswersEveryQuestion() {
        val asked = CountDownLatch(1)
        val response = AtomicReference<AgentModelClient.ToolResult>()
        val worker = thread {
            response.set(
                AgentAskUserCenter.ask(
                    "r1",
                    """{"questions":[
                        {"question":"用哪个分支？","options":[{"label":"main","description":"稳定"},{"label":"dev"}]},
                        {"question":"要备份吗？","options":[{"label":"要"},{"label":"不要"}],"multi_select":true}
                    ]}""",
                ) { false },
            )
            asked.countDown()
        }
        val request = awaitPending()
        assertEquals(2, request.questions.size)
        assertEquals("用哪个分支？", request.questions[0].question)
        assertEquals(2, request.questions[0].options.size)
        assertTrue(request.questions[0].options.first().description.isNotEmpty())
        assertTrue("第二题是多选", request.questions[1].multiSelect)

        assertTrue(
            AgentAskUserCenter.answer(
                request.id,
                listOf(
                    AgentAskUserResponse(0, listOf("dev"), "并保留 main 的备份"),
                    AgentAskUserResponse(1, listOf("要", "不要"), ""),
                ),
            ),
        )
        asked.await(5, TimeUnit.SECONDS)
        worker.join(5_000)

        val json = JSONObject(response.get().content)
        assertTrue(json.getBoolean("answered"))
        val answers = json.getJSONArray("answers")
        assertEquals(2, answers.length())
        assertEquals(listOf("dev"), answers.getJSONObject(0).getJSONArray("selected").stringList())
        assertEquals("并保留 main 的备份", answers.getJSONObject(0).getString("other"))
        assertEquals(listOf("要", "不要"), answers.getJSONObject(1).getJSONArray("selected").stringList())
        assertTrue("答复后卡要收起", AgentAskUserCenter.pending.value.isEmpty())
    }

    @Test
    fun singleSelectKeepsOnlyTheFirstChoiceAndMultiKeepsAll() {
        val first = threadAsk("r1", question(multi = false))
        val request = awaitPending()
        assertTrue(AgentAskUserCenter.answer(request.id, listOf(AgentAskUserResponse(0, listOf("A", "B"), ""))))
        first.join(5_000)
        assertEquals(
            listOf("A"),
            first.json().getJSONArray("answers").getJSONObject(0).getJSONArray("selected").stringList(),
        )

        val second = threadAsk("r2", question(multi = true))
        val multi = awaitPending()
        assertTrue(AgentAskUserCenter.answer(multi.id, listOf(AgentAskUserResponse(0, listOf("A", "B"), ""))))
        second.join(5_000)
        assertEquals(
            listOf("A", "B"),
            second.json().getJSONArray("answers").getJSONObject(0).getJSONArray("selected").stringList(),
        )
    }

    @Test
    fun anUnansweredQuestionIsReportedSkippedWhileTheRestAreKept() {
        val worker = threadAsk(
            "r1",
            """{"questions":[
                {"question":"用哪个分支？","options":[{"label":"main"},{"label":"dev"}]},
                {"question":"要备份吗？","options":[{"label":"要"},{"label":"不要"}]}
            ]}""",
        )
        val request = awaitPending()

        assertTrue(AgentAskUserCenter.answer(request.id, listOf(AgentAskUserResponse(1, emptyList(), "用 B"))))
        worker.join(5_000)

        val json = worker.json()
        assertTrue(json.getBoolean("answered"))
        val answers = json.getJSONArray("answers")
        assertTrue("第一题没答就该如实标记", answers.getJSONObject(0).getBoolean("skipped"))
        assertEquals("用 B", answers.getJSONObject(1).getString("other"))
        assertFalse(answers.getJSONObject(1).has("skipped"))
    }

    @Test
    fun skippingEveryQuestionStillEndsTheWait() {
        val worker = threadAsk("r1", question(multi = false))
        val request = awaitPending()

        assertTrue(AgentAskUserCenter.answer(request.id, emptyList()))
        worker.join(5_000)

        val json = worker.json()
        assertTrue(json.getBoolean("ok"))
        assertFalse(json.getBoolean("answered"))
        assertEquals("USER_SKIPPED", json.getString("code"))
        assertTrue(json.getJSONArray("answers").getJSONObject(0).getBoolean("skipped"))
    }

    @Test
    fun closingTheCardReportsNoAnswerWithoutPretendingTheUserAnswered() {
        val worker = threadAsk("r1", question(multi = false))
        val request = awaitPending()

        assertTrue(AgentAskUserCenter.dismiss(request.id))
        worker.join(5_000)

        val json = worker.json()
        assertTrue(json.getBoolean("ok"))
        assertFalse(json.getBoolean("answered"))
        assertEquals("USER_DISMISSED", json.getString("code"))
        assertFalse(json.has("answers"))
    }

    @Test
    fun theSingleQuestionShapeStillWorks() {
        val worker = threadAsk(
            "r1",
            """{"question":"选哪个","options":[{"label":"A"},{"label":"B"}]}""",
        )
        val request = awaitPending()
        assertEquals(1, request.questions.size)
        assertTrue(AgentAskUserCenter.answer(request.id, listOf(AgentAskUserResponse(0, listOf("B"), ""))))
        worker.join(5_000)
        assertTrue(worker.json().getBoolean("answered"))
    }

    @Test
    fun cancellationReleasesTheWaitingRun() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = threadAsk("r1", question(multi = false)) { cancelled.get() }
        awaitPending()
        cancelled.set(true)
        worker.join(5_000)

        val json = worker.json()
        assertFalse(json.getBoolean("answered"))
        assertEquals("RUN_CANCELLED", json.getString("code"))
        assertTrue(AgentAskUserCenter.pending.value.isEmpty())
    }

    private fun awaitPending(): AgentAskUserRequest {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            AgentAskUserCenter.pending.value.firstOrNull()?.let { return it }
            Thread.sleep(20)
        }
        error("5 秒内没有出现提问卡")
    }

    private fun question(multi: Boolean): String =
        """{"questions":[{"question":"选哪个","options":[{"label":"A"},{"label":"B"}],"multi_select":$multi}]}"""

    private fun threadAsk(
        runId: String,
        arguments: String,
        isCancelled: () -> Boolean = { false },
    ): AskWorker {
        val worker = AskWorker()
        worker.thread = thread {
            worker.result = AgentAskUserCenter.ask(runId, arguments, isCancelled)
        }
        return worker
    }

    private class AskWorker {
        lateinit var thread: Thread
        @Volatile var result: AgentModelClient.ToolResult? = null

        fun join(timeoutMillis: Long) {
            thread.join(timeoutMillis)
            check(!thread.isAlive) { "提问线程没有在 ${timeoutMillis}ms 内结束" }
        }

        fun json(): JSONObject = JSONObject(checkNotNull(result).content)
    }

    private fun org.json.JSONArray.stringList(): List<String> =
        (0 until length()).map(::getString)
}
