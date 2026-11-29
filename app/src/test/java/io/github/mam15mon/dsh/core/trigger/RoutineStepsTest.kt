package io.github.mam15mon.dsh.core.trigger

import io.github.mam15mon.dsh.core.model.Step
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineStepsTest {
    @Test fun rendersPlaceholdersWithoutDisturbingTypedFields() {
        val raw = buildJsonObject {
            put("title", "来电：{{event.number}}")
            put("text", "规则 {{rule.name}} · 电量 {{battery}}% · {{missing}}")
            put("seconds", 3)
            put("enabled", true)
        }
        val rendered = StepTemplates.renderArgs(
            raw,
            mapOf(
                "event.number" to "13800138000",
                "rule.name" to "来电播报",
                "battery" to "82",
            ),
        )
        assertEquals("来电：13800138000", rendered["title"]?.jsonPrimitive?.content)
        assertEquals("规则 来电播报 · 电量 82% · ", rendered["text"]?.jsonPrimitive?.content)
        assertEquals(3, rendered["seconds"]?.jsonPrimitive?.intOrNull)
        assertEquals(true, rendered["enabled"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test fun stateStorePreservesFirstSnapshotAcrossRampSteps() {
        val store = RoutineStateStore(prefs = null)
        assertFalse(store.isRuleActive(10L))
        store.markRuleActive(10L, true)
        assertTrue(store.isRuleActive(10L))

        store.recordOriginalIfAbsent(10L, "volume:ring", StateSnapshot("volume", stream = "ring", level = 7))
        // Subsequent crescendo steps attempt to overwrite the same slot — first capture wins.
        store.recordOriginalIfAbsent(10L, "volume:ring", StateSnapshot("volume", stream = "ring", level = 2))
        store.recordOriginalIfAbsent(10L, "volume:ring", StateSnapshot("volume", stream = "ring", level = 12))
        store.recordOriginalIfAbsent(10L, "sound_mode", StateSnapshot("sound_mode", strValue = "normal"))

        val consumed = store.consumeRuleSnapshots(10L)
        assertEquals(2, consumed.size)
        assertEquals(7, consumed["volume:ring"]?.level)
        assertEquals("normal", consumed["sound_mode"]?.strValue)
        assertTrue(store.consumeRuleSnapshots(10L).isEmpty())

        store.saveNamed("game_audio", StateSnapshot("volume", stream = "music", level = 5))
        assertEquals(5, store.loadNamed("game_audio")?.level)
        assertNull(store.loadNamed("unknown"))

        store.clearRule(10L)
        assertFalse(store.isRuleActive(10L))
        assertEquals("wait", Step("wait", buildJsonObject { put("seconds", 1) }).tool)
    }
}
