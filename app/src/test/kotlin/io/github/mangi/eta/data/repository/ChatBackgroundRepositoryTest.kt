package io.github.mangi.eta.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatBackgroundRepositoryTest {
    @Test
    fun targetSizeKeepsSmallImagesAndScalesTheLongEdge() {
        assertEquals(800 to 600, ChatBackgroundRepository.targetSize(800, 600, 1600))
        assertEquals(1600 to 1200, ChatBackgroundRepository.targetSize(3200, 2400, 1600))
        assertEquals(1200 to 1600, ChatBackgroundRepository.targetSize(2400, 3200, 1600))
    }

    @Test
    fun targetSizeNeverReturnsZeroOrNegativeSide() {
        assertEquals(1 to 1, ChatBackgroundRepository.targetSize(0, -3, 1600))
        assertEquals(1 to 1600, ChatBackgroundRepository.targetSize(1, 3200, 1600))
    }
}
