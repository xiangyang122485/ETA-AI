package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.os.PowerManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [AgentScreenAwakeLeaseTest.FailingPowerManager::class])
class AgentScreenAwakeLeaseTest {
    @Before
    fun resetFailures() {
        FailingPowerManager.failCreation = false
        FailingPowerManager.failInteractiveQuery = false
    }

    @Test
    fun creationFailureReturnsFalseAndAllowsRetry() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(PowerManager::class.java)).turnScreenOn(true)
        val lease = AgentScreenAwakeLease(context)
        FailingPowerManager.failCreation = true
        assertFalse("创建锁失败应返回 false，而不是中断运行启动", lease.acquire())
        FailingPowerManager.failCreation = false
        try {
            assertTrue(lease.acquire())
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        } finally {
            lease.release()
        }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun interactiveQueryFailureReturnsFalse() {
        val lease = AgentScreenAwakeLease(RuntimeEnvironment.getApplication())
        FailingPowerManager.failInteractiveQuery = true
        assertFalse("系统状态读取失败应返回 false，而不是中断运行启动", lease.acquire())
    }

    @Test
    fun sleepingScreenIsNotWoken() {
        val context = RuntimeEnvironment.getApplication()
        val power = context.getSystemService(PowerManager::class.java)
        shadowOf(power).turnScreenOn(false)
        val before = ShadowPowerManager.getLatestWakeLock()
        assertFalse(AgentScreenAwakeLease(context).acquire())
        assertFalse(power.isInteractive)
        assertSame(before, ShadowPowerManager.getLatestWakeLock())
    }

    @Test
    fun repeatedAcquireAndReleaseUseOneLock() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(PowerManager::class.java)).turnScreenOn(true)
        val lease = AgentScreenAwakeLease(context)
        try {
            assertTrue(lease.acquire())
            val first = ShadowPowerManager.getLatestWakeLock()
            assertTrue(lease.acquire())
            assertSame(first, ShadowPowerManager.getLatestWakeLock())
            assertTrue(first.isHeld)
        } finally {
            lease.release()
            lease.release()
        }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Implements(PowerManager::class)
    class FailingPowerManager : ShadowPowerManager() {
        @Implementation
        override fun newWakeLock(flags: Int, tag: String): PowerManager.WakeLock {
            if (failCreation) throw IllegalStateException("synthetic power service failure")
            return super.newWakeLock(flags, tag)
        }

        @Implementation
        override fun isInteractive(): Boolean {
            if (failInteractiveQuery) throw IllegalStateException("synthetic power service failure")
            return super.isInteractive()
        }

        companion object {
            var failCreation = false
            var failInteractiveQuery = false
        }
    }
}
