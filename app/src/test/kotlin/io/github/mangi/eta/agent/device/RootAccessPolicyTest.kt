package io.github.mangi.eta.agent.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootAccessPolicyTest {
    @Test fun rootSignalCoversVisibleSuRootManagerAndPreviousGrant() {
        assertTrue(hasRootSignal(suPresent = true, managerPresent = false, wasGranted = false))
        assertTrue(hasRootSignal(suPresent = false, managerPresent = true, wasGranted = false))
        assertTrue(hasRootSignal(suPresent = false, managerPresent = false, wasGranted = true))
        // 看不到 su、也没装管理器、更没授过权：普通无根设备，不该执行 su。
        assertFalse(hasRootSignal(suPresent = false, managerPresent = false, wasGranted = false))
    }

    @Test fun rootManagerPackagesCoverMainstreamManagers() {
        assertEquals(
            setOf("me.weishu.kernelsu", "com.rifsxd.ksunext", "com.topjohnwu.magisk", "me.bmax.apatch"),
            ROOT_MANAGER_PACKAGES.toSet(),
        )
    }

    @Test fun availabilityDoesNotGrantRootWhileWaiting() {
        assertFalse(RootAccessState(suPresent = true, isChecking = true).isGranted)
        assertFalse(RootAccessState(RootAccessStatus.TIMED_OUT, suPresent = true).isGranted)
        assertTrue(RootAccessState(RootAccessStatus.GRANTED, suPresent = true).isGranted)
    }

    @Test fun transientFailurePreservesPreviousAuthorizationWhileExplicitDenialClearsIt() {
        val unavailable = BoundedRootCommandExecutor.Result.failed("ROOT_UNAVAILABLE")
        val timedOut = BoundedRootCommandExecutor.Result(
            exitCode = -2,
            stdout = "",
            stderr = "",
            timedOut = true,
            truncated = false,
        )
        val denied = BoundedRootCommandExecutor.Result(
            exitCode = 1,
            stdout = "",
            stderr = "Permission denied",
            timedOut = false,
            truncated = false,
        )
        val granted = BoundedRootCommandExecutor.Result(
            exitCode = 0,
            stdout = "0\n",
            stderr = "",
            timedOut = false,
            truncated = false,
        )

        assertEquals(RootAccessStatus.UNAVAILABLE to true, classifyRootProbeOutcome(wasGranted = true, unavailable))
        assertEquals(RootAccessStatus.TIMED_OUT to true, classifyRootProbeOutcome(wasGranted = true, timedOut))
        assertEquals(RootAccessStatus.DENIED to false, classifyRootProbeOutcome(wasGranted = true, denied))
        assertEquals(RootAccessStatus.GRANTED to true, classifyRootProbeOutcome(wasGranted = false, granted))
    }

    @Test fun autoRetryRunsOnlyForPreviouslyGrantedNonDeniedStatesAfterCooldown() {
        assertTrue(shouldAutoRetryOnUse(RootAccessStatus.UNAVAILABLE, wasGranted = true, elapsedSinceLastRetryMs = 5_000L))
        assertTrue(shouldAutoRetryOnUse(RootAccessStatus.TIMED_OUT, wasGranted = true, elapsedSinceLastRetryMs = 6_000L))
        assertTrue(shouldAutoRetryOnUse(RootAccessStatus.UNKNOWN, wasGranted = true, elapsedSinceLastRetryMs = 5_000L))
        assertFalse(shouldAutoRetryOnUse(RootAccessStatus.UNAVAILABLE, wasGranted = true, elapsedSinceLastRetryMs = 4_999L))
        assertFalse(shouldAutoRetryOnUse(RootAccessStatus.DENIED, wasGranted = true, elapsedSinceLastRetryMs = 10_000L))
        assertFalse(shouldAutoRetryOnUse(RootAccessStatus.GRANTED, wasGranted = true, elapsedSinceLastRetryMs = 10_000L))
        assertFalse(shouldAutoRetryOnUse(RootAccessStatus.UNAVAILABLE, wasGranted = false, elapsedSinceLastRetryMs = 10_000L))
    }

    @Test fun foregroundProbeOnlyWhenThereIsARootSignal() {
        assertTrue(shouldProbeOnForeground(RootAccessStatus.UNAVAILABLE, rootSignal = true, wasGranted = false, elapsedSinceLastProbeMs = 10_000L))
        assertTrue(shouldProbeOnForeground(RootAccessStatus.NOT_GRANTED, rootSignal = true, wasGranted = false, elapsedSinceLastProbeMs = 10_000L))
        assertTrue(shouldProbeOnForeground(RootAccessStatus.TIMED_OUT, rootSignal = false, wasGranted = false, elapsedSinceLastProbeMs = 10_000L))
        assertTrue(shouldProbeOnForeground(RootAccessStatus.UNAVAILABLE, rootSignal = false, wasGranted = true, elapsedSinceLastProbeMs = 10_000L))
        // 拒绝态也要复探：授权可能是在 KernelSU/APatch 管理器里后补的。
        assertTrue(shouldProbeOnForeground(RootAccessStatus.DENIED, rootSignal = true, wasGranted = false, elapsedSinceLastProbeMs = 30_000L, cooldownMs = 30_000L))
        assertFalse(shouldProbeOnForeground(RootAccessStatus.DENIED, rootSignal = true, wasGranted = false, elapsedSinceLastProbeMs = 29_999L, cooldownMs = 30_000L))
        assertFalse(shouldProbeOnForeground(RootAccessStatus.GRANTED, rootSignal = true, wasGranted = true, elapsedSinceLastProbeMs = 10_000L))
        assertFalse(shouldProbeOnForeground(RootAccessStatus.UNAVAILABLE, rootSignal = false, wasGranted = false, elapsedSinceLastProbeMs = 10_000L))
        assertFalse(shouldProbeOnForeground(RootAccessStatus.UNAVAILABLE, rootSignal = true, wasGranted = false, elapsedSinceLastProbeMs = 9_999L))
    }

    @Test fun suResolutionPrefersKnownAbsolutePathsThenFallsBackToPath() {
        assertEquals(
            "/data/adb/ksu/bin/su",
            resolveSuBinary({ it == "/data/adb/ksu/bin/su" }, listOf("/system/bin")),
        )
        assertEquals(
            "/system/bin/su",
            resolveSuBinary({ it == "/system/bin/su" }, emptyList()),
        )
        val pathSu = File("/opt/bin", "su").path
        assertEquals(
            pathSu,
            resolveSuBinary({ it == pathSu }, listOf("/opt/bin", "/system/bin")),
        )
        assertEquals(null, resolveSuBinary({ false }, listOf("/system/bin", "/system/xbin")))
    }
}
