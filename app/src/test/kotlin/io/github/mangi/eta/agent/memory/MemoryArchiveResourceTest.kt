package io.github.mangi.eta.agent.memory

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 资源记忆的硬闸：副本必须真的进私有目录、图片必须按文件头认、Agent 提议不能直接生效、
 * 删除时副本要跟着走。任何一条松掉，用户看到的"已经记住/已经删除"就会和磁盘不一致。
 */
class MemoryArchiveResourceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val now = 1_700_000_000_000L
    private val reason = "这张登录页设计稿下轮改版还要对照间距和配色"

    @Test
    fun anAgentResourceWaitsForConfirmationAndSurvivesReopen() {
        val archived = store()
        val resource = archived.importResource(
            type = MemoryResourceType.Image,
            displayName = "login.png",
            mime = "image/png",
            open = { ByteArrayInputStream(pngBytes()) },
        )

        val pending = archived.remember(
            kind = MemoryArchiveKind.Fact,
            text = reason,
            tags = emptyList(),
            supersedes = emptyList(),
            sourceConversation = null,
            nowMillis = now,
            resource = resource,
            source = MemoryArchiveSource.Agent,
            status = MemoryArchiveStatus.Pending,
        )

        assertEquals(MemoryArchiveStatus.Pending, pending.status)
        assertEquals(MemoryArchiveSource.Agent, pending.source)
        assertEquals(1, archived.resourceUsage().pendingEntries)
        val reopened = store().entries().single()
        assertEquals(MemoryArchiveStatus.Pending, reopened.status)
        assertEquals(MemoryResourceType.Image, reopened.resource?.type)
        assertTrue("副本必须留在私有目录里", File(reopened.resource!!.locator).isFile)

        val confirmed = archived.confirmPending(reopened.id)
        assertEquals(MemoryArchiveStatus.Active, confirmed.status)
        assertEquals(MemoryArchiveStatus.Active, store().entries().single().status)
        val again = assertThrows(MemoryArchiveException::class.java) { archived.confirmPending(reopened.id) }
        assertEquals("MEMORY_ENTRY_NOT_PENDING", again.code)
    }

    @Test
    fun theSameBytesAreStoredOnceEvenWithDifferentNames() {
        val archived = store()

        val first = archived.importResource(MemoryResourceType.Image, "a.png", "image/png") {
            ByteArrayInputStream(pngBytes())
        }
        val second = archived.importResource(MemoryResourceType.Image, "b.png", "image/png") {
            ByteArrayInputStream(pngBytes())
        }

        assertEquals(first.sha256, second.sha256)
        assertEquals("同样内容不许占两份空间", first.locator, second.locator)
        assertEquals(1, resourceDir().listFiles()!!.count { it.isFile })
    }

    @Test
    fun aFakeImageIsRejectedBeforeItIsKept() {
        val archived = store()

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.importResource(MemoryResourceType.Image, "notes.png", "image/png") {
                ByteArrayInputStream("this is not an image".toByteArray())
            }
        }

        assertEquals("MEMORY_RESOURCE_NOT_IMAGE", failure.code)
        assertFalse("拒掉后不许留下半个文件", resourceDir().listFiles()?.any { it.isFile } == true)
    }

    @Test
    fun oversizedAndEmptyImportsLeaveNoResidue() {
        val archived = MemoryArchiveStore(temporaryFolder.root, maxResourceBytes = 8, maxTotalResourceBytes = 64)

        val tooLarge = assertThrows(MemoryArchiveException::class.java) {
            archived.importResource(MemoryResourceType.File, "big.bin", "application/octet-stream") {
                ByteArrayInputStream(ByteArray(9) { 1 })
            }
        }
        assertEquals("MEMORY_RESOURCE_TOO_LARGE", tooLarge.code)

        val empty = assertThrows(MemoryArchiveException::class.java) {
            archived.importResource(MemoryResourceType.File, "empty.bin", "application/octet-stream") {
                ByteArrayInputStream(ByteArray(0))
            }
        }
        assertEquals("MEMORY_RESOURCE_EMPTY", empty.code)
        assertFalse(resourceDir().listFiles()?.any { it.isFile } == true)
    }

    @Test
    fun theTotalQuotaRejectsTheSecondCopyWithoutDroppingTheFirst() {
        val archived = MemoryArchiveStore(temporaryFolder.root, maxTotalResourceBytes = 8)
        archived.importResource(MemoryResourceType.File, "a.txt", "text/plain") {
            ByteArrayInputStream(ByteArray(5) { 1 })
        }

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.importResource(MemoryResourceType.File, "b.txt", "text/plain") {
                ByteArrayInputStream(ByteArray(5) { 2 })
            }
        }

        assertEquals("MEMORY_RESOURCE_STORAGE_FULL", failure.code)
        assertEquals(archived.resourceUsage().bytes, resourceDir().listFiles()!!.filter { it.isFile }.sumOf { it.length() })
        assertEquals("多出来的副本必须清掉", 1, resourceDir().listFiles()!!.count { it.isFile })
    }

    @Test
    fun aResourceWithoutARealReasonIsRefused() {
        val archived = store()
        val resource = archived.importResource(MemoryResourceType.File, "manual.pdf", "application/pdf") {
            ByteArrayInputStream("pdf".toByteArray())
        }

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.remember(
                kind = MemoryArchiveKind.Fact,
                text = "看这个",
                tags = emptyList(),
                supersedes = emptyList(),
                sourceConversation = null,
                nowMillis = now,
                resource = resource,
                source = MemoryArchiveSource.User,
                status = MemoryArchiveStatus.Active,
            )
        }

        assertEquals("MEMORY_RESOURCE_NEEDS_REASON", failure.code)
        assertEquals(0, archived.entries().size)
    }

    @Test
    fun anAgentCannotWriteAnAlreadyActiveResource() {
        val archived = store()
        val resource = archived.importResource(MemoryResourceType.File, "manual.pdf", "application/pdf") {
            ByteArrayInputStream("pdf".toByteArray())
        }

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.remember(
                kind = MemoryArchiveKind.Fact,
                text = reason,
                tags = emptyList(),
                supersedes = emptyList(),
                sourceConversation = null,
                nowMillis = now,
                resource = resource,
                source = MemoryArchiveSource.Agent,
                status = MemoryArchiveStatus.Active,
            )
        }

        assertEquals("MEMORY_ENTRY_INVALID", failure.code)
        assertEquals(0, archived.entries().size)
    }

    @Test
    fun credentialsInALinkAreRefusedAndTheHostBecomesTheTitle() {
        val archived = store()

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.remember(
                kind = MemoryArchiveKind.Fact,
                text = reason,
                tags = emptyList(),
                supersedes = emptyList(),
                sourceConversation = null,
                nowMillis = now,
                resource = MemoryResource(
                    type = MemoryResourceType.Link,
                    locator = "https://example.com/docs?access_token=secret",
                    title = "",
                ),
                source = MemoryArchiveSource.User,
                status = MemoryArchiveStatus.Active,
            )
        }
        assertEquals("MEMORY_RESOURCE_INVALID", failure.code)

        val entry = archived.remember(
            kind = MemoryArchiveKind.Fact,
            text = reason,
            tags = emptyList(),
            supersedes = emptyList(),
            sourceConversation = null,
            nowMillis = now,
            resource = MemoryResource(
                type = MemoryResourceType.Link,
                locator = "https://example.com/docs/page",
                title = "",
            ),
            source = MemoryArchiveSource.User,
            status = MemoryArchiveStatus.Active,
        )

        assertEquals("example.com/docs/page", entry.resource?.title)
    }

    @Test
    fun deletingOneOfTwoEntriesKeepsTheSharedCopyUntilTheLastOneGoes() {
        val archived = store()
        val resource = archived.importResource(MemoryResourceType.Image, "shared.png", "image/png") {
            ByteArrayInputStream(pngBytes())
        }
        val first = archived.remember(
            kind = MemoryArchiveKind.Fact,
            text = "这张图是登录页的第一版，用来对照间距",
            tags = emptyList(),
            supersedes = emptyList(),
            sourceConversation = null,
            nowMillis = now,
            resource = resource,
            source = MemoryArchiveSource.User,
            status = MemoryArchiveStatus.Active,
        )
        val second = archived.remember(
            kind = MemoryArchiveKind.Fact,
            text = "同一张图还用来对照按钮配色",
            tags = emptyList(),
            supersedes = emptyList(),
            sourceConversation = null,
            nowMillis = now + 1,
            resource = resource,
            source = MemoryArchiveSource.User,
            status = MemoryArchiveStatus.Active,
        )

        archived.forget(first.id)
        assertTrue("另一条还在引用，副本不能删", File(resource.locator).isFile)

        archived.forget(second.id)
        assertFalse("最后一条引用没了，副本必须一起删", File(resource.locator).exists())
    }

    @Test
    fun anUnreferencedCopyIsCleanedUp() {
        val archived = store()
        val resource = archived.importResource(MemoryResourceType.File, "orphan.txt", "text/plain") {
            ByteArrayInputStream("orphan".toByteArray())
        }
        assertTrue(File(resource.locator).isFile)

        assertEquals(1, archived.cleanupOrphanedResources())

        assertFalse(File(resource.locator).exists())
    }

    @Test
    fun anExternalPathCannotBeArchivedAsAResource() {
        val archived = store()
        val outside = File(temporaryFolder.root, "outside.txt").apply { writeText("outside") }

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.remember(
                kind = MemoryArchiveKind.Fact,
                text = reason,
                tags = emptyList(),
                supersedes = emptyList(),
                sourceConversation = null,
                nowMillis = now,
                resource = MemoryResource(
                    type = MemoryResourceType.File,
                    locator = outside.absolutePath,
                    title = "outside.txt",
                ),
                source = MemoryArchiveSource.User,
                status = MemoryArchiveStatus.Active,
            )
        }

        assertEquals("MEMORY_RESOURCE_NOT_IMPORTED", failure.code)
    }

    private fun store(): MemoryArchiveStore = MemoryArchiveStore(temporaryFolder.root)

    private fun resourceDir(): File = File(temporaryFolder.root, "memory/resources")

    private fun pngBytes(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            "fake-body".toByteArray()
}
