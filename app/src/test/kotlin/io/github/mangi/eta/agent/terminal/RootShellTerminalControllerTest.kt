package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.testing.assumePosixFileSystem
import io.github.mangi.eta.testing.assumePosixShell
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths

class RootShellTerminalControllerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun profilelessAndroidUsesBuiltinDefaultWhileLinuxStillRequiresProfile() {
        val android = RootShellTerminalController(NoopLogger)
        val linux = RootShellTerminalController(
            NoopLogger,
            executionContext = TerminalExecutionContext(TerminalEnvironment.ALPINE, null),
        )
        try {
            val androidOpen = JSONObject(android.executeTool("terminal", JSONObject()
                .put("action", "open").put("identity", "user")))
            assertTrue(androidOpen.getBoolean("ok"))
            assertEquals("open", androidOpen.getString("action"))
            assertEquals("android", androidOpen.getString("environment"))
            assertTrue(
                !androidOpen.has("terminal_profile_id") || androidOpen.isNull("terminal_profile_id"),
            )
            assertEquals("open", androidOpen.getString("status"))
            assertTrue(JSONObject(android.executeTool("terminal", JSONObject()
                .put("action", "close").put("session_id", androidOpen.getString("session_id"))))
                .getBoolean("ok"))

            val linuxOpen = JSONObject(linux.executeTool("terminal", JSONObject()
                .put("action", "open").put("identity", "user").put("environment", "linux")))
            assertFalse(linuxOpen.getBoolean("ok"))
            assertEquals("TERMINAL_PROFILE_REQUIRED", linuxOpen.getString("code"))
        } finally {
            android.closeAll()
            linux.closeAll()
        }
    }

    /** adb 只能显式选用，绝不能在缺能力时降级成别的身份偷偷跑掉。 */
    @Test
    fun adbIdentityFailsLoudlyInsteadOfFallingBack() {
        val supervisor = DetachedTaskSupervisor(NoopLogger, File(temporaryFolder.root, "jobs.json"),
            daemonDir = File(temporaryFolder.root, "logs").path, rootAvailable = { false })
        val jobs = BackgroundTerminalJobs(supervisor, NoopLogger)
        val controller = RootShellTerminalController(NoopLogger, detachedSupervisor = supervisor,
            backgroundJobs = jobs, rootAvailable = { false })
        try {
            val command = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("command", "id -u").put("identity", "adb").put("timeout_ms", 5_000)))
            assertFalse(command.getBoolean("ok"))
            assertEquals("ADB_REQUIRED", command.getString("code"))

            val session = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "open").put("identity", "adb")))
            assertEquals("ADB_SESSION_UNSUPPORTED", session.getString("code"))

            val job = JSONObject(controller.executeTool("terminal_job", JSONObject()
                .put("action", "start").put("command", "true").put("identity", "adb")))
            assertEquals("ADB_JOB_UNSUPPORTED", job.getString("code"))

            val daemon = JSONObject(controller.executeTool("terminal_daemon", JSONObject()
                .put("action", "start").put("command", "true").put("identity", "adb")))
            assertEquals("ADB_DAEMON_UNSUPPORTED", daemon.getString("code"))

            val file = JSONObject(controller.fileTool("read_file", JSONObject()
                .put("path", "a.txt").put("identity", "adb")))
            assertEquals("ADB_REQUIRED", file.getString("code"))

            // 认不出的身份是参数错误，不能悄悄落到默认身份上。
            assertThrows(IllegalArgumentException::class.java) {
                controller.executeTool("terminal", JSONObject().put("command", "id -u").put("identity", "shell"))
            }
        } finally {
            controller.closeAll()
            jobs.close()
        }
    }

    @Test
    fun terminalLogsDoNotContainCommandOrWorkingDirectory() {
        assumePosixShell()
        assumePosixFileSystem()
        val logger = RecordingLogger()
        val controller = RootShellTerminalController(logger)
        val cwd = temporaryFolder.newFolder("sensitive_cwd_marker").absolutePath
        val command = "printf sensitive_command_marker"

        try {
            val result = JSONObject(
                controller.executeTool("terminal", JSONObject().put("action", "exec")
                    .put("command", command)
                    .put("cwd", cwd)
                    .put("timeout_ms", 5_000)
                    .put("identity", "user")
                    .put("merge_stderr", false)
                )
            )

            assertTrue(result.toString(), result.getBoolean("ok"))
            val logs = logger.messages.joinToString("\n")
            assertTrue(logs, logs.contains("action=exec"))
            assertTrue(logs, logs.contains("commandChars=${command.length}"))
            assertFalse(logs, logs.contains("sensitive_command_marker"))
            assertFalse(logs, logs.contains("sensitive_cwd_marker"))
            assertFalse(logs, logs.contains(cwd))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun unavailableTerminalProfileFailsBeforeStartingAShell() {
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        try {
            val exec = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "exec")
                .put("command", "must-not-run")
                .put("terminal_profile_id", "missing-profile")))
            val open = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "open")
                .put("terminal_profile_id", "missing-profile")))

            assertEquals("TERMINAL_PROFILE_UNAVAILABLE", exec.getString("code"))
            assertEquals("TERMINAL_PROFILE_UNAVAILABLE", open.getString("code"))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun documentUriIsRejectedBeforeResolvingHostFileEnvironment() {
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        try {
            val result = JSONObject(controller.fileTool(
                "read_file",
                JSONObject().put("path", "content://example/document/1"),
            ))
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertEquals("UNSUPPORTED_FILE_REFERENCE", result.getString("code"))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun profilesActionReturnsOnlyTheActiveProfileListContract() {
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        try {
            val result = JSONObject(controller.executeTool("terminal", JSONObject().put("action", "profiles")))

            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("profiles", result.getString("action"))
            assertEquals(0, result.getJSONArray("profiles").length())
            assertFalse(result.toString().contains("rootfs_path"))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun persistentAndroidLaunchesUseDefaultButLinuxRequiresProfile() {
        val records = File(temporaryFolder.root, "terminal-daemons.json")
        val supervisor = DetachedTaskSupervisor(
            NoopLogger,
            records,
            daemonDir = File(temporaryFolder.root, "daemon").path,
            rootAvailable = { false },
        )
        val jobs = BackgroundTerminalJobs(supervisor, NoopLogger)
        val controller = RootShellTerminalController(
            NoopLogger,
            detachedSupervisor = supervisor,
            backgroundJobs = jobs,
            rootAvailable = { false },
        )
        var androidJobId: String? = null
        var androidDaemonId: String? = null
        try {
            val open = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "open").put("identity", "user")))
            assertFalse("Android default must reach launch rather than profile-required validation", open.optString("code") == "TERMINAL_PROFILE_REQUIRED")
            if (open.optBoolean("ok")) {
                controller.executeTool("terminal", JSONObject().put("action", "close").put("session_id", open.getString("session_id")))
            }
            val androidJob = JSONObject(controller.executeTool("terminal_job", JSONObject()
                .put("action", "start").put("command", "sleep 30").put("identity", "user").put("environment", "android")))
            assertFalse(androidJob.toString(), androidJob.optString("code") == "TERMINAL_PROFILE_REQUIRED")
            if (androidJob.optBoolean("ok")) androidJobId = androidJob.getString("job_id")

            val androidDaemon = JSONObject(controller.executeTool("terminal_daemon", JSONObject()
                .put("action", "start").put("command", "sleep 30").put("identity", "user").put("environment", "android")))
            assertFalse(androidDaemon.toString(), androidDaemon.optString("code") == "TERMINAL_PROFILE_REQUIRED")
            if (androidDaemon.optBoolean("ok")) androidDaemonId = androidDaemon.getString("task_id")

            assertTrue("Android terminal_job should start using the built-in default: $androidJob", androidJob.optBoolean("ok"))
            assertTrue(jobs.stop(androidJob.getString("job_id")).contains("\"ok\":true"))
            assertFalse(
                "Android daemon must reach the launch path; this host may lack POSIX sh: $androidDaemon",
                androidDaemon.optString("code") == "TERMINAL_PROFILE_REQUIRED",
            )
            if (androidDaemon.optBoolean("ok")) {
                assertTrue(JSONObject(controller.executeTool("terminal_daemon", JSONObject()
                    .put("action", "stop").put("task_id", androidDaemon.getString("task_id")))).getBoolean("ok"))
            }

            val linuxJob = JSONObject(controller.executeTool("terminal_job", JSONObject()
                .put("action", "start").put("command", "true").put("identity", "user").put("environment", "linux")))
            val linuxDaemon = JSONObject(controller.executeTool("terminal_daemon", JSONObject()
                .put("action", "start").put("command", "true").put("identity", "user").put("environment", "linux")))
            listOf(linuxJob, linuxDaemon).forEach { result ->
                assertFalse(result.toString(), result.optBoolean("ok", false))
                assertEquals("TERMINAL_PROFILE_REQUIRED", result.getString("code"))
            }
            assertTrue("completed background command records may be retained; no task should remain running", supervisor.list().none { it.running })

            val taskIdsBeforeInvalidProfiles = supervisor.list().map { it.task.id }.toSet()
            val invalidProfileCalls = listOf(
                JSONObject(controller.executeTool("terminal", JSONObject()
                    .put("action", "open").put("identity", "user").put("terminal_profile_id", "missing-profile"))),
                JSONObject(controller.executeTool("terminal_job", JSONObject()
                    .put("action", "start").put("command", "true").put("terminal_profile_id", "missing-profile"))),
                JSONObject(controller.executeTool("terminal_daemon", JSONObject()
                    .put("action", "start").put("command", "true").put("terminal_profile_id", "missing-profile"))),
            )
            invalidProfileCalls.forEach { result ->
                assertFalse(result.toString(), result.optBoolean("ok", false))
                assertEquals("TERMINAL_PROFILE_UNAVAILABLE", result.getString("code"))
            }
            assertTrue("invalid profile requests must not create additional tasks", supervisor.list().all { it.task.id in taskIdsBeforeInvalidProfiles })
        } finally {
            androidJobId?.let { jobs.stop(it) }
            androidDaemonId?.let { supervisor.stop(it) }
            controller.closeAll()
            jobs.close()
        }
    }

    @Test
    fun terminalExecAcceptsExtraFieldsAndUsesExecutionDefaults() {
        assumePosixShell()
        assumePosixFileSystem()
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        try {
            val result = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "EXEC").put("command", "printf result")
                .put("identity", "USER").put("environment", "ANDROID")
                .put("cwd", temporaryFolder.root.path).put("timeout_ms", "5000")
                .put("unused", true)))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("result", result.getString("stdout"))
            assertEquals("user", result.getString("identity"))
        } finally { controller.closeAll() }
    }

    @Test
    fun longCommandsCanWriteFiles() {
        assumePosixShell()
        assumePosixFileSystem()
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        val content = "a".repeat(20_000)
        try {
            val result = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "exec").put("cwd", temporaryFolder.root.path)
                .put("command", "cat > note.txt <<'EOF'\n$content\nEOF")))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("$content\n", File(temporaryFolder.root, "note.txt").readText())
        } finally { controller.closeAll() }
    }

    @Test
    fun oneShotReturnsObservedRuntimeWithoutMixingMetadataIntoOutput() {
        assumePosixShell()
        assumePosixFileSystem()
        val controller = RootShellTerminalController(NoopLogger)
        try {
            val args = JSONObject().put("action", "exec").put("command", "printf visible_output")
                .put("identity", "user").put("cwd", temporaryFolder.root.absolutePath)
            val result = JSONObject(controller.executeTool("terminal", args))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("visible_output", result.getString("stdout"))
            assertEquals("exited", result.getString("status"))
            assertEquals("exec", result.getString("action"))
            val runtime = result.getJSONObject("runtime")
            assertEquals("user", runtime.getString("host_identity"))
            assertTrue(runtime.toString(), runtime.getInt("uid") >= 0)
            assertFalse(runtime.getString("shell_provider").isBlank())
            assertTrue(runtime.getJSONArray("available_commands").toString().contains("sh"))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun outputJustOverDisplayLimitIsMarkedTruncated() {
        assumePosixShell()
        assumePosixFileSystem()
        val controller = RootShellTerminalController(NoopLogger)
        try {
            val result = JSONObject(controller.executeTool("terminal", JSONObject()
                .put("action", "exec")
                .put("command", "awk 'BEGIN { for (i=0;i<50001;i++) printf \"x\" }'")
                .put("identity", "user")
                .put("cwd", temporaryFolder.root.absolutePath)))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertTrue(result.toString(), result.getBoolean("stdout_truncated"))
            assertFalse(result.getString("stdout").contains("__ETA_RUNTIME_"))
        } finally {
            controller.closeAll()
        }
    }

    @Test
    fun runtimeProbeHandlesPartialHeaderAndDistinguishesGuestUid() {
        val marker = TerminalExecutionProbe.marker()
        assertEquals("", TerminalExecutionProbe.extract(marker.take(10), marker, ExecutionIdentity.USER, TerminalEnvironment.ANDROID).text)
        val text = "$marker:begin\nuid=0\nprovider=sh\ncommand=sh\n$marker:end\nhello"
        val parsed = TerminalExecutionProbe.extract(text, marker, ExecutionIdentity.USER, TerminalEnvironment.ALPINE)
        assertEquals("hello", parsed.text)
        assertEquals("guest", parsed.runtime!!.getString("uid_scope"))
        assertEquals("user", parsed.runtime.getString("host_identity"))
    }

    @Test
    fun linuxEnvironmentRequiresInstallationAndRootIdentity() {
        val missingController = RootShellTerminalController(
            logger = NoopLogger,
            linuxRootfsPath = File(temporaryFolder.root, "missing-rootfs").absolutePath,
        )
        try {
            val missing = JSONObject(
                missingController.executeTool("terminal", JSONObject().put("action", "exec")
                    .put("command", "python3 --version")
                    .put("cwd", temporaryFolder.root.absolutePath)
                    .put("timeout_ms", 5_000)
                    .put("identity", "root")
                    .put("merge_stderr", false)
                    .put("environment", "linux")
                ),
            )
            assertFalse(missing.toString(), missing.getBoolean("ok"))
            assertEquals("LINUX_ENVIRONMENT_NOT_READY", missing.getString("code"))
        } finally {
            missingController.closeAll()
        }

        val rootfs = temporaryFolder.newFolder("ready-rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/busybox").writeText("busybox")
        File(rootfs, AlpineEnvironmentPaths.READY_MARKER).writeText("version=3.24.1\n")
        val readyController = RootShellTerminalController(
            logger = NoopLogger,
            linuxRootfsPath = rootfs.absolutePath,
        )
        try {
            val user = JSONObject(
                readyController.executeTool("terminal", JSONObject().put("action", "exec")
                    .put("command", "id")
                    .put("cwd", temporaryFolder.root.absolutePath)
                    .put("timeout_ms", 5_000)
                    .put("identity", "user")
                    .put("merge_stderr", false)
                    .put("environment", "linux")
                ),
            )
            assertFalse(user.toString(), user.getBoolean("ok"))
            assertEquals("LINUX_ENVIRONMENT_REQUIRES_ROOT", user.getString("code"))
        } finally {
            readyController.closeAll()
        }

        var requestedEnvironment: TerminalEnvironment? = null
        val debianController = RootShellTerminalController(
            logger = NoopLogger,
            linuxRootfsPathProvider = { environment, _ ->
                requestedEnvironment = environment
                if (environment == TerminalEnvironment.DEBIAN) {
                    File(temporaryFolder.root, "missing-debian-rootfs").absolutePath
                } else {
                    null
                }
            },
            selectedLinuxEnvironmentProvider = { TerminalEnvironment.DEBIAN },
        )
        try {
            val result = JSONObject(
                debianController.executeTool("terminal", JSONObject().put("action", "exec")
                    .put("command", "python3 --version")
                    .put("timeout_ms", 5_000)
                    .put("identity", "root")
                    .put("merge_stderr", false)
                    .put("environment", "linux")
                ),
            )
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertEquals("LINUX_ENVIRONMENT_NOT_READY", result.getString("code"))
            assertEquals(TerminalEnvironment.DEBIAN, requestedEnvironment)
        } finally {
            debianController.closeAll()
        }
    }

    @Test
    fun longTerminalOutputKeepsTailSoBuildErrorsRemainVisible() {
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        try {
            val command = "i=1; while [ \"\$i\" -le 2200 ]; do printf 'progress line %04d\\n' \"\$i\"; i=\$((i+1)); done; printf 'FINAL_BUILD_ERROR: missing semicolon\\n'"
            val result = JSONObject(
                controller.executeTool(
                    "terminal",
                    JSONObject()
                        .put("action", "exec")
                        .put("command", command)
                        .put("identity", "user")
                        .put("cwd", temporaryFolder.root.absolutePath),
                ),
            )
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertTrue(result.getBoolean("stdout_truncated"))
            val stdout = result.getString("stdout")
            assertTrue("截断提示应在开头", stdout.startsWith("...[earlier output truncated]\n"))
            assertTrue("末尾编译错误必须保留", stdout.contains("FINAL_BUILD_ERROR: missing semicolon"))
            assertFalse("早期进度行应被裁掉", stdout.contains("progress line 0001"))
        } finally {
            controller.closeAll()
        }
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private class RecordingLogger : AgentLogger {
        val messages = mutableListOf<String>()

        override fun debug(message: () -> String) {
            messages += message()
        }

        override fun info(message: String) {
            messages += message
        }

        override fun warn(message: String) {
            messages += message
        }

        override fun error(message: String, throwable: Throwable?) {
            messages += message
        }
    }
}
