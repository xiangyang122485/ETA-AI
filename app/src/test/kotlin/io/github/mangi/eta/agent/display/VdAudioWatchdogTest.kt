package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 看门狗的状态文件格式。宿主可能在任何一刻被信号杀掉，worker 读到的是它死前最后一次落盘，
 * 所以这一来一回不能有歧义：写歪一条就等于那个 App 恢复不到他原来的那一档。
 */
class VdAudioWatchdogTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun encodeIsSortedOnePerLine() {
        val text = VdAudioWatchdog.encode(mapOf("com.b.app" to "4", "com.a.app" to "10"))
        assertEquals("com.a.app=10\ncom.b.app=4\n", text)
    }

    @Test
    fun decodeRoundTripsAndSkipsMalformed() {
        val entries = mapOf("io.github.mangi.eta.dev" to "10", "com.vivo.defaultPlayer" to "3")
        assertEquals(entries, VdAudioWatchdog.decode(VdAudioWatchdog.encode(entries)))
        assertEquals(
            mapOf("com.a" to "0"),
            VdAudioWatchdog.decode("com.a=0\ngarbage\n=nothing\ncom.b=abc\n\n  com.c  \n"),
        )
    }

    @Test
    fun writeStateLeavesNoTempBehind() {
        val file = File(folder.root, "audio-state.txt")
        VdAudioWatchdog.writeState(file, mapOf("com.a" to "7"))
        assertEquals("com.a=7\n", file.readText())
        assertFalse(File(folder.root, "audio-state.txt.tmp").exists())
        VdAudioWatchdog.writeState(file, emptyMap())
        assertEquals("", file.readText())
    }

    @Test
    fun restoreOfEmptySetTouchesNothing() {
        assertTrue(VdAudioWatchdog.restore(emptyMap()).isEmpty())
    }
}
