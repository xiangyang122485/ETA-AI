package io.github.mangi.eta.agent.tool.device

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceStateMutationsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun settingReadbackUsesExplicitUserAndPreservesValueWhitespace() {
        val commands = mutableListOf<String>()
        val outputs = ArrayDeque(listOf("old\n", "", " new \n"))
        val mutations = DeviceStateMutations(context) {
            commands += it
            output(outputs.removeFirst())
        }
        val result = JSONObject(mutations.setSetting(JSONObject()
            .put("namespace", "system").put("key", "eta_test").put("value", " new ")))
        assertTrue(result.getBoolean("verified"))
        assertTrue(result.getBoolean("changed"))
        assertEquals(" new ", result.getString("after"))
        assertTrue(commands.all { it.contains("--user ${DeviceToolContract.appUserId(context)} ") })
        assertTrue(commands.none { it.contains("--user current") })
    }

    @Test
    fun settingValueEndingInCarriageReturnSurvivesCommandReadback() {
        val outputs = ArrayDeque(listOf("old\n", "", "value\r\n"))
        val result = JSONObject(DeviceStateMutations(context) { output(outputs.removeFirst()) }
            .setSetting(JSONObject().put("namespace", "system").put("key", "eta_test").put("value", "value\r")))
        assertTrue(result.toString(), result.getBoolean("verified"))
        assertEquals("value\r", result.getString("after"))
    }

    @Test
    fun acceptedCommandWithUnchangedValueIsUnconfirmed() {
        val outputs = ArrayDeque(listOf("old\n", "", "old\n"))
        val result = JSONObject(DeviceStateMutations(context) { output(outputs.removeFirst()) }
            .setSetting(JSONObject().put("namespace", "secure").put("key", "eta_test").put("value", "new")))
        assertFalse(result.getBoolean("ok"))
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("changed"))
        assertTrue(result.getBoolean("command_accepted"))
        assertEquals("STATE_CHANGE_UNCONFIRMED", result.getString("code"))
    }

    @Test
    fun unavailableReadbackDoesNotInventNoChange() {
        var call = 0
        val result = JSONObject(DeviceStateMutations(context) {
            if (++call == 2) output("") else BoundedRootCommandExecutor.Result.failed("ROOT_COMMAND_FAILED")
        }.setSetting(JSONObject().put("namespace", "secure").put("key", "eta_test").put("value", "new")))
        assertFalse(result.getBoolean("verified"))
        assertTrue(result.isNull("before"))
        assertTrue(result.isNull("after"))
        assertTrue(result.isNull("changed"))
    }

    @Test
    fun otherAndroidUserIsRejectedBeforeMutationOrQuery() {
        val mutations = DeviceStateMutations(context) { error("不应执行跨用户命令") }
        val args = JSONObject().put("user_id", DeviceToolContract.appUserId(context) + 1)
        listOf(mutations.setSetting(args), mutations.appStateControl(args), mutations.setDeviceState(args), mutations.setVolume(args))
            .forEach { assertEquals("USER_SCOPE_UNSUPPORTED", JSONObject(it).getString("code")) }
    }

    @Test
    fun bluetoothTransitionDoesNotPretendToBeAStableState() {
        assertEquals(true, DeviceStateMutations.bluetoothState("Bluetooth Status\n state: ON\n"))
        assertEquals(false, DeviceStateMutations.bluetoothState("Bluetooth Status\n state: OFF\n"))
        assertNull(DeviceStateMutations.bluetoothState("Bluetooth Status\n enabled: true\n state: TURNING_ON\n"))
        assertNull(DeviceStateMutations.bluetoothState("Permission denied"))
    }

    @Test
    fun alreadySatisfiedTargetIsVerifiedWithoutClaimingChange() {
        val result = DeviceMutationResult.observed("test", 0, "app_user", true, true, true, true)
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("verified"))
        assertFalse(result.getBoolean("changed"))
    }

    @Test
    fun freezeOfPreinstalledAppIsRefusedWithoutSendingACommand() {
        install(SYSTEM_PKG, system = true)
        var commands = 0
        val result = JSONObject(DeviceStateMutations(context) { commands++; output("") }
            .appStateControl(JSONObject().put("package_name", SYSTEM_PKG).put("action", "freeze")))
        assertEquals("注定被系统拒绝的命令不该发出去", 0, commands)
        assertFalse(result.getBoolean("ok"))
        assertEquals("SYSTEM_APP_FREEZE_UNSUPPORTED", result.getString("code"))
        assertTrue(result.getBoolean("system_app"))
        assertTrue("说明要把模型引到仍然有效的停止应用", result.getString("message").contains("force_stop"))
    }

    @Test
    fun freezingAnOrdinaryInstalledAppStillRunsTheCommand() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            output("")
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "freeze")))
        assertTrue(commands.single().startsWith("pm disable-user --user 0"))
        assertEquals("enabled", result.getString("state_field"))
        assertEquals("假执行器不会改包状态，所以只能报未确认", "STATE_CHANGE_UNCONFIRMED", result.getString("code"))
    }

    @Test
    fun thirdPartyFreezeDenialIsNotBlamedOnTheSystemAppRule() {
        install(USER_PKG, system = false)
        val result = JSONObject(DeviceStateMutations(context) { pmDisableDenial(USER_PKG) }
            .appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "freeze")))
        assertEquals("ROOT_COMMAND_FAILED", result.getString("code"))
        assertFalse(result.has("system_app"))
    }

    @Test
    fun suspendOfPreinstalledAppIsRefusedWithoutSendingACommand() {
        install(SYSTEM_PKG, system = true)
        var commands = 0
        val result = JSONObject(DeviceStateMutations(context) { commands++; output("") }
            .appStateControl(JSONObject().put("package_name", SYSTEM_PKG).put("action", "suspend")))
        assertEquals("挂起预装包和冻结是同一条门，不该再发一次注定被拒的命令", 0, commands)
        assertFalse(result.getBoolean("ok"))
        assertEquals("SYSTEM_APP_SUSPEND_UNSUPPORTED", result.getString("code"))
        assertTrue(result.getBoolean("system_app"))
        assertTrue("要把模型引到实测对预装包真能生效的那条", result.getString("message").contains("restrict_background"))
    }

    @Test
    fun suspendIsConfirmedByTheSameBinderFlagsTheSystemFills() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        // 源码里挂起位是 flag(packageUserState.isSuspended(), 1073741824) 由同一次 binder 调用填进
        // ApplicationInfo 的，所以这里让影子包跟着命令动；读回一换回 dumpsys 那一行就红。
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("pm suspend") -> {
                    install(USER_PKG, system = false, suspended = true)
                    output("Package $USER_PKG new suspended state: true")
                }
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "suspend")))

        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue("一次 binder 读回就够，不该再花一条 dumpsys", commands.single().startsWith("pm suspend --user 0 '$USER_PKG'"))
        assertEquals("suspended", result.getString("state_field"))
        assertFalse(result.getBoolean("before"))
        assertTrue(result.getBoolean("after"))
    }

    @Test
    fun unsuspendWritesTheSuspendedFlagBackToFalse() {
        install(USER_PKG, system = false, suspended = true)
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("pm unsuspend") -> {
                    install(USER_PKG, system = false, suspended = false)
                    output("Package $USER_PKG new suspended state: false")
                }
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "unsuspend")))

        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue(commands.single().startsWith("pm unsuspend --user 0 '$USER_PKG'"))
        assertTrue(result.getBoolean("before"))
        assertFalse(result.getBoolean("after"))
        assertTrue(result.getBoolean("changed"))
    }

    @Test
    fun unreadableSuspendStateDoesNotSendTheCommand() {
        // 没有这个包=读不到挂起状态（未安装/对本身份不可见/查询被拒），此时一条命令都不许发。
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command -> commands += command; output("") }
            .appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "suspend")))

        assertEquals("APP_STATE_UNAVAILABLE", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
        assertTrue("读不到挂起状态就不许改", commands.none { it.startsWith("pm suspend") })
        assertTrue(result.getString("message").contains("挂起"))
    }

    @Test
    fun backgroundRestrictionWorksOnAPreinstalledAppAndReadsTheModeBack() {
        install(SYSTEM_PKG, system = true)
        val commands = mutableListOf<String>()
        var reads = 0
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("cmd appops get") -> output("RUN_ANY_IN_BACKGROUND: ${if (++reads == 1) "default" else "ignore"}\n")
                else -> output("")
            }
        }.appStateControl(JSONObject().put("package_name", SYSTEM_PKG).put("action", "restrict_background")))

        assertTrue("appops 是三条里唯一压得住预装应用的，不该被系统包的预检挡掉：$result", result.getBoolean("ok"))
        assertTrue(commands.contains("cmd appops set --user 0 '$SYSTEM_PKG' RUN_ANY_IN_BACKGROUND ignore"))
        assertEquals("background_mode", result.getString("state_field"))
        assertEquals("default", result.getString("before"))
        assertEquals("ignore", result.getString("after"))
        assertEquals("ignore", result.getString("expected"))
        assertTrue(result.getString("mode_note").contains("default"))
    }

    @Test
    fun backgroundCommandAcceptedButModeUnchangedIsNotReportedAsRestricted() {
        install(USER_PKG, system = false)
        val result = JSONObject(DeviceStateMutations(context) { command ->
            // rc=0 但档位不动——本机实测预装包在待机桶上就是这个形状，这里照样不许报成已限制。
            if (command.startsWith("cmd appops get")) output("RUN_ANY_IN_BACKGROUND: default\n") else output("")
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "restrict_background")))

        assertFalse(result.getBoolean("ok"))
        assertTrue(result.getBoolean("command_accepted"))
        assertEquals("STATE_CHANGE_UNCONFIRMED", result.getString("code"))
        assertEquals("default", result.getString("after"))
    }

    @Test
    fun unreadableBackgroundModeDoesNotSendAChange() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            BoundedRootCommandExecutor.Result(1, "", "Error: Unknown platform: RUN_ANY_IN_BACKGROUND", false, false)
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "restrict_background")))

        assertEquals("APP_OPS_STATE_UNAVAILABLE", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
        assertTrue("读不到当前档位就不许改", commands.none { it.startsWith("cmd appops set") })
    }

    @Test
    fun forceStopThatTheSystemRestartsReportsTheKillInsteadOfPlainUnconfirmed() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") ->
                    output(exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now()))
                command.startsWith("pidof") -> output("7777\n")
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertFalse(result.getBoolean("ok"))
        assertTrue(result.getBoolean("command_accepted"))
        assertEquals("unconfirmed", result.getString("status"))
        assertEquals("PROCESS_KILLED_THEN_RESTARTED", result.getString("code"))
        assertTrue(result.getBoolean("process_killed"))
        assertEquals(4242, result.getInt("killed_pid"))
        assertEquals(listOf(7777), runningPids(result))
        assertTrue(
            "被结束的时刻要用本家带偏移的本地写法，不能给裸 epoch 或没有偏移的字符串",
            result.getString("killed_at").matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")),
        )
        assertTrue("先停止，再读系统退出账，最后看现在的进程", commands.any { it.startsWith("am force-stop") })
        assertTrue(commands.any { it.startsWith("dumpsys activity exit-info") })
        assertTrue(commands.last().startsWith("pidof"))
        assertTrue("又被拉起已经归好因了，不该再花一次厂商账读取", commands.none { it.startsWith("dumpsys package") })
        assertTrue(result.isNull("vivo_stopped"))
    }

    @Test
    fun forceStopWithOnlyAnOldOrForeignExitRecordStaysUnconfirmed() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        val now = LocalDateTime.now()
        val dump = listOf(
            exitInfo(USER_PKG, pid = 900, reason = 10, subreason = 21, user = 0, at = now.minusMinutes(5)),
            exitInfo("$USER_PKG:push", pid = 901, reason = 10, subreason = 21, user = 0, at = now),
            exitInfo(USER_PKG, pid = 902, reason = 10, subreason = 21, user = 999, at = now),
        ).joinToString("\n")
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") -> output(dump)
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertEquals("STATE_CHANGE_UNCONFIRMED", result.getString("code"))
        assertFalse("旧记录、子进程和别的用户都不能冒充这一次", result.has("process_killed"))
        assertFalse(commands.any { it.startsWith("pidof") })
    }

    @Test
    fun forceStopKilledWithNoProcessRunningIsNotCalledRestarted() {
        install(USER_PKG, system = false)
        val result = JSONObject(DeviceStateMutations(context) { command ->
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") ->
                    output(exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now()))
                command.startsWith("pidof") -> BoundedRootCommandExecutor.Result(1, "", "", false, false)
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertEquals("PROCESS_KILLED_NOT_STOPPED", result.getString("code"))
        assertTrue(result.getBoolean("process_killed"))
        assertEquals(0, result.getJSONArray("running_pids").length())
        assertTrue("厂商私账没读到就明说，不能替系统编一个原因", result.getString("message").contains("本次读取失败"))
    }

    @Test
    fun vendorStopLedgerIsReadOnlyWhenTheProcessIsGoneButStoppedDidNotMove() {
        install(USER_PKG, system = false)
        val commands = mutableListOf<String>()
        val result = JSONObject(DeviceStateMutations(context) { command ->
            commands += command
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") ->
                    output(exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now()))
                command.startsWith("pidof") -> BoundedRootCommandExecutor.Result(1, "", "", false, false)
                command.startsWith("dumpsys package") -> output(userStateLine(vivoStopped = true))
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertTrue("厂商账只在这一种形状下才多读一次", commands.last().startsWith("dumpsys package"))
        assertTrue(commands.last().contains("/User 0:/p"))
        assertTrue(result.getBoolean("vivo_stopped"))
        assertEquals("PROCESS_KILLED_NOT_STOPPED", result.getString("code"))
        assertFalse("读到了厂商的私账不等于系统置位了标准 stopped 位，仍不许报已确认", result.getBoolean("verified"))
        assertTrue(result.getString("message").contains("属于本机的记录方式，本次停止已生效"))
    }

    @Test
    fun vendorLedgerAlsoEmptyKeepsTheReasonUnattributed() {
        install(USER_PKG, system = false)
        val result = JSONObject(DeviceStateMutations(context) { command ->
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") ->
                    output(exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now()))
                command.startsWith("pidof") -> BoundedRootCommandExecutor.Result(1, "", "", false, false)
                command.startsWith("dumpsys package") -> output(userStateLine(vivoStopped = false))
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertFalse(result.getBoolean("vivo_stopped"))
        assertEquals("PROCESS_KILLED_NOT_STOPPED", result.getString("code"))
        assertTrue("两套记录都没有就不许说这是本机的记录方式",
            result.getString("message").contains("系统也未说明停止标记未变化的原因"))
        assertFalse(result.getString("message").contains("本机的记录方式"))
    }

    /**
     * 这些串会被原样转述给用户，所以两条同时成立：客观陈述、不含系统内部写法，且留一句可照做的下一步。
     *
     * 用户 2026-11-01 两次要求：第一次「它突然飙这几句话，根本理解不了」，第二次「说明必须客观、科学」。
     * 内部写法各有对应的 JSON 列（`vivo_stopped`、`state_field`、`killed_pid`），进句子就算缺陷。
     * 这里扫的是**真实产出的串**，不扫源码文本：注释里出现这些词不该让守卫变红（[[feedback-evidence-timing]] 那条假绿坑）。
     */
    @Test
    fun messagesAreObjectiveAndGiveTheNextStep() {
        // 不装这两个包，四条 force_stop 形状会全部退化成"读不到状态"那一句，守卫就在错的形状上绿了。
        install(USER_PKG, system = false)
        install(SYSTEM_PKG, system = true)
        val killed = exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now())
        val reports = listOf(
            "PROCESS_KILLED_NOT_STOPPED" to forceStopMessage(killed, vivoStopped = true),
            "PROCESS_KILLED_NOT_STOPPED" to forceStopMessage(killed, vivoStopped = false),
            "PROCESS_KILLED_NOT_STOPPED" to forceStopMessage(killed, vivoStopped = null),
            "PROCESS_KILLED_THEN_RESTARTED" to forceStopMessage(killed, vivoStopped = null, runningPid = 7777),
            "SYSTEM_APP_FREEZE_UNSUPPORTED" to messageFor(SYSTEM_PKG, "freeze"),
            "SYSTEM_APP_SUSPEND_UNSUPPORTED" to messageFor(SYSTEM_PKG, "suspend"),
            "APP_STATE_UNAVAILABLE" to messageFor("com.example.notinstalled", "force_stop"),
            "APP_OPS_STATE_UNAVAILABLE" to backgroundReadbackUnavailableMessage(),
        )
        reports.forEach { (expectedCode, report) ->
            assertEquals("这条句子不是从「$expectedCode」那条形状出来的，守卫就在别的形状上绿了：$report",
                expectedCode, report.getString("code"))
            val message = report.getString("message")
            INTERNAL_NAMES.forEach { banned ->
                assertFalse("内部写法「$banned」进了要念给用户听的句子：$message", message.contains(banned))
            }
            SUBJECTIVE_PHRASES.forEach { banned ->
                assertFalse("不客观的说法「$banned」进了说明：$message", message.contains(banned))
            }
            assertTrue("只报状态、不给人下一步的句子他读不懂：$message", NEXT_STEP_ANY.any(message::contains))
        }
    }

    @Test
    fun unreadableProcessStateIsReportedAsUnknownNotAsNoProcess() {
        install(USER_PKG, system = false)
        val result = JSONObject(DeviceStateMutations(context) { command ->
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") ->
                    output(exitInfo(USER_PKG, pid = 4242, reason = 10, subreason = 21, user = 0, at = LocalDateTime.now()))
                command.startsWith("pidof") -> BoundedRootCommandExecutor.Result(-2, "", "", true, false)
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

        assertEquals("PROCESS_KILLED_NOT_STOPPED", result.getString("code"))
        assertTrue("读不到 pid 时 running_pids 必须是 null，不能写成空数组", result.isNull("running_pids"))
        assertTrue(result.getString("message").contains("当前进程状态本次读取失败"))
    }

    private fun install(packageName: String, system: Boolean, suspended: Boolean = false) {
        shadowOf(context.packageManager).addPackage(
            PackageInfo().apply {
                this.packageName = packageName
                applicationInfo = ApplicationInfo().apply {
                    this.packageName = packageName
                    sourceDir = File("/tmp/$packageName.apk").absolutePath
                    dataDir = File("/tmp/$packageName").absolutePath
                    flags = (if (system) ApplicationInfo.FLAG_SYSTEM else 0) or
                        (if (suspended) ApplicationInfo.FLAG_SUSPENDED else 0)
                }
                versionCode = 1
                versionName = "1.0"
            }
        )
    }

    /** 走完 force_stop 那条归因链路，把整份结果交回来（守卫要顺便核对它落在哪条形状上，不能只看句子）。 */
    private fun forceStopMessage(killedDump: String, vivoStopped: Boolean?, runningPid: Int? = null): JSONObject =
        JSONObject(DeviceStateMutations(context) { command ->
            when {
                command.startsWith("am force-stop") -> output("")
                command.startsWith("dumpsys activity exit-info") -> output(killedDump)
                command.startsWith("pidof") ->
                    if (runningPid == null) BoundedRootCommandExecutor.Result(1, "", "", false, false)
                    else output("$runningPid\n")
                command.startsWith("dumpsys package") ->
                    if (vivoStopped == null) BoundedRootCommandExecutor.Result.failed("LEDGER_UNREADABLE")
                    else output(userStateLine(vivoStopped))
                else -> BoundedRootCommandExecutor.Result.failed("UNEXPECTED_COMMAND")
            }
        }.appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "force_stop")))

    private fun messageFor(packageName: String, action: String): JSONObject =
        JSONObject(DeviceStateMutations(context) { output("") }
            .appStateControl(JSONObject().put("package_name", packageName).put("action", action)))

    private fun backgroundReadbackUnavailableMessage(): JSONObject =
        JSONObject(DeviceStateMutations(context) { BoundedRootCommandExecutor.Result.failed("NO_OPS_SERVICE") }
            .appStateControl(JSONObject().put("package_name", USER_PKG).put("action", "restrict_background")))

    /**
     * 逐字照本机 `dumpsys package <pkg> | sed -n '/User 0:/p'` 的取回行，只换 vStopped。
     *
     * 挂起与停止的读回走的是应用侧 flags；这一行只剩厂商私账 `vStopped` 有用——它没有对应的 flags 位。
     */
    private fun userStateLine(vivoStopped: Boolean) =
        "    User 0: ceDataInode=809855 deDataInode=809870 pccCeDataInode=0 pccDeDataInode=0 installed=true " +
            "hidden=false vHidden=1 suspended=false appLockEnabled=false distractionFlags=0 stopped=false " +
            "vStopped=$vivoStopped notLaunched=true enabled=0 instant=false virtual=false quarantined=false\n"

    /** 与真机取到的原文同形：rc=255，SecurityException 在 stderr。 */
    private fun pmDisableDenial(packageName: String) = BoundedRootCommandExecutor.Result(
        exitCode = 255,
        stdout = "",
        stderr = "Exception occurred while executing 'disable-user':\n" +
            "java.lang.SecurityException: Cannot disable $packageName no root permission\n" +
            "\tat com.android.server.pm.PackageManagerService.setEnabledSettingInternalLocked(PackageManagerService.java:4973)",
        timedOut = false,
        truncated = false,
    )

    /** 逐字照本机 Android 17 的 `dumpsys activity exit-info` 形状，只换包名与时间。 */
    private fun exitInfo(
        packageName: String,
        pid: Int,
        reason: Int,
        subreason: Int,
        user: Int,
        at: LocalDateTime,
    ): String {
        val timestamp = at.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT))
        return listOf(
            "ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)",
            "Last Timestamp of Persistence Into Persistent Storage: $timestamp",
            "  package: $packageName",
            "    Historical Process Exit for uid=10123",
            "        ApplicationExitInfo #0:",
            "          timestamp=$timestamp pid=$pid realUid=10123 packageUid=10123 definingUid=10123 user=$user",
            "          process=$packageName reason=$reason (USER REQUESTED) subreason=$subreason (FORCE STOP) status=0",
            "          importance=400 pss=0.00 rss=0.00 state=empty trace=null",
            "          description=stop $packageName due to stop by 1000",
            "          anrInfo=null",
        ).joinToString("\n")
    }

    private fun runningPids(json: JSONObject): List<Int> {
        val array = json.optJSONArray("running_pids") ?: return emptyList()
        return (0 until array.length()).map(array::getInt)
    }

    @Test
    fun rotationMutationLogsAuditTrailWithoutLoggingOrdinarySettings() {
        val infoLogs = mutableListOf<String>()
        val logger = object : AgentLogger {
            override fun debug(message: () -> String) = Unit
            override fun info(message: String) {
                infoLogs += message
            }
            override fun warn(message: String) = Unit
            override fun error(message: String, throwable: Throwable?) = Unit
        }
        val outputs = ArrayDeque(listOf("0\n", "", "1\n", "0\n", "", "1\n", "old\n", "", "secret\n"))
        val mutations = DeviceStateMutations(context, logger) { output(outputs.removeFirst()) }

        val settingResult = JSONObject(
            mutations.setSetting(
                JSONObject()
                    .put("namespace", "system")
                    .put("key", "accelerometer_rotation")
                    .put("value", "1"),
            ),
        )
        assertTrue(settingResult.getBoolean("verified"))

        val stateResult = JSONObject(
            mutations.setDeviceState(JSONObject().put("target", "auto_rotate").put("enabled", true)),
        )
        assertTrue(stateResult.getBoolean("verified"))

        val ordinaryResult = JSONObject(
            mutations.setSetting(
                JSONObject()
                    .put("namespace", "system")
                    .put("key", "eta_ordinary_setting")
                    .put("value", "secret"),
            ),
        )
        assertTrue(ordinaryResult.getBoolean("verified"))

        assertEquals(2, infoLogs.size)
        assertTrue(infoLogs[0].contains("key=accelerometer_rotation"))
        assertTrue(infoLogs[0].contains("before=0 after=1"))
        assertTrue(infoLogs[1].contains("target=auto_rotate"))
        assertTrue(infoLogs[1].contains("before=false after=true"))
        assertTrue(infoLogs.none { it.contains("eta_ordinary_setting") || it.contains("secret") })
    }

    private fun output(text: String) = BoundedRootCommandExecutor.Result(0, text, "", false, false)

    private companion object {
        const val SYSTEM_PKG = "com.example.sysprobe"
        const val USER_PKG = "com.example.userprobe"

        /** 要念给用户听的句子里不许出现的系统内部写法——它们各自有对应的 JSON 列。 */
        val INTERNAL_NAMES = listOf("账", "置位", "binder", "vStopped", "FLAG_", "dumpsys", "pidof", "exit-info", "SecurityException")

        /** 说明只许客观陈述：比喻、拟人、口语转折一律不许进句子。 */
        val SUBJECTIVE_PHRASES = listOf(
            "这台手机自己", "那份记录", "因此没动", "没停下来", "它现在又在", "压住", "编原因", "痕迹", "——",
        )

        /** 每条未确认或被拒的句子都得留一句人能照做的下一步。 */
        val NEXT_STEP_ANY = listOf(
            "无需重复执行", "不要直接重复执行", "重复执行停止不改变结果", "重复执行结果不变", "请使用",
            "本次未执行任何修改", "本次未修改",
        )
    }
}
