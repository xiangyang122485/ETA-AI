package io.github.mangi.eta.agent.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidUserTerminalDeviceTest {
    @Test
    fun userSessionExecutesLocalShellAndReadsItsOwnFixture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtureDirectory = File(context.cacheDir, "android-user-terminal-${System.nanoTime()}")
        assertTrue("temporary fixture directory must be created", fixtureDirectory.mkdirs())
        val fixture = File(fixtureDirectory, "fixture.txt").apply { writeText("eta-user-terminal-fixture") }
        val controller = UserTerminalController(
            logger = AndroidAgentLogger,
            processSupervisor = ShellProcessSupervisor(rootAvailable = { false }),
            rootAvailable = { false },
        )

        try {
            val opened = controller.openSession(
                environment = TerminalEnvironment.ANDROID,
                cwd = fixtureDirectory.absolutePath,
                identity = ExecutionIdentity.USER,
            )
            assertTrue("Android USER shell must start: $opened", opened is UserTerminalController.OpenResult.Ready)
            val session = opened as UserTerminalController.OpenResult.Ready

            val uidOutput = StringBuilder()
            val uid = controller.exec(
                session.sessionId,
                "while IFS= read -r line; do case \"\$line\" in Uid:*) set -- \$line; printf '%s' \"\$2\"; break;; esac; done < /proc/self/status",
            ) { text, isStderr ->
                assertTrue("UID read must not write stderr", !isStderr)
                uidOutput.append(text)
            }
            assertEquals(0, uid.exitCode)
            assertTrue("shell must run as a non-root app UID: ${uidOutput}", uidOutput.toString().toInt() > 0)

            val fileOutput = StringBuilder()
            val read = controller.exec(
                session.sessionId,
                "IFS= read -r fixture_contents < ${shellQuote(fixture.absolutePath)} && printf '%s' \"\$fixture_contents\"",
            ) { text, isStderr ->
                assertTrue("fixture read must not write stderr", !isStderr)
                fileOutput.append(text)
            }
            assertEquals(0, read.exitCode)
            assertEquals("eta-user-terminal-fixture", fileOutput.toString())
            assertEquals(fixtureDirectory.absolutePath, read.cwd)
        } finally {
            controller.close()
            fixtureDirectory.deleteRecursively()
        }
    }
}
