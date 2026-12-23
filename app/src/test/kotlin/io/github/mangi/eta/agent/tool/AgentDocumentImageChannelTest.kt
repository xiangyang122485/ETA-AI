package io.github.mangi.eta.agent.tool

import android.app.Application
import io.github.mangi.eta.agent.document.DocumentImagePlan
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolDirectoryPage
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolStat
import io.github.mangi.eta.agent.terminal.files.FileToolWriteResult
import io.github.mangi.eta.agent.terminal.files.LocalFileToolBackend
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 嵌图这一步的**通道侧**归因：图片字节取不回来时，模型看到的必须是「哪张图、没写一个字节」，
 * 而不是一个从外面冒进来的通用 IO 失败。
 *
 * 这条路上有两端各说一半：绑定层（[DocumentImagePlan.bind]）写着「字节没能从这条通道整份取回 ⇒
 * 点名这张图，并保证一个字节都没写」，工具层负责把这条通道的答案取来。工具层当时只兜住了
 * `FileToolException`（通道自己拒绝），没兜住 `stat` 在文件不存在时抛的 `NoSuchFileException`——
 * 那句「文件不存在」因此从来没机会被说出来。这三格拒绝加一格走通就是把两端咬在一起：
 *
 * - 图不存在：报 `WRITE_IMAGE_UNREADABLE` 并点名这张图，盘上不许多出一份文档。
 * - 图是个目录：同一个码，同样点名，同样不落盘。
 * - 通道自己拒绝（`FileToolException`）：仍然报 `WRITE_IMAGE_CHANNEL_FAILED`，不许被并进上一条——
 *   这两件事的下一步动作不同，一个换路径、一个查通道。
 *
 * 路径用设备上那种 `/sdcard/…` 写法交进来（工具的参数解析就要求绝对路径），[DeviceShapeBackend]
 * 把它接到临时目录里的同一形状路径上；除这一步之外全是真实的 `LocalFileToolBackend`，没有 mock 磁盘。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentDocumentImageChannelTest {
    @JvmField
    @Rule
    val folder = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    /** 图不存在：绑定层那句话才是模型能用的信息。 */
    @Test
    fun aMissingImageIsNamedInsteadOfSurfacingAsAGenericIoFailure() {
        val result = JSONObject(
            tools().writeDocument(
                JSONObject()
                    .put("path", "$DEVICE_DIR/out.docx")
                    .put(
                        "blocks",
                        JSONArray()
                            .put(JSONObject().put("type", "paragraph").put("text", "带一张不存在的图"))
                            .put(JSONObject().put("type", "image").put("path", "$DEVICE_DIR/absent.png").put("width_mm", 60)),
                    ),
            ).content,
        )

        assertFalse("图不存在却报成功：$result", result.getBoolean("ok"))
        assertEquals("WRITE_IMAGE_UNREADABLE", result.getString("code"))
        assertTrue("没点名是哪张图：$result", result.getString("message").contains("absent.png"))
        assertTrue("拒绝里没保证没落盘：$result", result.getString("message").contains("一个字节都没写"))
        assertFalse("拒绝之后盘上多出一份文档", onDisk("out.docx").exists())
    }

    /** 路径指向目录：整份回读拿不到字节，与「不存在」同一条码，但照样要点名。 */
    @Test
    fun anImageSlotHoldingADirectoryIsNamedByTheSameCode() {
        File(folder.root, "sdcard/Download/a-folder").mkdirs()
        val result = JSONObject(
            tools().writeDocument(
                JSONObject()
                    .put("path", "$DEVICE_DIR/out-dir.docx")
                    .put(
                        "blocks",
                        JSONArray()
                            .put(JSONObject().put("type", "paragraph").put("text", "图片槽里是个目录"))
                            .put(JSONObject().put("type", "image").put("path", "$DEVICE_DIR/a-folder")),
                    ),
            ).content,
        )

        assertFalse("目录当图用却报成功：$result", result.getBoolean("ok"))
        assertEquals("WRITE_IMAGE_UNREADABLE", result.getString("code"))
        assertTrue("没点名是哪个路径：$result", result.getString("message").contains("a-folder"))
        assertFalse("拒绝之后盘上多出一份文档", onDisk("out-dir.docx").exists())
    }

    /** 通道自己拒绝不许被压成「这张图取不回」：那条码说的是这条通道这次没答上来。 */
    @Test
    fun aChannelThatRefusesToAnswerStaysAttributedToTheChannel() {
        val unanswerable = "$DEVICE_DIR/locked.png"
        val result = JSONObject(
            tools(channelFailure = unanswerable).writeDocument(
                JSONObject()
                    .put("path", "$DEVICE_DIR/out-channel.docx")
                    .put(
                        "blocks",
                        JSONArray()
                            .put(JSONObject().put("type", "paragraph").put("text", "通道答不上来"))
                            .put(JSONObject().put("type", "image").put("path", unanswerable)),
                    ),
            ).content,
        )

        assertFalse("通道失败却报成功：$result", result.getBoolean("ok"))
        assertEquals("通道失败被并进了图片取不回：$result", "WRITE_IMAGE_CHANNEL_FAILED", result.getString("code"))
        assertFalse("拒绝之后盘上多出一份文档", onDisk("out-channel.docx").exists())
    }

    /** 走通的那一侧也要在：同一条路上图存在时正常落盘，否则上面三格可以靠「任何图都拒绝」假绿。 */
    @Test
    fun anImageThatIsReallyThereStillLandsOnDisk() {
        writePng("photo.png", 640, 480)
        val result = JSONObject(
            tools().writeDocument(
                JSONObject()
                    .put("path", "$DEVICE_DIR/good.docx")
                    .put(
                        "blocks",
                        JSONArray()
                            .put(JSONObject().put("type", "paragraph").put("text", "一张真图"))
                            .put(JSONObject().put("type", "image").put("path", "$DEVICE_DIR/photo.png").put("width_mm", 60)),
                    ),
            ).content,
        )

        assertTrue("真图这一格没成功：$result", result.getBoolean("ok"))
        assertEquals(1, result.getInt("images_written"))
        assertTrue("回执没把落盘的字节数报出来", onDisk("good.docx").length() > 0)
    }

    private fun tools(channelFailure: String? = null): AgentDocumentTools {
        val root = BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { false })
        return AgentDocumentTools(
            context,
            root,
            { false },
            NoOpLogger,
            fileBackend = { _, _ -> DeviceShapeBackend(LocalFileToolBackend(folder.root), folder.root, channelFailure) },
        )
    }

    private fun onDisk(name: String): File = File(File(folder.root, "sdcard/Download"), name)

    /** 一个字节头读得出宽高的 PNG：绑定层只看头，正文与包由真实写手组。 */
    private fun writePng(name: String, width: Int, height: Int) {
        val bytes = ByteArray(33)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 7).copyInto(bytes, 0)
        bytes.putBigEndian(8, 13)
        "IHDR".toByteArray().copyInto(bytes, 12)
        bytes.putBigEndian(16, width)
        bytes.putBigEndian(20, height)
        onDisk(name).let { target ->
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
    }

    private fun ByteArray.putBigEndian(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    /**
     * 设备形状的路径 → 临时目录里的真路径，其余一律交给真实的 [LocalFileToolBackend]。
     *
     * 工具的参数解析只收 `/` 开头的绝对路径，而 Windows 上临时目录可能不在 `/` 盘符下；不换算就会把夹具写到
     * 盘根去。除这一层换算外没有任何 mock，所以 `stat` 抛什么、`readAllBytes` 何时回 null 都是真实答案。
     */
    private class DeviceShapeBackend(
        private val delegate: FileToolBackend,
        private val root: File,
        private val channelFailure: String?,
    ) : FileToolBackend {
        override val environment: String get() = delegate.environment
        override val identity: ExecutionIdentity get() = delegate.identity
        override val maxWriteBytes: Int get() = delegate.maxWriteBytes

        override fun checkActive() = delegate.checkActive()

        override fun resolve(path: String): String = delegate.resolve(mapped(path))

        override fun stat(path: String): FileToolStat {
            if (path == channelFailure) throw FileToolException("PERMISSION_DENIED", "这条通道拒绝回答")
            return delegate.stat(mapped(path))
        }

        override fun readBytes(path: String, offset: Long, limit: Int): ByteArray =
            delegate.readBytes(mapped(path), offset, limit)

        override fun readAllBytes(path: String, maxBytes: Int): ByteArray? = delegate.readAllBytes(mapped(path), maxBytes)

        override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage =
            delegate.list(mapped(path), offset, limit, expectedRevision)

        override fun write(
            path: String,
            bytes: ByteArray,
            append: Boolean,
            expectedRevision: String?,
            expectedSha256: String?,
            requireAbsent: Boolean,
        ): FileToolWriteResult =
            delegate.write(mapped(path), bytes, append, expectedRevision, expectedSha256, requireAbsent)

        private fun mapped(path: String): String {
            if (path == channelFailure) return File(root, "sdcard-channel-failure.tmp").path
            if (path.startsWith(DEVICE_DIR)) return File(root, path.removePrefix("/")).path
            // 落盘层交回来的是 resolve 之后的绝对路径；这一版夹具只许它待在本目录里。
            val canonical = File(path).canonicalPath
            require(canonical.startsWith(root.canonicalPath + File.separator)) {
                "这一版夹具只接设备形状的路径与本目录 resolve 后的路径，收到 $path 说明换算漏了一层"
            }
            return canonical
        }
    }

    private companion object {
        const val DEVICE_DIR = "/sdcard/Download"
    }
}
