package io.github.mangi.eta.agent.terminal

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 常驻会话的「这一段输出算不算一条写完的状态行」与「留档窗口怎么截」。
 *
 * 这一族两种坏形状都碰过：
 * ① 半行就解析——状态行是 `marker:退出码:PWD`，只到 `marker:0` 时读成退出码 -1，
 *    宿主侧还会顺手把留档清空，命令真实的后半段就此丢失，模型看到的是一次失败而命令其实成功。
 * ② 留档只留页首——一条输出超过上限的命令把状态行一起挤掉，宿主侧再也等不到结束标志：
 *    agent 侧白等满超时并杀掉会话，用户侧没有超时，于是界面永远转圈。
 *
 * 页尾另开一份窗口是治 ② 的：状态行是命令打的最后一句，页首挤掉了它也得在。
 */
class SessionOutputFramingTest {
    private val marker = SessionStatusProtocol.newMarker()

    @Test
    fun aHalfWrittenStatusLineIsNotAStatusLine() {
        val partial = "hello\n$marker:0"
        assertNull("半行状态行不许当成退出码——真实的退出码与 PWD 还在路上", SessionStatusProtocol.findStatusLine(partial, marker))
        val complete = SessionStatusProtocol.findStatusLine("hello\n$marker:0:/sdcard\n", marker)
        assertEquals(0, complete?.exitCode)
        assertEquals("/sdcard", complete?.cwd)
    }

    @Test
    fun aStatusLineMayStartTheWindowButNotSitMidLine() {
        // 页尾窗口正好从状态行第一个字符切起：仍然算行首。
        val atHead = SessionStatusProtocol.findStatusLine("$marker:7:/data\n", marker)
        assertEquals(7, atHead?.exitCode)
        assertEquals("/data", atHead?.cwd)
        // 别的字节把它接在中间（命令自己的输出里出现同一串）不算状态行。
        assertNull(SessionStatusProtocol.findStatusLine("noise$marker:0:/x\n", marker))
    }

    @Test
    fun theStatusPrintfNeverTravelsAsItsOwnStdinLine() {
        val block = SessionStatusProtocol.commandLine(marker, "echo a\necho b")
        val outsideQuotedCommand = block.replace(Regex("'[^']*'"), "")
        assertFalse(
            "去掉单引号包住的命令本体后，协议自己不许再引入换行：状态行一旦独立成行，" +
                "就会被交互式命令或未闭合续行吃掉，$outsideQuotedCommand",
            outsideQuotedCommand.contains('\n'),
        )
        assertTrue(block.contains(marker))
        assertTrue(block.contains("eta_ec=$?"))
    }

    @Test
    fun theTailWindowKeepsTheLastBytesAndSurvivesTheHeadCap() {
        val collector = ByteArrayOutputCollector(8)
        collector.readFrom(ByteArrayInputStream("0123456789abcdef".toByteArray()), 10)
        assertEquals("0123456789", collector.text())
        assertTrue("超出上限却不报截断，等于让续读去读一段根本不存在的正文", collector.isTruncated())
        assertEquals("最后一份正文必须留在页尾窗口里", "89abcdef", collector.tailText())
        collector.clear()
        assertEquals("", collector.text())
        assertEquals("", collector.tailText())
        assertFalse(collector.isTruncated())
    }

    @Test
    fun oneWindowRollForwardAcrossManySmallChunks() {
        val collector = ByteArrayOutputCollector(4)
        "abcdefgh".toByteArray().forEach { byte ->
            collector.readFrom(ByteArrayInputStream(byteArrayOf(byte)), 100)
        }
        assertEquals("页尾窗口按到达顺序保留最后几个字节", "efgh", collector.tailText())
        assertEquals(8L, collector.totalBytesRead())
        assertFalse("没到上限就不许报截断", collector.isTruncated())
    }

    @Test
    fun aWindowShorterThanOneChunkStillEndsWithThatChunksTail() {
        val collector = ByteArrayOutputCollector(4)
        collector.readFrom(ByteArrayInputStream("abcdefghij".toByteArray()), 100)
        assertEquals("整段比窗口长时留住它的最后几个字节", "ghij", collector.tailText())
    }

    @Test
    fun collectorsWithoutATailWindowKeepTheirOldShape() {
        val collector = ByteArrayOutputCollector()
        collector.readFrom(ByteArrayInputStream("abc".toByteArray()), 100)
        assertEquals("abc", collector.text())
        assertEquals("没开页尾窗口就不该凭空多出一份正文", "", collector.tailText())
    }

    @Test
    fun theOverflowWindowStartsWhereTheHeadWindowStopped() {
        val collector = ByteArrayOutputCollector(20)
        collector.readFrom(ByteArrayInputStream("0123456789abcdefghijklmn".toByteArray()), 10)
        assertEquals("0123456789", collector.text())
        assertEquals(10, collector.headBytes())
        // 页尾窗口与页首重叠的那一段已经给过消费方，续取必须从页首停下的位置接上。
        assertEquals("abcdefghijklmn", collector.tailTextSince(10L))
        // 窗口装不下整段时，中间那段谁也拿不回来——留下的必须是从页首之后开始的那一截。
        val narrow = ByteArrayOutputCollector(8)
        narrow.readFrom(ByteArrayInputStream("0123456789abcdefghijklmn".toByteArray()), 10)
        assertEquals("页尾窗口只装得下最后几个字节", "ghijklmn", narrow.tailTextSince(10L))
    }

    @Test
    fun nothingIsOverflowedWhileTheHeadWindowStillHoldsEverything() {
        val collector = ByteArrayOutputCollector(8)
        collector.readFrom(ByteArrayInputStream("0123456789".toByteArray()), 100)
        assertFalse(collector.isTruncated())
        assertEquals("整段都在页首窗口里时，页尾不能再给出第二份", "", collector.tailTextSince(collector.headBytes().toLong()))
    }

    @Test
    fun aCharacterSplitByTheHeadCapIsNotGivenOutTwice() {
        val collector = ByteArrayOutputCollector(8)
        // 「中」占 3 个字节，上限取到它的第一个字节为止：页首末尾已按替换字符显示过半个它。
        collector.readFrom(ByteArrayInputStream("a中b".toByteArray()), 2)
        assertEquals("a", collector.text().take(1))
        assertEquals("续字节属于页首已经显示过的那个字符，页尾不许再从它们开始", "b", collector.tailTextSince(collector.headBytes().toLong()))
    }
}
