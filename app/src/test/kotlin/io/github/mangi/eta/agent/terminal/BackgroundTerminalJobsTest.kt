package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.testing.assumePosixFileSystem
import io.github.mangi.eta.testing.assumePosixShell
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackgroundTerminalJobsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val hosts = mutableListOf<BackgroundTerminalJobs>()
    private val notifications = AtomicInteger()

    @Before
    fun requirePosixShell() {
        assumePosixShell()
        assumePosixFileSystem()
    }

    private fun supervisor() = DetachedTaskSupervisor(NoopLogger, File(temporary.root, "tasks.json"),
        daemonDir = File(temporary.root, "logs").path, rootAvailable = { false })

    private fun host(supervisor: DetachedTaskSupervisor) = BackgroundTerminalJobs(supervisor, NoopLogger,
        onCompleted = { notifications.incrementAndGet() }).also { hosts += it }

    private fun controller(supervisor: DetachedTaskSupervisor, jobs: BackgroundTerminalJobs) =
        RootShellTerminalController(NoopLogger, detachedSupervisor = supervisor, backgroundJobs = jobs, rootAvailable = { false })

    @After fun closeHosts() { hosts.forEach { it.close() } }

    @Test fun androidJobUsesBuiltinDefaultWithoutProfile() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val controller = controller(supervisor, jobs)
        try {
            val result = JSONObject(controller.executeTool("terminal_job", JSONObject().put("action", "start")
                .put("command", "true").put("environment", "android")))

            assertTrue(result.toString(), result.getBoolean("ok"))
            assertTrue(result.getString("job_id").isNotBlank())
            assertTrue(jobs.stop(result.getString("job_id")).contains("\"ok\":true"))
        } finally {
            controller.closeAll()
            jobs.close()
        }
    }

    @Test fun fullOutputSurvivesPreviewTruncationAndHostRecreation() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val started = JSONObject(jobs.start(supervisor, "head -c 70000 /dev/zero | tr '\\000' x", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "长日志", 5000))
        val id = started.getString("job_id")
        jobs.waitFor(id, 5000) { false }
        val result = JSONObject(jobs.read(id, 1024))
        assertEquals("completed", result.getString("status"))
        assertEquals(1024, result.getString("output").length)
        assertTrue(result.getBoolean("output_truncated"))
        assertEquals(70000L, File(result.getString("output_path")).length())
        assertEquals(1, notifications.get())
        jobs.close()
        val restored = host(supervisor())
        restored.resume()
        val reread = JSONObject(restored.read(id))
        assertEquals("completed", reread.getString("status"))
        assertEquals(result.getString("output_path"), reread.getString("output_path"))
        assertEquals(1, notifications.get())
    }

    /** 偏移越过文件尾时，设备侧要把窗口夹回真正的结尾：报出来的起点必须和正文开始的位置一致。 */
    @Test fun anOffsetPastTheEndReadsTheRealTailAndReportsWhereItStarted() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val started = JSONObject(jobs.start(supervisor, "head -c 70000 /dev/zero | tr '\\000' x", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "越界偏移", 5000))
        val id = started.getString("job_id")
        jobs.waitFor(id, 5000) { false }

        val result = JSONObject(jobs.read(id, 1_024, 69_500))
        assertEquals(1_024, result.getString("output").length)
        assertEquals(70_000L, result.getLong("output_bytes"))
        assertEquals("起点要落在正文真正开始的地方", 70_000L - 1_024L, result.getLong("output_offset_bytes"))
        assertTrue("夹回结尾以后前面确实还有一段", result.getBoolean("output_has_earlier"))
        assertFalse("正文已经到了文件尾，不许再留一个走不到的下一步", result.getBoolean("output_has_more"))
        jobs.close()
    }

    @Test fun failureTimeoutAndStopRemainDistinguishable() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val failed = JSONObject(jobs.start(supervisor, "printf problem; exit 7", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "失败任务", 5000)).getString("job_id")
        jobs.waitFor(failed, 5000) { false }
        val failure = JSONObject(jobs.read(failed))
        assertEquals("failed", failure.getString("status"))
        assertEquals(7, failure.getInt("exit_code"))
        val expired = JSONObject(jobs.start(supervisor, "sleep 30", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "超时任务", 100)).getString("job_id")
        jobs.waitFor(expired, 5000) { false }
        assertEquals("timed_out", JSONObject(jobs.read(expired)).getString("status"))
        val stopped = JSONObject(jobs.start(supervisor, "sleep 30", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "停止任务", 0)).getString("job_id")
        assertEquals("stopped", JSONObject(jobs.stop(stopped)).getString("status"))
        assertEquals("stopped", JSONObject(jobs.read(stopped)).getString("status"))
        assertEquals(3, notifications.get())
    }

    @Test fun workingDirectoryFailureIsPreservedInTheLog() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val started = JSONObject(jobs.start(supervisor, "printf must-not-run", File(temporary.root, "missing").path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "错误目录", 5000))
        val id = started.getString("job_id")
        jobs.waitFor(id, 5000) { false }
        val result = JSONObject(jobs.read(id))
        assertEquals("failed", result.getString("status"))
        assertTrue(result.getInt("exit_code") != 0)
        assertTrue(result.getString("output").contains("missing"))
        assertFalse(result.getString("output").contains("must-not-run"))
    }

    @Test fun fastCommandsKeepTheirResultsAndNotifyOnce() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        repeat(12) { index ->
            val started = JSONObject(jobs.start(supervisor, "printf '$index'", temporary.root.path,
                ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "快速命令", 5000))
            assertTrue(started.toString(), started.getBoolean("ok"))
            val id = started.getString("job_id")
            jobs.waitFor(id, 5000) { false }
            assertEquals(index.toString(), JSONObject(jobs.read(id)).getString("output"))
        }
        assertEquals(12, notifications.get())
    }

    @Test fun cancellingOrTimingOutTheWaitDoesNotStopTheCommand() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val id = JSONObject(jobs.start(supervisor, "sleep 30", temporary.root.path,
            ExecutionIdentity.USER, TerminalEnvironment.ANDROID, "等待测试", 0)).getString("job_id")
        val timeout = JSONObject(jobs.waitFor(id, 10) { false })
        assertTrue(timeout.getBoolean("wait_timed_out"))
        assertEquals("CANCELLED", JSONObject(jobs.waitFor(id, 1000) { true }).getString("code"))
        assertTrue(JSONObject(jobs.read(id)).getBoolean("running"))
        jobs.stop(id)
    }

    @Test fun unavailableProfileTaskIsNotWaitedOnMonitoredOrTimedOut() {
        val records = File(temporary.root, "tasks.json")
        val log = File(temporary.root, "logs/job_unavail.log")
        records.writeText(JSONArray().put(JSONObject()
            .put("id", "job_unavail")
            .put("pid", 4_000_000_000L)
            .put("token", "unavailable-profile-token")
            .put("command", "sleep 30")
            .put("cwd", temporary.root.path)
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", "missing-profile")
            .put("log_path", log.path)
            .put("started_at", System.currentTimeMillis() - 10_000)
            .put("command_task", true)
            .put("timeout_ms", 1)
        ).toString())
        val supervisor = supervisor()
        var leaseAttempts = 0
        val jobs = BackgroundTerminalJobs(supervisor, NoopLogger,
            acquireLease = { leaseAttempts++; true },
            onCompleted = { notifications.incrementAndGet() }).also { hosts += it }

        val listed = JSONObject(jobs.list(true)).getJSONArray("tasks").getJSONObject(0)
        assertEquals("not_probed", listed.getString("liveness"))
        assertTrue(listed.getString("liveness_note").contains("插件当前不可用"))
        assertTrue(listed.getBoolean("running"))
        val waitStarted = System.nanoTime()
        val wait = JSONObject(jobs.waitFor("job_unavail", 60_000) { false })
        assertEquals("TERMINAL_PROFILE_UNAVAILABLE", wait.getString("code"))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted) < 1_000)
        assertEquals(0, leaseAttempts)
        jobs.resume()
        val persisted = JSONArray(records.readText()).getJSONObject(0)
        assertTrue(persisted.isNull("completed_at"))
        assertEquals(0, notifications.get())
    }

    @Test fun completedUnavailableProfileTaskStillReturnsItsSavedResult() {
        val records = File(temporary.root, "tasks.json")
        records.writeText(JSONArray().put(JSONObject()
            .put("id", "job_unavail_done")
            .put("pid", 4_000_000_000L)
            .put("token", "unavailable-profile-token")
            .put("command", "printf done")
            .put("cwd", temporary.root.path)
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", "missing-profile")
            .put("log_path", File(temporary.root, "done.log").path)
            .put("started_at", System.currentTimeMillis() - 10_000)
            .put("command_task", true)
            .put("completed_at", System.currentTimeMillis() - 1_000)
            .put("exit_code", 0)
        ).toString())
        val jobs = host(supervisor())

        val result = JSONObject(jobs.waitFor("job_unavail_done", 100) { false })
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("completed", result.getString("status"))
        assertEquals("confirmed_exited", result.getString("liveness"))
        assertFalse(result.getBoolean("wait_timed_out"))
        assertEquals(1, notifications.get())
    }

    @Test fun unavailableProfileTaskCanBeReadAndStoppedWithoutKillingAnUnownedPid() {
        assumePosixShell()
        assumeTrue("/proc is required for token verification", File("/proc").isDirectory)
        val records = File(temporary.root, "tasks.json")
        val log = File(temporary.root, "logs/job_unavail.log")
        checkNotNull(log.parentFile).mkdirs()
        log.writeText("retained output")
        records.writeText(JSONArray().put(JSONObject()
            .put("id", "job_unavail")
            .put("pid", ProcessHandle.current().pid())
            .put("token", "unavailable-profile-token")
            .put("command", "sleep 30")
            .put("cwd", temporary.root.path)
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", "missing-profile")
            .put("log_path", log.path)
            .put("started_at", System.currentTimeMillis() - 10_000)
            .put("command_task", true)
            .put("timeout_ms", 1)
        ).toString())
        val supervisor = supervisor()
        val jobs = host(supervisor)

        assertEquals("retained output", JSONObject(jobs.read("job_unavail")).getString("output"))
        val stopped = JSONObject(jobs.stop("job_unavail"))
        assertTrue(stopped.toString(), stopped.getBoolean("ok"))
        assertEquals("stopped", stopped.getString("status"))
        assertTrue(ProcessHandle.current().isAlive)
        assertEquals("stopped", JSONObject(records.readText()).getJSONArray("tasks").getJSONObject(0).getString("end_reason"))
        assertEquals("stopped", JSONObject(jobs.waitFor("job_unavail", 100) { false }).getString("status"))
    }

    @Test fun terminalBackgroundTrueBindsConversationAndWaitReturnsOutput() {
        val supervisor = supervisor()
        val completedTasks = CopyOnWriteArrayList<DetachedTask>()
        val jobs = BackgroundTerminalJobs(
            supervisor = supervisor,
            logger = NoopLogger,
            onCompleted = { completedTasks += it },
        ).also { hosts += it }
        val ctrl = RootShellTerminalController(
            logger = NoopLogger,
            detachedSupervisor = supervisor,
            backgroundJobs = jobs,
            rootAvailable = { false },
            conversationId = "conv-bg-1",
        )
        try {
            val started = JSONObject(
                ctrl.executeTool(
                    "terminal",
                    JSONObject()
                        .put("command", "printf 'build-ok\\n'")
                        .put("background", true)
                        .put("description", "编译检查")
                        .put("cwd", temporary.root.path),
                ),
            )
            assertTrue(started.toString(), started.getBoolean("ok"))
            assertTrue(started.getBoolean("auto_notify"))
            assertTrue(started.optString("hint").contains("automatically"))
            val jobId = started.getString("job_id")

            val waited = JSONObject(
                ctrl.executeTool(
                    "terminal_job",
                    JSONObject().put("action", "wait").put("job_id", jobId).put("wait_ms", 5_000),
                ),
            )
            assertTrue(waited.toString(), waited.getBoolean("ok"))
            assertFalse(waited.getBoolean("running"))
            assertEquals("build-ok\n", waited.getString("output"))
            assertFalse(waited.getBoolean("output_truncated"))
            assertEquals("conv-bg-1", supervisor.findTask(jobId)?.conversationId)
            assertEquals("conv-bg-1", completedTasks.single().conversationId)
        } finally {
            ctrl.closeAll()
        }
    }

    @Test fun terminalBackgroundRejectsSessionId() {
        val supervisor = supervisor()
        val jobs = host(supervisor)
        val ctrl = controller(supervisor, jobs)
        try {
            val rejected = JSONObject(
                ctrl.executeTool(
                    "terminal",
                    JSONObject()
                        .put("command", "echo hi")
                        .put("background", true)
                        .put("session_id", "term_1234"),
                ),
            )
            assertFalse(rejected.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", rejected.getString("code"))
        } finally {
            ctrl.closeAll()
        }
    }

    @Test fun detachedTaskJsonRoundTripPreservesAndDefaultsConversationId() {
        val legacy = DetachedTask(
            id = "job_legacy",
            pid = 11L,
            token = "tok",
            command = "echo ok",
            cwd = "/tmp",
            identity = "user",
            environment = TerminalEnvironment.ANDROID,
            logPath = "/tmp/job_legacy.log",
            startedAt = 100L,
            commandTask = true,
        ).toRecordJson().apply { remove("conversation_id") }
        assertEquals(null, legacy.toDetachedTask().conversationId)

        val bound = legacy.toDetachedTask().copy(conversationId = "conv-42").toRecordJson().toDetachedTask()
        assertEquals("conv-42", bound.conversationId)
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
