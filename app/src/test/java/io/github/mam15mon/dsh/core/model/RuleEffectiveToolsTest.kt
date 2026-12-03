package io.github.mam15mon.dsh.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class RuleEffectiveToolsTest {
    private fun rule(tools: List<String>) = RuleSpec(
        name = "test",
        trigger = Trigger.Manual,
        action = RuleAction.Agent("test"),
        allowedTools = tools,
    )

    @Test fun `app and screen tools include knowledge tools without duplicates`() {
        for (tool in listOf("app_launch", "screen_read")) {
            val expected = listOf(tool, "app_guide", "app_note")
            assertEquals(expected, rule(listOf(tool)).effectiveAllowedTools())
            assertEquals(expected, rule(listOf(tool, "app_guide", "app_note", "app_guide")).effectiveAllowedTools())
        }
    }

    @Test fun `unrelated and empty tools remain unchanged`() {
        for (tools in listOf(listOf("volume_set", "device_status"), emptyList())) {
            assertEquals(tools, rule(tools).effectiveAllowedTools())
        }
    }
}
