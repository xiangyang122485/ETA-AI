package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import io.github.mangi.eta.testing.assumePosixFileSystem
import io.github.mangi.eta.testing.assumePosixShell
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.concurrent.thread

class DetachedTaskSupervisorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val supervisors = mutableListOf<DetachedTaskSupervisor>()

    private fun newSupervisor(): DetachedTaskSupervisor {
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = File(temporaryFolder.root, "terminal-daemons.json"),
            daemonDir = File(temporaryFolder.root, "daemon").absolutePath,
        )
        supervisors += supervisor
        return supervisor
    }

    @After
    fun tearDown() {
        // 兜底清理测试残留的 detached 进程（正常路径 stop 已经杀掉）。
        supervisors.flatMap { it.list() }.forEach { status ->
            ProcessHandle.of(status.task.pid).ifPresent { it.destroyForcibly() }
        }
    }

    @Test
    fun listingClassifiesEachTaskFromOneProfileSnapshot() {
        val records = File(temporaryFolder.root, "query-records.json")
        val task = DetachedTask(
            "job_query001", 1234, "query-token", "true", "/", ExecutionIdentity.USER,
            TerminalEnvironment.ANDROID, "/unused.log", 1L, commandTask = true,
            terminalProfileId = "query-profile", terminalProfileOwnerId = "plugin.query", terminalProfileGeneration = 1L,
        )
        records.writeText(JSONArray().put(task.toRecordJson()).toString())
        var profileReads = 0
        val supervisor = DetachedTaskSupervisor(
            NoopLogger, records, isProfileTaskActive = { ++profileReads > 1 },
        )

        val status = supervisor.list().single()

        assertEquals(1, profileReads)
        assertEquals(task.id, status.task.id)
        assertTrue(status.running)
        assertEquals(LivenessOutcome.PROFILE_UNAVAILABLE, status.liveness)
    }

    @Test
    fun deniedForegroundLeaseNeverStartsProcess() {
        val marker = File(temporaryFolder.root, "must-not-exist")
        val supervisor = DetachedTaskSupervisor(NoopLogger, File(temporaryFolder.root, "records"),
            daemonDir = File(temporaryFolder.root, "daemon").path,
            acquireUserLease = { _, _ -> false })
        val result = supervisor.start("touch ${shellQuote(marker.path)}", temporaryFolder.root.path, ExecutionIdentity.USER, TerminalEnvironment.ANDROID)
        assertEquals("BACKGROUND_START_NOT_ALLOWED", (result as DaemonStartResult.Failed).code)
        assertFalse(marker.exists())
        assertTrue(supervisor.list().isEmpty())
    }

    @Test
    fun stopDuringLeaseAcquisitionNeverStartsProcess() {
        val marker = File(temporaryFolder.root, "must-not-exist")
        var released = false
        val supervisor = DetachedTaskSupervisor(NoopLogger, File(temporaryFolder.root, "records"),
            daemonDir = File(temporaryFolder.root, "daemon").path,
            acquireUserLease = { _, stop -> stop(); true },
            releaseUserLease = { released = true })
        val result = supervisor.start("touch ${shellQuote(marker.path)}", temporaryFolder.root.path, ExecutionIdentity.USER, TerminalEnvironment.ANDROID)
        assertEquals("TASK_CANCELLED", (result as DaemonStartResult.Failed).code)
        assertFalse(marker.exists())
        assertTrue(released)
    }

    @Test
    fun rootStartWithoutGrantIsRejectedBeforeLaunchingShell() {
        val supervisor = DetachedTaskSupervisor(NoopLogger, File(temporaryFolder.root, "records"), rootAvailable = { false })
        val result = supervisor.start("id", "/", ExecutionIdentity.ROOT, TerminalEnvironment.ANDROID)
        assertEquals("ROOT_REQUIRED", (result as DaemonStartResult.Failed).code)
    }

    @Test
    fun revokedProfileTaskRetainsRecordWhenOwnershipSafeStopFails() {
        val profile = TerminalProfileContribution(
            id = "revocable-native",
            label = "Revocable native",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding(
            ownerId = "plugin.revocable",
            executionEnvironment = environment,
            profile = profile,
            activationGeneration = 4,
            profileGeneration = 9,
        )
        val records = File(temporaryFolder.root, "profile-daemons.json")
        val taskId = "dm_revoke${java.util.UUID.randomUUID().toString().take(8)}"
        val persistedTask = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "owned-token")
            .put("command", "sleep 60")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "profile-daemons.log").absolutePath)
            .put("started_at", 1L)
        records.writeText(JSONArray().put(persistedTask).toString())
        var revoke: (() -> Unit)? = null
        var stopSucceeds = false
        var registrationCount = 0
        val stopAttempts = java.util.concurrent.atomic.AtomicInteger()
        fun supervisor() = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, _ ->
                stopAttempts.incrementAndGet()
                stopSucceeds
            },
            registerProfileProcess = { registered, surviveHostStop, processKey, callback ->
                assertEquals(binding, registered)
                assertTrue(surviveHostStop)
                assertEquals(taskId, processKey)
                registrationCount += 1
                revoke = callback
                AutoCloseable {}
            },
        )
        val firstSupervisor = supervisor()
        val secondSupervisor = supervisor()

        val listed = firstSupervisor.list()
        assertEquals(taskId, listed.single().task.id)
        assertTrue(listed.single().running)
        assertTrue("profile lease callback must be attached", revoke != null)
        assertEquals(1, registrationCount)

        assertEquals(taskId, secondSupervisor.list().single().task.id)
        assertEquals("two supervisors must share one task lease", 1, registrationCount)
        revoke!!.invoke()
        assertEquals(taskId, firstSupervisor.findTask(taskId)?.id)
        assertTrue("failed stop must retain the task record", records.readText().contains(taskId))

        stopSucceeds = true
        assertTrue(firstSupervisor.stop(taskId))
        assertEquals(2, stopAttempts.get())
        assertFalse(records.readText().contains(taskId))

        records.writeText(JSONArray().put(persistedTask).toString())
        assertEquals(taskId, secondSupervisor.list().single().task.id)
        assertEquals("released slot must allow a new lease registration", 2, registrationCount)
        assertTrue(secondSupervisor.stop(taskId))
    }

    @Test
    fun revokedRootTaskIsNotSignaledWhenRootAuthorizationIsUnavailable() {
        val profile = TerminalProfileContribution(
            id = "root-revocable",
            label = "Root revocable",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.root-revocable", environment, profile, 1, 2)
        val taskId = "dm_root${java.util.UUID.randomUUID().toString().take(8)}"
        val taskRecord = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "root-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "root")
            .put("environment", "android")
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").absolutePath)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(taskRecord).toString())
        var revoke: (() -> Unit)? = null
        var stopAttempts = 0
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            rootAvailable = { false },
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, _ -> stopAttempts++; true },            registerProfileProcess = { _, _, _, callback ->
                revoke = callback
                AutoCloseable {}
            },
        )

        val initial = supervisor.list().single()
        assertTrue(initial.running)
        revoke!!.invoke()
        assertEquals(0, stopAttempts)
        assertEquals(taskId, supervisor.findTask(taskId)?.id)
        assertTrue(records.readText().contains(taskId))
    }

    @Test
    fun revokedProfileCommandTaskIsStoppedAndItsRecordRemainsAvailable() {
        val profile = TerminalProfileContribution(
            id = "revocable-command",
            label = "Revocable command",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.revocable-command", environment, profile, 1, 3)
        val taskId = "job_revoke${java.util.UUID.randomUUID().toString().take(8)}"
        val taskRecord = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "command-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("command_task", true)
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").absolutePath)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(taskRecord).toString())
        var revoke: (() -> Unit)? = null
        var stopSucceeds = false
        val stopAttempts = java.util.concurrent.atomic.AtomicInteger()
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, removeFiles ->
                assertFalse("revocation must keep task logs", removeFiles)
                stopAttempts.incrementAndGet()
                stopSucceeds
            },
            registerProfileProcess = { registered, surviveHostStop, processKey, callback ->
                assertEquals(binding, registered)
                assertTrue(surviveHostStop)
                assertEquals(taskId, processKey)
                revoke = callback
                AutoCloseable {}
            },
        )

        assertTrue(supervisor.list().single().running)
        assertTrue("command task must register a revocation lease", revoke != null)
        revoke!!.invoke()
        assertEquals(1, stopAttempts.get())
        assertEquals(null, supervisor.findTask(taskId)?.completedAt)
        assertTrue(records.readText().contains(taskId))

        stopSucceeds = true
        revoke!!.invoke()
        val retained = supervisor.findTask(taskId)
        assertEquals(2, stopAttempts.get())
        assertTrue(retained?.completedAt != null)
        assertEquals("terminal profile revoked", retained?.endReason)
        assertTrue(records.readText().contains(taskId))
    }

    @Test
    fun missingProfileLeaseStopsOwnedCommandAndRetainsItsCompletedTaskId() {
        val profile = TerminalProfileContribution(
            id = "missing-lease-command",
            label = "Missing lease command",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.missing-lease", environment, profile, 1, 2)
        val taskId = "job_lease${java.util.UUID.randomUUID().toString().take(8)}"
        val record = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "owned-task-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("command_task", true)
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").path)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(record).toString())
        var stopSucceeds = false
        var stopAttempts = 0
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { task, removeFiles ->
                assertEquals("owned-task-token", task.token)
                assertFalse("revocation keeps task logs", removeFiles)
                stopAttempts += 1
                stopSucceeds
            },
            registerProfileProcess = { _, _, _, _ -> null },
        )

        val status = supervisor.list().single()
        val retained = supervisor.findTask(taskId)
        assertEquals(1, stopAttempts)
        assertTrue("a failed stop must not claim the process exited", status.running)
        assertEquals(LivenessOutcome.PROFILE_UNAVAILABLE, status.liveness)
        assertEquals(null, retained?.completedAt)
        assertTrue("task_id must remain available after failed fail-closed stop", records.readText().contains(taskId))

        stopSucceeds = true
        assertTrue("retained task_id must still be manually stoppable", supervisor.stopCommand(taskId))
        val completed = supervisor.findTask(taskId)
        assertEquals(2, stopAttempts)
        assertTrue(completed?.completedAt != null)
        assertEquals("stopped", completed?.endReason)
        assertTrue(records.readText().contains(taskId))
    }

    @Test
    fun missingRootProfileLeaseNeverSignalsWhenRootAuthorizationIsUnavailable() {
        val profile = TerminalProfileContribution(
            id = "missing-root-lease",
            label = "Missing root lease",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.missing-root-lease", environment, profile, 1, 2)
        val taskId = "job_rootlease${java.util.UUID.randomUUID().toString().take(8)}"
        val record = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "root-owned-task-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "root")
            .put("environment", "android")
            .put("command_task", true)
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").path)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(record).toString())
        var stopAttempts = 0
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            rootAvailable = { false },
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, _ -> stopAttempts += 1; true },
            registerProfileProcess = { _, _, _, _ -> null },
        )

        val status = supervisor.list().single()

        assertEquals(0, stopAttempts)
        assertTrue(status.running)
        assertEquals(LivenessOutcome.PROFILE_UNAVAILABLE, status.liveness)
        assertEquals(null, supervisor.findTask(taskId)?.completedAt)
        assertTrue("task_id must remain recoverable when root authorization is lost", records.readText().contains(taskId))
    }

    @Test
    fun naturallyExitedProfileTaskReleasesItsLease() {
        val profile = TerminalProfileContribution(
            id = "natural-exit-task",
            label = "Natural exit task",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.natural-exit", environment, profile, 1, 2)
        val taskId = "job_exit${java.util.UUID.randomUUID().toString().take(8)}"
        val taskRecord = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "natural-exit-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").path)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(taskRecord).toString())
        val processAlive = java.util.concurrent.atomic.AtomicBoolean(true)
        val leaseCloseCount = java.util.concurrent.atomic.AtomicInteger()
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to processAlive.get() } },
            registerProfileProcess = { registered, surviveHostStop, processKey, _ ->
                assertEquals(binding, registered)
                assertTrue(surviveHostStop)
                assertEquals(taskId, processKey)
                AutoCloseable { leaseCloseCount.incrementAndGet() }
            },
        )

        val running = supervisor.list().single()
        assertTrue(running.running)
        assertEquals(0, leaseCloseCount.get())

        processAlive.set(false)
        val exited = supervisor.list().single()
        assertFalse(exited.running)
        assertEquals(LivenessOutcome.CONFIRMED_EXITED, exited.liveness)
        assertTrue(exited.task.completedAt != null)
        assertEquals("natural exit must close its profile lease", 1, leaseCloseCount.get())
    }

    @Test
    fun failedProfileLeaseRegistrationDoesNotStrandTaskSlot() {
        val profile = TerminalProfileContribution(
            id = "retry-native",
            label = "Retry native",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.retry", environment, profile, 1, 1)
        val taskId = "dm_retry${java.util.UUID.randomUUID().toString().take(8)}"
        val taskRecord = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "retry-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").absolutePath)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(taskRecord).toString())
        var stopSucceeds = false
        var stopAttempts = 0
        var registrationAttempts = 0
        var retryRevoke: (() -> Unit)? = null
        fun supervisor(throwDuringRegistration: Boolean) = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, _ ->
                stopAttempts += 1
                stopSucceeds
            },
            registerProfileProcess = { _, _, _, revoke ->
                registrationAttempts += 1
                if (throwDuringRegistration) throw IllegalStateException("registration failed")
                retryRevoke = revoke
                AutoCloseable {}
            },
        )

        val failed = supervisor(throwDuringRegistration = true)
        val statusAfterFailure = failed.list().single()
        assertEquals(taskId, statusAfterFailure.task.id)
        assertTrue(statusAfterFailure.running)
        assertEquals(1, stopAttempts)
        assertTrue(records.readText().contains(taskId))

        val recovered = supervisor(throwDuringRegistration = false)
        assertEquals(taskId, recovered.list().single().task.id)
        assertEquals(2, registrationAttempts)
        stopSucceeds = true
        retryRevoke!!.invoke()
        assertTrue(recovered.findTask(taskId)?.completedAt != null)
    }

    @Test
    fun concurrentProfileLeaseAttachWaitIsBounded() {
        val profile = TerminalProfileContribution(
            id = "bounded-native",
            label = "Bounded native",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android",
            shellPayload = { "sh" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("plugin.bounded", environment, profile, 2, 3)
        val taskId = "dm_bound${java.util.UUID.randomUUID().toString().take(8)}"
        val taskRecord = JSONObject()
            .put("id", taskId)
            .put("pid", 1234)
            .put("token", "bounded-token")
            .put("command", "sleep 30")
            .put("cwd", "/data/local/tmp/eta")
            .put("identity", "user")
            .put("environment", "android")
            .put("terminal_profile_id", profile.id)
            .put("terminal_profile_owner_id", binding.ownerId)
            .put("terminal_profile_generation", binding.profileGeneration)
            .put("log_path", File(temporaryFolder.root, "$taskId.log").absolutePath)
            .put("started_at", 1L)
        val records = File(temporaryFolder.root, "$taskId.json")
        records.writeText(JSONArray().put(taskRecord).toString())
        val registrationEntered = CountDownLatch(1)
        val finishRegistration = CountDownLatch(1)
        val revokeRef = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val registrationCount = java.util.concurrent.atomic.AtomicInteger()
        val taskStopped = java.util.concurrent.atomic.AtomicBoolean(false)
        fun supervisor(attachTimeoutMs: Long) = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = records,
            isProfileTaskActive = { true },
            profileBindingProvider = { id -> binding.takeIf { it.profile.id == id } },
            probeTaskLiveness = { tasks -> tasks.associate { it.id to true } },
            stopTaskProcessOverride = { _, _ ->
                taskStopped.set(true)
                true
            },
            profileTaskLeaseAttachTimeoutMs = attachTimeoutMs,
            registerProfileProcess = { _, _, _, revoke ->
                registrationCount.incrementAndGet()
                registrationEntered.countDown()
                check(finishRegistration.await(5, TimeUnit.SECONDS))
                revokeRef.set(revoke)
                AutoCloseable {}
            },
        )
        val first = supervisor(500)
        val second = supervisor(80)
        val firstFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val firstThread = thread(name = "profile-lease-attach-test") {
            try {
                first.list()
            } catch (failure: Throwable) {
                firstFailure.set(failure)
            }
        }

        assertTrue(registrationEntered.await(5, TimeUnit.SECONDS))
        val startNanos = System.nanoTime()
        val status = second.list().single()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("bounded waiter must return promptly, elapsed=${elapsedMs}ms", elapsedMs < 1_000)
        assertEquals(taskId, status.task.id)
        assertTrue(status.running)
        assertEquals(1, registrationCount.get())

        finishRegistration.countDown()
        firstThread.join(5_000)
        assertFalse("lease registration owner must finish", firstThread.isAlive)
        assertEquals(null, firstFailure.get())
        revokeRef.get()!!.invoke()
        assertTrue(taskStopped.get())
        assertTrue(first.findTask(taskId)?.completedAt != null)
    }

    @Test
    fun startedTaskKeepsRunningAfterLauncherExits() {
        assumePosixShell()
        assumePosixFileSystem()
        val supervisor = newSupervisor()
        val result = supervisor.start(
            command = "sleep 30",
            cwd = temporaryFolder.root.absolutePath,
            identity = ExecutionIdentity.USER,
            environment = TerminalEnvironment.ANDROID,
        )
        assertTrue("$result", result is DaemonStartResult.Started)
        val task = (result as DaemonStartResult.Started).task

        // start 返回后宿主进程仍被托管；任务不依赖前台命令会话。
        assertTrue(ProcessHandle.of(task.pid).map { it.isAlive }.orElse(false))

        val statuses = supervisor.list()
        assertEquals(1, statuses.size)
        assertTrue(statuses.single().running)

        assertTrue(supervisor.stop(task.id))
        assertTrue(supervisor.list().isEmpty())
    }

    @Test
    fun logsRemainReadableAfterTaskExits() {
        assumePosixShell()
        assumePosixFileSystem()
        val supervisor = newSupervisor()
        val result = supervisor.start(
            command = "for i in 1 2 3; do echo line\$i; done",
            cwd = temporaryFolder.root.absolutePath,
            identity = ExecutionIdentity.USER,
            environment = TerminalEnvironment.ANDROID,
        )
        assertTrue("$result", result is DaemonStartResult.Started)
        val task = (result as DaemonStartResult.Started).task

        assertTrue("task should exit shortly", awaitExited(supervisor, task.id))

        val logs = supervisor.readLogs(task.id)
        assertTrue(logs.ok)
        assertTrue(logs.text.contains("line1"))
        assertTrue(logs.text.contains("line3"))

        // 已退出任务保留记录供查看日志，stop 负责清理。
        assertTrue(supervisor.stop(task.id))
        assertTrue(supervisor.list().isEmpty())
        assertFalse(supervisor.readLogs(task.id).ok)
    }

    @Test
    fun runningTaskIsAdoptedByNewSupervisorInstance() {
        assumePosixShell()
        assumePosixFileSystem()
        val first = newSupervisor()
        val started = first.start(
            command = "sleep 30",
            cwd = temporaryFolder.root.absolutePath,
            identity = ExecutionIdentity.USER,
            environment = TerminalEnvironment.ANDROID,
        )
        assertTrue("$started", started is DaemonStartResult.Started)
        val task = (started as DaemonStartResult.Started).task

        // 模拟 App 重启：新实例加载同一份记录文件，仍应认领存活进程并能停止它。
        val second = newSupervisor()
        val statuses = second.list()
        assertEquals(1, statuses.size)
        assertEquals(task.id, statuses.single().task.id)
        assertTrue(statuses.single().running)
        assertTrue(second.stop(task.id))
    }

    @Test
    fun rejectsStartBeyondCapacity() {
        assumePosixShell()
        assumePosixFileSystem()
        val supervisor = newSupervisor()
        val started = mutableListOf<DetachedTask>()
        try {
            repeat(DetachedTaskSupervisor.MAX_TASKS) {
                val result = supervisor.start(
                    command = "sleep 30",
                    cwd = temporaryFolder.root.absolutePath,
                    identity = ExecutionIdentity.USER,
                    environment = TerminalEnvironment.ANDROID,
                )
                assertTrue("$result", result is DaemonStartResult.Started)
                started += (result as DaemonStartResult.Started).task
            }
            val overflow = supervisor.start(
                command = "sleep 30",
                cwd = temporaryFolder.root.absolutePath,
                identity = ExecutionIdentity.USER,
                environment = TerminalEnvironment.ANDROID,
            )
            assertTrue("$overflow", overflow is DaemonStartResult.Failed)
            assertEquals("MAX_TASKS_REACHED", (overflow as DaemonStartResult.Failed).code)
        } finally {
            started.forEach { supervisor.stop(it.id) }
        }
    }

    @Test
    fun stopCleansRecordOfDeadTask() {
        assumePosixShell()
        assumePosixFileSystem()
        val supervisor = newSupervisor()
        writeRecord(pid = 4_000_000_000L, token = "any-token")
        assertEquals(1, supervisor.list().size)
        assertFalse(supervisor.list().single().running)
        assertTrue(supervisor.stop("dm_stale01"))
        assertTrue(supervisor.list().isEmpty())
    }

    @Test
    fun unknownEnvironmentCannotBeDecodedAsAndroid() {
        val failure = runCatching {
            JSONObject()
                .put("id", "dm_future01")
                .put("pid", 1234)
                .put("token", "future-token")
                .put("command", "must-not-run")
                .put("cwd", "/")
                .put("identity", "user")
                .put("environment", "future-linux-plugin")
                .put("log_path", "/tmp/future.log")
                .put("started_at", 0)
                .toDetachedTask()
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun legacyRecordWithoutEnvironmentRemainsAndroid() {
        val task = JSONObject()
            .put("id", "dm_legacy01")
            .put("pid", 1234)
            .put("token", "legacy-token")
            .put("command", "true")
            .put("cwd", "/")
            .put("identity", "user")
            .put("log_path", "/tmp/legacy.log")
            .put("started_at", 0)
            .toDetachedTask()

        assertEquals(TerminalEnvironment.ANDROID, task.environment)
    }

    @Test
    fun persistedKnownEnvironmentsRemainReadable() {
        TerminalEnvironment.entries.forEach { environment ->
            val task = JSONObject()
                .put("id", "dm_known01")
                .put("pid", 1234)
                .put("token", "known-token")
                .put("command", "true")
                .put("cwd", "/")
                .put("identity", "user")
                .put("environment", environment.wireName)
                .put("log_path", "/tmp/known.log")
                .put("started_at", 0)
                .toDetachedTask()

            assertEquals(environment, task.environment)
        }
    }

    @Test
    fun unknownBackendCannotBeDecodedAsChroot() {
        val failure = runCatching {
            JSONObject()
                .put("id", "dm_future01")
                .put("pid", 1234)
                .put("token", "future-token")
                .put("command", "must-not-run")
                .put("cwd", "/workspace")
                .put("identity", "user")
                .put("environment", TerminalEnvironment.CUSTOM_LINUX.wireName)
                .put("backend", "future-backend")
                .put("terminal_profile_id", "future-linux-profile")
                .put("log_path", "/workspace/daemon/dm_future01.log")
                .put("started_at", 0)
                .toDetachedTask()
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun terminalProfileIdRoundTripsAlongsideLegacyEnvironment() {
        val task = JSONObject()
            .put("id", "dm_profile01")
            .put("pid", 1234)
            .put("token", "profile-token")
            .put("command", "true")
            .put("cwd", "/workspace")
            .put("identity", "user")
            .put("environment", TerminalEnvironment.ALPINE.wireName)
            .put("terminal_profile_id", "alpine")
            .put("terminal_profile_owner_id", "builtin.linux")
            .put("terminal_profile_generation", 7L)
            .put("log_path", "/tmp/profile.log")
            .put("started_at", 0)
            .toDetachedTask()

        assertEquals(TerminalEnvironment.ALPINE, task.environment)
        assertEquals("alpine", task.terminalProfileId)
        assertEquals("alpine", task.toRecordJson().getString("terminal_profile_id"))
        assertEquals("builtin.linux", task.toRecordJson().getString("terminal_profile_owner_id"))
        assertEquals(7L, task.toRecordJson().getLong("terminal_profile_generation"))
        assertEquals("builtin.linux", task.terminalProfileOwnerId)
        assertEquals(7L, task.terminalProfileGeneration)
        assertEquals(LinuxExecutionBackend.CHROOT, task.backend)
        assertEquals("chroot", task.toRecordJson().getString("backend"))
    }

    @Test
    fun knownProfileRecordWithoutActivationBindingIsUnavailable() {
        val task = JSONObject()
            .put("id", "dm_legacy_profile")
            .put("pid", 1234)
            .put("token", "legacy-profile-token")
            .put("command", "must-not-run")
            .put("cwd", "/workspace")
            .put("identity", "root")
            .put("environment", TerminalEnvironment.ALPINE.wireName)
            .put("terminal_profile_id", "alpine")
            .put("backend", LinuxExecutionBackend.CHROOT.wireName)
            .put("log_path", "/tmp/legacy-profile.log")
            .put("started_at", 0)
            .toDetachedTask()

        assertFalse(task.terminalProfileActive())
    }

    @Test
    fun linuxTaskWithoutProfileIsUnavailableWhenBackendAndIdentityDisagree() {
        val task = JSONObject()
            .put("id", "dm_mismatch01")
            .put("pid", 1234)
            .put("token", "mismatch-token")
            .put("command", "must-not-run")
            .put("cwd", "/workspace")
            .put("identity", "user")
            .put("environment", TerminalEnvironment.CUSTOM_LINUX.wireName)
            .put("backend", LinuxExecutionBackend.CHROOT.wireName)
            .put("log_path", "/workspace/daemon/dm_mismatch01.log")
            .put("started_at", 0)
            .toDetachedTask()

        assertFalse(task.terminalProfileActive())
    }

    @Test
    fun unknownTerminalProfileIsPreservedButUnavailable() {
        val task = JSONObject()
            .put("id", "dm_future01")
            .put("pid", 1234)
            .put("token", "future-token")
            .put("command", "must-not-run")
            .put("cwd", "/workspace")
            .put("identity", "user")
            .put("environment", TerminalEnvironment.DEBIAN.wireName)
            .put("terminal_profile_id", "future-linux-profile")
            .put("log_path", "/tmp/future.log")
            .put("started_at", 0)
            .toDetachedTask()

        assertEquals(TerminalEnvironment.DEBIAN, task.environment)
        assertFalse(task.terminalProfileActive())
        assertEquals("future-linux-profile", task.toRecordJson().getString("terminal_profile_id"))
    }

    @Test
    fun unknownEnvironmentRecordIsNotAdoptedAndSurvivesOtherRecordUpdates() {
        val supervisor = newSupervisor()
        val recordsFile = File(temporaryFolder.root, "terminal-daemons.json")
        val completedTask = JSONObject()
            .put("id", "job_done001")
            .put("pid", 4_000_000_000L)
            .put("token", "known-token")
            .put("command", "already-done")
            .put("cwd", temporaryFolder.root.absolutePath)
            .put("identity", "user")
            .put("environment", TerminalEnvironment.ANDROID.wireName)
            .put("log_path", File(temporaryFolder.root, "done.log").absolutePath)
            .put("started_at", 1)
            .put("command_task", true)
            .put("completed_at", 2)
            .put("exit_code", 0)
        val unknownRecord = JSONObject()
            .put("id", "dm_future01")
            .put("pid", 4_000_000_001L)
            .put("token", "future-token")
            .put("command", "must-not-run")
            .put("cwd", temporaryFolder.root.absolutePath)
            .put("identity", "user")
            .put("environment", "future-linux-plugin")
            .put("log_path", File(temporaryFolder.root, "future.log").absolutePath)
            .put("started_at", 3)
        recordsFile.writeText(JSONArray().put(completedTask).put(unknownRecord).toString())

        assertEquals(listOf("job_done001"), supervisor.list().map { it.task.id })
        assertTrue(supervisor.markCompletionNotified("job_done001"))

        val updatedRecords = JSONArray(recordsFile.readText())
        assertEquals(2, updatedRecords.length())
        assertTrue(updatedRecords.getJSONObject(0).getBoolean("completion_notified"))
        assertEquals("dm_future01", updatedRecords.getJSONObject(1).getString("id"))
        assertEquals("future-linux-plugin", updatedRecords.getJSONObject(1).getString("environment"))
        assertEquals(listOf("job_done001"), supervisor.list().map { it.task.id })
    }

    @Test
    fun unknownBackendRecordSurvivesOtherRecordUpdates() {
        val supervisor = newSupervisor()
        val recordsFile = File(temporaryFolder.root, "terminal-daemons.json")
        val completedTask = JSONObject()
            .put("id", "job_done001")
            .put("pid", 4_000_000_000L)
            .put("token", "known-token")
            .put("command", "already-done")
            .put("cwd", temporaryFolder.root.absolutePath)
            .put("identity", "user")
            .put("environment", TerminalEnvironment.ANDROID.wireName)
            .put("log_path", File(temporaryFolder.root, "done.log").absolutePath)
            .put("started_at", 1)
            .put("command_task", true)
            .put("completed_at", 2)
            .put("exit_code", 0)
        val unknownBackendRecord = JSONObject()
            .put("id", "dm_future01")
            .put("pid", 4_000_000_001L)
            .put("token", "future-token")
            .put("command", "must-not-run")
            .put("cwd", temporaryFolder.root.absolutePath)
            .put("identity", "user")
            .put("environment", TerminalEnvironment.ANDROID.wireName)
            .put("backend", "future-backend")
            .put("log_path", File(temporaryFolder.root, "future.log").absolutePath)
            .put("started_at", 3)
        recordsFile.writeText(JSONArray().put(completedTask).put(unknownBackendRecord).toString())

        assertEquals(listOf("job_done001"), supervisor.list().map { it.task.id })
        assertTrue(supervisor.markCompletionNotified("job_done001"))

        val updatedRecords = JSONArray(recordsFile.readText())
        assertEquals(2, updatedRecords.length())
        assertEquals("future-backend", updatedRecords.getJSONObject(1).getString("backend"))
        assertEquals("dm_future01", updatedRecords.getJSONObject(1).getString("id"))
    }

    @Test
    fun stopWithMismatchedTokenDoesNotSignalProcess() {
        // PID 复用防护依赖 /proc/<pid>/environ 的 token 校验，无 /proc 的宿主上没有可校验通道。
        assumeTrue("/proc is required for token verification", File("/proc").isDirectory)
        val supervisor = newSupervisor()
        val self = ProcessHandle.current()
        writeRecord(pid = self.pid(), token = "stale-token")

        assertTrue(supervisor.stop("dm_stale01"))
        assertTrue("own process must survive the mismatched-token stop", self.isAlive)
        assertTrue(supervisor.list().isEmpty())
    }

    @Test
    fun linuxTaskPathsTranslateToHostDaemonDir() {
        val supervisor = newSupervisor()
        val linuxTask = DetachedTask(
            id = "dm_linux01",
            pid = 1234,
            token = "token",
            command = "python3 -m http.server",
            cwd = "/workspace",
            identity = ExecutionIdentity.ROOT,
            environment = TerminalEnvironment.DEBIAN,
            logPath = "/workspace/daemon/dm_linux01.log",
            startedAt = 0L,
        )
        val androidTask = linuxTask.copy(
            environment = TerminalEnvironment.ANDROID,
            logPath = "/data/local/tmp/eta/daemon/dm_android01.log",
        )

        assertEquals(
            "/data/local/tmp/eta/daemon/dm_linux01.log",
            supervisor.hostDaemonPath(linuxTask, linuxTask.logPath),
        )
        assertEquals(
            "/data/local/tmp/eta/daemon/dm_linux01.pid",
            supervisor.hostDaemonPath(linuxTask, linuxTask.logPath.removeSuffix(".log") + ".pid"),
        )
        // Android 任务的路径原样保留。
        assertEquals(
            androidTask.logPath,
            supervisor.hostDaemonPath(androidTask, androidTask.logPath),
        )
    }

    private fun writeRecord(pid: Long, token: String) {
        val records = JSONArray().put(
            JSONObject()
                .put("id", "dm_stale01")
                .put("pid", pid)
                .put("token", token)
                .put("command", "fake")
                .put("cwd", temporaryFolder.root.absolutePath)
                .put("identity", "user")
                .put("environment", TerminalEnvironment.ANDROID.wireName)
                .put("log_path", File(temporaryFolder.root, "daemon/dm_stale01.log").absolutePath)
                .put("started_at", System.currentTimeMillis())
        )
        File(temporaryFolder.root, "terminal-daemons.json").writeText(records.toString())
    }

    private fun awaitExited(
        supervisor: DetachedTaskSupervisor,
        id: String,
        timeoutMs: Long = 5_000,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val status = supervisor.list().firstOrNull { it.task.id == id } ?: return true
            if (!status.running) return true
            Thread.sleep(150)
        }
        return false
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
