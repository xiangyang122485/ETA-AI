package io.github.mangi.eta.agent.display

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayIdentityGuardTest {

    @Test
    fun identityIncludesOwnerAndGenerationNotOnlyDisplayId() {
        val first = VirtualDisplayIdentity(ownerPid = 101, displayId = 69, generation = 1)
        val recycled = VirtualDisplayIdentity(ownerPid = 202, displayId = 69, generation = 2)

        assertTrue(first.matches(101, 69, 1))
        assertFalse(first.matches(202, 69, 1))
        assertFalse(first.matches(101, 69, 2))
        assertFalse(first == recycled)
    }

    @Test
    fun textInsertionPassesTheVerifiedDisplayToEveryTreeRead() {
        val source = source("agent/display/MirrorTextController.kt")

        assertTrue(source.contains("findById(context, targetDisplay, expectedIdentity)"))
        assertTrue(source.contains("inputTextFocused(text, live.displayId)"))
        assertTrue(source.contains("inputTextUniqueEditable(text, live.displayId)"))
        assertFalse(source.contains("service.inputTextFocused(text)"))
        assertFalse(source.contains("service.inputTextUniqueEditable(text)"))
    }

    @Test
    fun uniqueEditableSettleReadsStayOnTheSameDisplay() {
        val source = source("agent/accessibility/AgentAccessibilityService.kt")

        assertTrue(source.contains("captureNodeSnapshot(MAX_UNFOCUSED_NODES, displayId)"))
        assertTrue(source.contains("setTextNode(snapshot, only.index, text, displayId)"))
    }

    @Test
    fun anUnusableLedgerNeverFallsBackToAnotherNamedDisplay() {
        val source = source("agent/accessibility/AgentDisplayTarget.kt")

        assertTrue(source.contains("?: return uniqueVd(context)"))
        assertFalse(source.contains("?: uniqueVd(context)"))
        assertTrue(source.contains("!state.isHolding || !state.isAlive()"))
        assertTrue(source.contains("VirtualScreenCoordinator.isParkedOn(displayId)"))
    }

    @Test
    fun unresolvedVirtualDisplayNeverSilentlyRetargetsTheMainDisplay() {
        val source = source("agent/accessibility/AgentAccessibilityService.kt")

        assertTrue(source.contains("if (!VirtualScreenCoordinator.isFeatureEnabled()) return Display.DEFAULT_DISPLAY"))
        assertTrue(source.contains("tracked?.parked == true && visible?.displayId == tracked.displayId"))
        assertTrue(source.contains("return -1"))
        assertTrue(source.contains("if (targetDisplay == null && VirtualScreenCoordinator.isFeatureEnabled())"))
    }

    @Test
    fun surfaceReuseRequiresTheSameDisplayIdentity() {
        val source = source("agent/display/MirrorSurfaceSession.kt")

        assertTrue(source.contains("this.identity == identity"))
        assertTrue(source.contains("MirrorSurfaceBroker.offer(created, width, height, identity)"))
        assertTrue(source.contains("beginMirrorStream(offered.token, identity)"))
    }

    @Test
    fun asynchronousSurfaceCommandsAreSerializedAndRechecked() {
        val source = source("agent/display/VirtualScreenCoordinator.kt")

        assertTrue(source.contains("streamCommandMutex.withLock"))
        assertTrue(source.contains("if (!isStreamCurrent(token, identity)) return@withLock"))
        assertTrue(source.contains("if (streamToken.isNotEmpty()) return@withLock"))
    }

    @Test
    fun unknownContentCannotAttachASurfaceOrTakeScreencap() {
        val viewer = source("ui/screens/tools/VirtualScreenViewerScreen.kt")
        val stage = source("agent/overlay/ui/VirtualDisplayStageCard.kt")
        val capture = source("agent/display/VirtualScreenCapture.kt")

        assertTrue(viewer.contains("!contentKnownPresent"))
        assertTrue(viewer.contains("captured.error == VirtualScreenCapture.ERROR_NO_ACCESSIBILITY"))
        assertTrue(stage.contains("contentPresent != true"))
        assertTrue(stage.contains("VirtualScreenCapture.ContentState.Unknown -> {\n                    contentPresent = null\n                    session.detach()"))
        assertFalse(capture.contains("return screenCap(display, sampleSize, startedAt, ERROR_NO_ACCESSIBILITY)"))
    }

    @Test
    fun internalCanvasKeepsItsExistingRoutingWhileExternalFramesRequireIdentity() {
        val source = source("agent/virtualdisplay/VirtualDisplayController.kt")

        assertTrue(source.contains("if (externalDisplayId < 0) return@synchronized identity == null"))
        assertTrue(source.contains("externalIdentity == identity"))
        assertTrue(source.contains("VirtualScreenCoordinator.identityFor(state) == identity"))
    }

    @Test
    fun framePumpOnlyCapturesWhenVisibleAndBoundsSeedRetries() {
        val source = source("agent/runtime/AgentRuntimeService.kt")

        assertTrue(source.contains("val visible = overlayHost.isCapsuleVisible || expanded"))
        assertTrue(source.contains("if (visible && !streamBusy"))
        assertTrue(source.contains("seedAttempts < 3"))
        assertTrue(source.contains("adbFrameSeedFailedIdentity = identity"))
    }

    private fun source(relativePath: String): String {
        val path = "app/src/main/kotlin/io/github/mangi/eta/$relativePath"
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, path).isFile) dir = dir.parentFile
        return dir?.let { File(it, path).readText() }
            ?: error("定位不到 $path，这条守卫等于没跑")
    }
}
