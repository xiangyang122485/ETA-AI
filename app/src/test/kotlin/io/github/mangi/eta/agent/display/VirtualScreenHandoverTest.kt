package io.github.mangi.eta.agent.display

import android.app.Application
import io.github.mangi.eta.data.model.VirtualScreenSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VirtualScreenHandoverTest {
    private val saved = mutableMapOf<String, Any?>()
    private lateinit var originalDisplay: AdbDisplayState

    @Before
    fun setUp() {
        listOf(
            "scope", "runActive", "handoverOpen", "handoverEpisode", "handoverResumeClaimedEpisode",
            "handoverResumeResult", "coordinateEpoch", "endedHandoverEpisode", "parkPhase",
            "displayActionsInFlight", "closing", "closeAfterUnpark", "runGeneration",
            "handoverByAgent", "parkPending", "parkRequestedAtMs",
        ).forEach { saved[it] = field(it).get(null) }
        saved["display"] = display().value
        saved["settings"] = settings().value
        saved["pendingHandoff"] = pendingHandoff().get()
        field("scope").set(null, null)
        field("runActive").set(null, true)
        field("handoverOpen").set(null, true)
        field("handoverEpisode").set(null, 42L)
        field("handoverResumeClaimedEpisode").set(null, -1L)
        originalDisplay = AdbDisplayState(
            state = "holding", pid = 123, displayId = 7, name = "eta-vd-test",
            width = 480, height = 800, densityDpi = 160, trusted = 1,
            deadlineEpochMs = System.currentTimeMillis() + 60_000,
            updatedEpochMs = System.currentTimeMillis(), flagsApplied = 0,
            flagsSkipped = "", error = "", parked = true,
            parkTask = 12, parkPackage = "test.app",
        )
        display().value = originalDisplay
    }

    @After
    fun tearDown() {
        saved.forEach { (name, value) ->
            when (name) {
                "display" -> display().value = value as AdbDisplayState?
                "settings" -> settings().value = value as VirtualScreenSettings
                "pendingHandoff" -> pendingHandoff().set(value as ParkHandoff?)
                else -> field(name).set(null, value)
            }
        }
    }

    @Test
    fun missingReadDoesNotConfirmReturn() {
        assertFalse(runBlocking { VirtualScreenCoordinator.resumeHandover(42L) })
    }

    @Test
    fun missingReadKeepsParkedTarget() {
        runBlocking { VirtualScreenCoordinator.resumeHandover(42L) }
        assertEquals(originalDisplay, VirtualScreenCoordinator.displayState.value)
    }

    @Test
    fun failedReturnKeepsHandoverOpen() {
        runBlocking { VirtualScreenCoordinator.resumeHandover(42L) }
        assertTrue(VirtualScreenCoordinator.handoverIsOpen())
    }

    @Test
    fun lateAnswerDoesNotCloseNewEpisode() {
        runBlocking { VirtualScreenCoordinator.resumeHandover(41L) }
        assertTrue(VirtualScreenCoordinator.handoverIsOpen())
        assertEquals(42L, VirtualScreenCoordinator.handoverEpisode)
        assertEquals(-1L, field("handoverResumeClaimedEpisode").get(null))
    }

    @Test
    fun lateEndDoesNotCloseNewEpisode() {
        VirtualScreenCoordinator.endHandover(41L)
        assertTrue(VirtualScreenCoordinator.handoverIsOpen())
        assertEquals(42L, VirtualScreenCoordinator.handoverEpisode)
    }

    @Test
    fun endingCurrentEpisodeIsVisibleToOtherRuns() {
        VirtualScreenCoordinator.endHandover(42L)
        assertFalse(VirtualScreenCoordinator.handoverIsOpen())
        assertEquals(42L, VirtualScreenCoordinator.endedHandoverEpisode)
        assertEquals(originalDisplay, VirtualScreenCoordinator.displayState.value)
    }

    @Test
    fun movingTimeoutDoesNotAdmitAnAction() {
        val phase = field("parkPhase")
        phase.set(null, phase.type.enumConstants.single { it.toString() == "MOVING" })
        val before = field("displayActionsInFlight").get(null)
        assertEquals(false, VirtualScreenCoordinator.beginDisplayAction(0L) as Any)
        assertEquals(before, field("displayActionsInFlight").get(null))
    }

    @Test
    fun closingDoesNotAdmitAnAction() {
        field("closing").set(null, true)
        val before = field("displayActionsInFlight").get(null)
        assertEquals(false, VirtualScreenCoordinator.beginDisplayAction(0L) as Any)
        assertEquals(before, field("displayActionsInFlight").get(null))
    }

    @Test
    fun deferredCloseRemainsPendingWhileTheUserStillHasTheApp() {
        field("runActive").set(null, false)
        field("closeAfterUnpark").set(null, true)
        VirtualScreenCoordinator::class.java.getDeclaredMethod("finishDeferredClose").apply {
            isAccessible = true
        }.invoke(VirtualScreenCoordinator)
        assertEquals(true, field("closeAfterUnpark").get(null))
        assertEquals(originalDisplay, display().value)
    }

    @Test
    fun queuedCloseDoesNotClearTheDisplayOfANewRun() {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + dispatcher)
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor.submit { waiting.countDown(); release.await(10, TimeUnit.SECONDS) }
        try {
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            field("scope").set(null, scope)
            field("runActive").set(null, false)
            settings().value = settings().value.copy(enabled = false)
            val target = originalDisplay.copy(parked = false)
            display().value = target
            VirtualScreenCoordinator::class.java.getDeclaredMethod("requestClose").apply {
                isAccessible = true
            }.invoke(VirtualScreenCoordinator)
            val close = job.children.single()
            VirtualScreenCoordinator.onRunStarted()
            release.countDown()
            runBlocking { withTimeout(10_000) { close.join() } }
            assertEquals(target, display().value)
        } finally {
            release.countDown()
            scope.cancel()
            dispatcher.close()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun unknownTrackingReadPreservesTheParkedTarget() {
        assertTrue(acceptRead(AdbDisplayRead.Unknown))
        assertEquals(originalDisplay, display().value)
        assertTrue(acceptRead(AdbDisplayRead.Known(originalDisplay)))
        assertFalse(acceptRead(AdbDisplayRead.Known(originalDisplay.copy(parked = false))))
        assertFalse(checkNotNull(display().value).parked)
    }

    private fun acceptRead(read: AdbDisplayRead) = VirtualScreenCoordinator::class.java
        .getDeclaredMethod("acceptTrackedParkRead", AdbDisplayRead::class.java).apply {
            isAccessible = true
        }.invoke(VirtualScreenCoordinator, read) as Boolean

    @Suppress("UNCHECKED_CAST")
    private fun pendingHandoff() = field("pendingHandoff").get(null) as AtomicReference<ParkHandoff?>

    @Suppress("UNCHECKED_CAST")
    private fun settings() = field("settings").get(null) as MutableStateFlow<VirtualScreenSettings>

    private fun field(name: String) = VirtualScreenCoordinator::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    @Suppress("UNCHECKED_CAST")
    private fun display() = field("display").get(null) as MutableStateFlow<AdbDisplayState?>
}
