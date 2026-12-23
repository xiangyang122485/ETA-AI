package io.github.mangi.eta.agent.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 批次账目按运行分开这件事。
 *
 * 上游 3.3.4 允许同时跑好几趟运行，每一趟各有自己的一批工具调用。这一批的"最后一条"决定
 * 要不要给模型回一份完整节点树（见 #34）：共用一个计数器时，另一趟还剩几条会让这一批中间那一步
 * 被当成"不是最后一条"，模型就在没看清界面的情况下继续猜。搬运也读同一份账，账错了它就等不到干净边界。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VirtualScreenBatchAccountingTest {
    @Test
    fun interleavedRunsKeepTheirOwnBatchCounts() {
        val generation = VirtualScreenCoordinator.toolBatchGeneration
        VirtualScreenCoordinator.beginToolBatch("batch-run-a", 3)
        VirtualScreenCoordinator.beginToolBatch("batch-run-b", 1)

        // b 那一批只有一条，它自己就是最后一条——不能被 a 还剩的三条顶掉。
        assertTrue(VirtualScreenCoordinator.lastToolInBatch("batch-run-b"))
        assertFalse(VirtualScreenCoordinator.lastToolInBatch("batch-run-a"))

        // a 每跑完一条报一声；只剩一条时才轮到它回那份完整树。
        VirtualScreenCoordinator.noteToolCompleted("batch-run-a")
        assertFalse(VirtualScreenCoordinator.lastToolInBatch("batch-run-a"))
        VirtualScreenCoordinator.noteToolCompleted("batch-run-a")
        assertTrue(VirtualScreenCoordinator.lastToolInBatch("batch-run-a"))

        assertTrue(VirtualScreenCoordinator.toolBatchGeneration > generation)

        VirtualScreenCoordinator.endToolBatch("batch-run-a")
        VirtualScreenCoordinator.endToolBatch("batch-run-b")
    }

    @Test
    fun anUnreportedRunFallsBackToSendingTheFullTree() {
        // 没走到 beginToolBatch 的那一趟（老路径、或报错了没报上）按"最后一条"处理：
        // 多回一份树只是多花 token，少回一份却让模型看不清界面接着猜。
        assertTrue(VirtualScreenCoordinator.lastToolInBatch("batch-run-never-started"))
    }

    @Test
    fun endingOneRunDoesNotCloseAnotherRunsBatch() {
        VirtualScreenCoordinator.beginToolBatch("batch-run-c", 2)
        VirtualScreenCoordinator.beginToolBatch("batch-run-d", 2)

        VirtualScreenCoordinator.endToolBatch("batch-run-c")

        // 另一趟的批次还开着，账不能跟着一起清——否则搬运会在一批动作中间切进去。
        assertFalse(VirtualScreenCoordinator.lastToolInBatch("batch-run-d"))
        VirtualScreenCoordinator.endToolBatch("batch-run-d")
        assertTrue(VirtualScreenCoordinator.lastToolInBatch("batch-run-d"))
    }
}
