package io.github.mam15mon.dsh.core.trigger

import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.model.RuleAction
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Step
import io.github.mam15mon.dsh.core.model.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RuleSortingTest {
    private data class Item(
        val id: Long,
        val name: String,
        val enabled: Boolean,
        val pinned: Boolean = false,
        val manual: Boolean = false,
        val sortOrder: Int? = null,
        val lastFired: Long? = null,
        val createdAt: Long = id * 100L,
    )

    private fun sort(list: List<Item>, mode: RuleSortMode): List<Long> = sortRuleItems(
        items = list,
        mode = mode,
        enabledOf = { it.enabled },
        pinnedOf = { it.pinned },
        manualOf = { it.manual },
        sortOrderOf = { it.sortOrder },
        lastFiredOf = { it.lastFired },
        createdAtOf = { it.createdAt },
        nameOf = { it.name },
        idOf = { it.id },
    ).map { it.id }

    @Test fun allocatesSmallestFreePositiveIdAndRespectsHistory() {
        assertEquals(1L, allocateNextRuleId(emptySet()))
        assertEquals(4L, allocateNextRuleId(setOf(1L, 2L, 3L)))
        assertEquals(2L, allocateNextRuleId(setOf(1L, 3L, 4L)))
        // Even if rule #1 was deleted, an uncleaned session referencing #1 blocks reuse until cleaned.
        assertEquals(3L, allocateNextRuleId(setOf(1L, 2L, 5L)))
    }

    @Test fun sortsPinnedActiveDisabledAndAllModesConsistently() {
        val items = listOf(
            Item(1, "Zebra disabled", enabled = false, lastFired = 900L, sortOrder = 0),
            Item(2, "Alpha active", enabled = true, lastFired = 100L, sortOrder = 2),
            Item(3, "Pinned rule", enabled = true, pinned = true, lastFired = 50L, sortOrder = 3),
            Item(4, "Manual shortcut", enabled = false, manual = true, lastFired = 500L, sortOrder = 1),
        )

        // Smart: pinned first, then active (enabled/manual) over disabled; among active sorted by sortOrder.
        assertEquals(listOf(3L, 4L, 2L, 1L), sort(items, RuleSortMode.Smart))

        // Recent: pinned first, active over disabled, highest lastFired first.
        assertEquals(listOf(3L, 4L, 2L, 1L), sort(items, RuleSortMode.Recent))

        // Name: pinned first, active over disabled, alphabetical.
        assertEquals(listOf(3L, 2L, 4L, 1L), sort(items, RuleSortMode.Name))

        // Manual: pinned first, then explicit sortOrder ascending (even disabled stays in manual position).
        assertEquals(listOf(3L, 1L, 4L, 2L), sort(items, RuleSortMode.Manual))
    }

    @Test fun ruleSpecPinnedAndSortOrderRemainBackwardsCompatible() {
        val oldJson = """{"name":"Old","trigger":{"type":"manual"},"action":{"type":"steps","steps":[{"tool":"sound_mode"}]}}"""
        val decoded = RpcJson.decodeFromString(RuleSpec.serializer(), oldJson)
        assertFalse(decoded.pinned)
        assertNull(decoded.sortOrder)

        val updated = decoded.copy(pinned = true, sortOrder = 2)
        val roundTrip = RpcJson.decodeFromString(
            RuleSpec.serializer(),
            RpcJson.encodeToString(RuleSpec.serializer(), updated),
        )
        assertEquals(true, roundTrip.pinned)
        assertEquals(2, roundTrip.sortOrder)
        assertEquals(RuleAction.Steps(listOf(Step("sound_mode"))), roundTrip.action)
        assertEquals(Trigger.Manual, roundTrip.trigger)
    }
}
