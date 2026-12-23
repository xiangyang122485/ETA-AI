package io.github.mangi.eta.agent.memory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩换日志只有"改名"这一种动作，删只许落在临时文件和备份上。
 *
 * `compact()` 里如果先 `journal.delete()` 再改名，改名失败（Windows 不允许顶替已存在的目标，
 * 磁盘满、目录被占用也一样）就留下"档案一时不在盘上"的窗口，而失败回执当时说的是"记录都还在旧日志里"。
 * 这一段红证在行为测试里复现不了：要它红必须让 delete 成功、紧接着的 rename 失败，
 * 而改名失败在 POSIX 上没有稳定的注入点，本机 Windows 又会把两个动作连着做掉。
 * 所以这里按形状钉住，代价是注释里也不许出现这些写法——宁可挡住一句讨论，不放过一次真删。
 */
class MemoryArchiveJournalSafetyGuardTest {
    @Test
    fun compactionOnlyEverRenamesTheLiveJournalAndDeletesScratchFiles() {
        val code = codeLines(storeSource())
        val total = code.sumOf { line -> DELETE_CALL.findAll(line).count() }
        val named = code.flatMap { line -> DELETE_WITH_RECEIVER.findAll(line).map { it.groupValues[1] }.toList() }

        assertTrue("这条守卫扫到的是空正文，等于没跑", total > 0)
        assertEquals(
            "有一处删调用认不出被删的对象，本守卫盖不住",
            total,
            named.size,
        )
        assertFalse(
            "活日志只能改名让开，不能删：" + named.filter { it == "journal" },
            named.contains("journal"),
        )
        assertEquals(
            "档案目录和活日志都不许整棵删掉，temp/backup 之外没有别的删除对象",
            emptyList<String>(),
            named.filterNot { it in ALLOWED_RECEIVERS },
        )
    }

    /** 先让开、再换上：换上失败那一步必须能把旧日志放回原位，中间不留"档案不在盘上"的时间。 */
    @Test
    fun theJournalIsMovedAsideBeforeTheCompactedLogTakesItsPlace() {
        val source = storeSource()

        val movesAside = source.indexOf("journal.renameTo(backup)")
        // 直接改名是第一条路（POSIX 上原子顶替），让开之后再改名是第二条路：这里要钉的是第二条。
        val takesPlaceAfterMovingAside = source.indexOf("temp.renameTo(journal)", movesAside)
        assertTrue("找不到「journal.renameTo(backup）」，让开这一步没了", movesAside >= 0)
        assertTrue("让开之后还要有一处「temp.renameTo(journal）」把它换上", takesPlaceAfterMovingAside >= 0)
        assertTrue(
            "让开和换上之间不许出现对活日志的删除",
            !source.subSequence(movesAside, takesPlaceAfterMovingAside).contains("journal.delete"),
        )
        assertTrue(
            "换上失败时要把旧日志搬回原位，否则条目停在 .old 里，召回读不到",
            source.contains("backup.renameTo(journal)"),
        )
    }

    /** 搬不回原位那一支要点名条目到底在哪里；压缩失败也不许写成写入失败。 */
    @Test
    fun theInterruptedCompactionNamesWhereTheRecordsStillAre() {
        val source = storeSource()

        assertTrue(
            "没能放回原位那支要指名备份文件名",
            codeLines(source).any { it.contains("\$JOURNAL_NAME.old") },
        )
        assertTrue(
            "压缩失败要单独记账，不许并进写入失败",
            codeLines(source).any { it.contains("compactWarning = failure.message") },
        )
        assertTrue(
            "压缩成功后要把上一条说明清掉，否则它一直挂在回执上",
            codeLines(source).any { it.contains("compactWarning = null") },
        )
    }

    private fun codeLines(source: String): List<String> = source.lines()
        .map { it.trim() }
        .filterNot { it.startsWith("//") || it.startsWith("/*") || it.startsWith("*") }

    private fun storeSource(): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, MAIN_SOURCE_DIR).isDirectory) {
            dir = dir.parentFile
        }
        val file = dir?.let { File(it, "$MAIN_SOURCE_DIR/io/github/mangi/eta/agent/memory/$SOURCE_NAME") }
        assertTrue("找不到 $SOURCE_NAME，这条形状守卫等于没跑", file != null && file.isFile)
        return file!!.readText()
    }

    private companion object {
        const val MAIN_SOURCE_DIR = "app/src/main/kotlin"
        const val SOURCE_NAME = "MemoryArchiveStore.kt"
        val DELETE_CALL = Regex("""[A-Za-z0-9_)\]]\.(?:delete|deleteRecursively)\(\)""")
        val DELETE_WITH_RECEIVER = Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\.(?:delete|deleteRecursively)\(\)""")
        // resourceFile 是资源目录里没人再引用的副本，按 canonicalPath 校验归属后才删；档案、活日志仍只许改名。
        val ALLOWED_RECEIVERS = setOf("temp", "backup", "resourceFile")
    }
}
