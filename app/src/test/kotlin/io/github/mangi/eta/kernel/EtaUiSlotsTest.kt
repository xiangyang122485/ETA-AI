package io.github.mangi.eta.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaUiSlotsTest {
    private fun text(value: String = "计划胶囊") = EtaUiNode.Text(value)

    private fun contribution(
        id: String = "slot.plan",
        slotId: String = EtaUiSlots.CHAT_TOP.id,
        priority: Int = 0,
        exclusive: Boolean = false,
        nodes: List<EtaUiNode> = listOf(text()),
    ) = EtaUiSlotContribution(id, slotId, priority, exclusive, nodes)

    private fun code(block: () -> Unit): String {
        val error = assertThrows(EtaUiSlotValidationException::class.java) { block() }
        return error.code
    }

    @Test
    fun validatorRejectsUnsafeOrOversizedTrees() {
        assertEquals(
            "UI_SLOT_UNKNOWN",
            code { EtaUiSlotValidator.validate(contribution(slotId = "chat.unknown")) },
        )
        assertEquals(
            "UI_ACTION_ID_INVALID",
            code { EtaUiSlotValidator.validate(contribution(nodes = listOf(EtaUiNode.Button("打开", "../../bad")))) },
        )
        assertEquals(
            "UI_URL_SCHEME_INVALID",
            code { EtaUiSlotValidator.validate(contribution(nodes = listOf(EtaUiNode.Image("http://example.com/a.png")))) },
        )
        assertEquals(
            "UI_URL_HOST_INVALID",
            code { EtaUiSlotValidator.validate(contribution(nodes = listOf(EtaUiNode.WebViewIsland("https://localhost/x")))) },
        )
        assertEquals(
            "UI_URL_HOST_INVALID",
            code { EtaUiSlotValidator.validate(contribution(nodes = listOf(EtaUiNode.Image("https://192.168.1.2/a.png")))) },
        )
        assertEquals(
            "UI_NODE_COUNT_EXCEEDED",
            code {
                EtaUiSlotValidator.validate(
                    contribution(nodes = List(EtaUiSlotValidator.MAX_NODES + 1) { text() }),
                )
            },
        )
        var nested: EtaUiNode = text()
        repeat(EtaUiSlotValidator.MAX_DEPTH + 1) { nested = EtaUiNode.Column(listOf(nested)) }
        assertEquals(
            "UI_NODE_DEPTH_EXCEEDED",
            code { EtaUiSlotValidator.validate(contribution(nodes = listOf(nested))) },
        )
        EtaUiSlotValidator.validate(
            contribution(nodes = listOf(EtaUiNode.WebViewIsland("https://example.com/embed", 240))),
        )
    }

    @Test
    fun sharedSlotsSortByPriorityAndRespectCapacity() {
        val registry = EtaUiSlotRegistry()
        val low = registry.install("plugin.one", contribution(id = "slot.low", priority = 1))
        val high = registry.install("plugin.two", contribution(id = "slot.high", priority = 10))
        val mid = registry.install("plugin.three", contribution(id = "slot.mid", priority = 5))
        val snapshot = registry.snapshot(EtaUiSlots.CHAT_TOP.id)
        assertEquals(listOf("plugin.two", "plugin.three", "plugin.one"), snapshot.map { it.ownerId })
        assertEquals(3, registry.activeCount(EtaUiSlots.CHAT_TOP.id))
        val full = assertThrows(EtaUiSlotUnavailableException::class.java) {
            registry.install("plugin.four", contribution(id = "slot.full", priority = 99))
        }
        assertEquals("UI_SLOT_FULL", full.code)
        high.close()
        assertEquals(listOf("plugin.three", "plugin.one"), registry.snapshot(EtaUiSlots.CHAT_TOP.id).map { it.ownerId })
        low.close()
        mid.close()
        assertEquals(0, registry.activeCount(EtaUiSlots.CHAT_TOP.id))
        assertTrue(registry.revision > 0)
    }

    @Test
    fun exclusiveSlotsUseLeaseAndReleaseCleanly() {
        val registry = EtaUiSlotRegistry()
        val spec = EtaUiSlots.CHAT_MESSAGE_OVERLAY.id
        assertEquals(
            "UI_SLOT_EXCLUSIVE_REQUIRED",
            code { registry.install("plugin.one", contribution(id = "slot.bad", slotId = spec, exclusive = false)) },
        )
        assertEquals(
            "UI_SLOT_EXCLUSIVE_UNSUPPORTED",
            code {
                registry.install(
                    "plugin.one",
                    contribution(id = "slot.bad", slotId = EtaUiSlots.CHAT_TOP.id, exclusive = true),
                )
            },
        )
        val first = registry.install("plugin.one", contribution(id = "slot.overlay", slotId = spec, exclusive = true))
        val busy = assertThrows(EtaUiSlotUnavailableException::class.java) {
            registry.install("plugin.two", contribution(id = "slot.overlay", slotId = spec, exclusive = true))
        }
        assertEquals("UI_SLOT_BUSY", busy.code)
        assertEquals(listOf("plugin.one"), registry.snapshot(spec).map { it.ownerId })
        first.close()
        val second = registry.install("plugin.two", contribution(id = "slot.overlay", slotId = spec, exclusive = true))
        assertEquals(listOf("plugin.two"), registry.snapshot(spec).map { it.ownerId })
        registry.removeOwner("plugin.two")
        assertEquals(0, registry.snapshot(spec).size)
        second.close()
        val third = registry.install("plugin.three", contribution(id = "slot.overlay", slotId = spec, exclusive = true))
        assertEquals(listOf("plugin.three"), registry.snapshot(spec).map { it.ownerId })
        third.close()
    }

    @Test
    fun replacingSameContributionDoesNotLeakSlots() {
        val registry = EtaUiSlotRegistry()
        val first = registry.install("plugin.one", contribution(id = "slot.plan", priority = 1))
        val second = registry.install("plugin.one", contribution(id = "slot.plan", priority = 2))
        val snapshot = registry.snapshot(EtaUiSlots.CHAT_TOP.id)
        assertEquals(1, snapshot.size)
        assertEquals(2, snapshot.single().contribution.priority)
        first.close()
        assertEquals(1, registry.snapshot(EtaUiSlots.CHAT_TOP.id).size)
        second.close()
        assertEquals(0, registry.snapshot(EtaUiSlots.CHAT_TOP.id).size)
    }
    @Test
    fun composerTrailingSlotIsExclusiveAndRegistered() {
        assertTrue(EtaUiSlots.CHAT_COMPOSER_TRAILING in EtaUiSlots.all)
        val registry = EtaUiSlotRegistry()
        val slot = EtaUiSlots.CHAT_COMPOSER_TRAILING.id
        assertEquals(
            "UI_SLOT_EXCLUSIVE_REQUIRED",
            code { registry.install("plugin.one", contribution(id = "slot.trailing", slotId = slot, exclusive = false)) },
        )
        val lease = registry.install("plugin.one", contribution(id = "slot.trailing", slotId = slot, exclusive = true))
        assertEquals(listOf("plugin.one"), registry.snapshot(slot).map { it.ownerId })
        assertEquals(
            "UI_SLOT_BUSY",
            code { registry.install("plugin.two", contribution(id = "slot.trailing", slotId = slot, exclusive = true)) },
        )
        lease.close()
        assertEquals(0, registry.snapshot(slot).size)
    }

}