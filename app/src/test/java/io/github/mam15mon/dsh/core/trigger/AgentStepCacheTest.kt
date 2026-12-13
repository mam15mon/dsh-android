package io.github.mam15mon.dsh.core.trigger

import io.github.mam15mon.dsh.core.capability.ActionOutcome
import io.github.mam15mon.dsh.core.capability.ToolResult
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Step
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class AgentStepCacheTest {
    private val sid = "auto_1_test"
    private val empty = buildJsonObject { }
    private val effective = ToolResult.text("Tapped [打卡]").withOutcome(ActionOutcome.Effective)

    @Test fun recordsLabelAndRoundTrips() {
        val r = Recorder()
        r.observe(sid, "screen_read", empty, ToolResult.text("screen"))
        r.observe(sid, "screen_tap", empty, effective)
        val steps = r.finish(sid, true, true)!!
        assertEquals(listOf(Step("screen_wait", buildJsonObject { put("text", "打卡"); put("timeoutSeconds", 8) }), Step("screen_tap", buildJsonObject { put("text", "打卡") })), steps)
        val serializer = ListSerializer(Step.serializer())
        assertEquals(steps, RpcJson.decodeFromString(serializer, RpcJson.encodeToString(serializer, steps)))
    }

    @Test fun recordsCoordinatesAndOnlyEffectiveTaps() {
        val r = Recorder()
        val args = buildJsonObject { put("x", 12); put("y", -3); put("kind", "long") }
        r.observe(sid, "screen_tap", args, ToolResult.text("Tapped").withOutcome(ActionOutcome.NoEffect))
        r.observe(sid, "screen_tap", args, ToolResult.text("Tapped").withOutcome(ActionOutcome.Effective))
        assertEquals(listOf(Step("wait", buildJsonObject { put("seconds", 1.0) }), Step("screen_tap", args)), r.finish(sid, true, true))
    }

    @Test fun rejectsTaintedFailedDisabledAndNonRuleSessions() {
        for (tool in listOf("shell_exec", "sms_send")) {
            val r = Recorder()
            r.observe(sid, "screen_tap", empty, effective)
            r.observe(sid, tool, empty, ToolResult.text("ok"))
            assertNull(r.finish(sid, true, true))
        }
        for (code in listOf("loop_guard", "user_took_over")) {
            val r = Recorder()
            r.observe(sid, "screen_tap", empty, effective)
            r.observe(sid, "screen_read", empty, ToolResult.error(code, "stop"))
            assertNull(r.finish(sid, true, true))
        }
        for ((ok, enabled) in listOf(false to true, true to false)) {
            val r = Recorder()
            r.observe(sid, "screen_tap", empty, effective)
            assertNull(r.finish(sid, ok, enabled))
        }
        val r = Recorder()
        r.observe("chat", "screen_tap", empty, effective)
        assertNull(r.finish("chat", true, true))
    }

    @Test fun inputAndUnverifiedExpectationsInvalidateTheWholeRecording() {
        val args = buildJsonObject {
            put("text", "打卡")
            put("screen", "agent")
            put("expect", buildJsonObject { put("text", "成功") })
        }
        for (expected in listOf("false", "null", "true")) {
            val r = Recorder()
            r.observe(sid, "screen_tap", empty, effective)
            val result = ToolResult.text("""{"expected_result":$expected}""" + "\nTapped [打卡]").withOutcome(ActionOutcome.Effective)
            r.observe(sid, "screen_tap", args, result)
            val steps = r.finish(sid, true, true)
            if (expected == "true") assertEquals(args, steps!!.last().args) else assertNull(steps)
        }
        val r = Recorder()
        r.observe(sid, "screen_tap", empty, effective)
        r.observe(sid, "screen_type", buildJsonObject { put("text", "120"); put("node", "e2") }, ToolResult.text("Input sent"))
        assertNull(r.finish(sid, true, true))
    }

    @Test fun oldRuleDefaultsToDisabled() {
        val spec = RpcJson.decodeFromString(RuleSpec.serializer(), """{"name":"n","trigger":{"type":"time","everyMinutes":30},"action":{"type":"agent","prompt":"p"}}""")
        assertFalse(spec.replaySteps)
    }
}
