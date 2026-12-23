package io.github.mangi.eta.data.repository

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 记忆页的保存必须只在"磁盘仍是用户看到的那一版"时才落笔。
 *
 * `replaceAll` 无条件覆盖：用户在页面上编辑的这一段时间里，Agent 的 `memory_write` 会跟着这一次保存
 * 一起消失，而界面仍然显示"记忆已保存"。冲突那一支是这组测试的重点——它一次都不写，
 * 所以"盘上字节没动"在这台机器上也读得准。
 *
 * **本机限制**：`android.util.AtomicFile.finishWrite` 在桌面 JVM 上顶替不了已存在的目标文件，
 * 第二次写会静默丢（`AgentMemoryStoreTest` 里那条常驻红就是它）。因此成功那两支只断言返回值，
 * 不回读字节；落盘本身由安卓端的 `rename(2)` 保证，那里能顶替。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentMemoryRevisionGuardTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun aStaleRevisionIsRefusedAndLeavesTheBytesOnDiskUntouched() {
        val onDisk = "# 核心记忆\nAgent 这一轮刚写进去的偏好"
        val store = storeSeededWith(onDisk)
        val current = store.snapshot()

        val result = store.replaceAllIfRevision("# 核心记忆\n页面打开时的那一版", revision = "0".repeat(64))

        assertTrue("revision 对不上时必须拒绝这一次写入：" + result, result is AgentMemoryWriteResult.Conflict)
        val conflict = result as AgentMemoryWriteResult.Conflict
        assertEquals("冲突要把磁盘现状交回界面：", current.revision, conflict.snapshot.revision)
        assertEquals(onDisk, conflict.snapshot.content)
        assertEquals("被拒的这一次不该留下任何字节", onDisk, memoryFile().readText())
    }

    /** revision 对得上才放行：界面据此决定"写"还是"先给人看磁盘现状"。 */
    @Test
    fun theMatchingRevisionIsAcceptedAndHandsBackTheRevisionItJustProduced() {
        val store = storeSeededWith("# 核心记忆\n页面打开时的那一版")
        val current = store.snapshot()

        val result = store.replaceAllIfRevision(
            "# 核心记忆\n页面编辑后的那一版\n## 项目\nEta",
            revision = current.revision,
        )

        assertTrue("revision 对得上就该放行：" + result, result is AgentMemoryWriteResult.Success)
        val success = result as AgentMemoryWriteResult.Success
        assertTrue(success.snapshot.content.contains("页面编辑后的那一版"))
        assertNotEquals(current.revision, success.snapshot.revision)
        assertEquals("交回的要正是这次写进去的那一版", "# 核心记忆\n页面编辑后的那一版\n## 项目\nEta", success.snapshot.content)
    }

    /** 界面上"再按一次保存"那条通道：整份替换是用户自己确认的，不再带 revision。 */
    @Test
    fun anUnconditionalReplaceNeedsNoRevisionAndReportsANewOne() {
        val store = storeSeededWith("# 核心记忆\n旧的一版")
        val current = store.snapshot()

        val saved = store.replaceAll("# 核心记忆\n用户确认整份替换的那一版")

        assertEquals("# 核心记忆\n用户确认整份替换的那一版", saved.content)
        assertNotEquals(current.revision, saved.revision)
    }

    private fun memoryFile(): File = File(temporaryFolder.root, "memory/MEMORY.md")

    private fun storeSeededWith(content: String): AgentMemoryStore {
        File(temporaryFolder.root, "memory").mkdirs()
        memoryFile().writeText(content, Charsets.UTF_8)
        return AgentMemoryStore(temporaryFolder.root)
    }
}
