package io.github.mam15mon.dsh.core.trigger

import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.model.Condition
import io.github.mam15mon.dsh.core.model.RuleAction
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Step
import io.github.mam15mon.dsh.core.model.Trigger
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RuleValidationTest {
    private val tools = setOf("sound_mode", "media_control")
    private fun steps(vararg t: String) = RuleAction.Steps(t.map { Step(it) })

    @Test fun normalizesLenientTimesAndAddsStepTools() {
        val spec = validateRule(RuleSpec("m", Trigger.Time(at = "7:30", days = listOf(1, 5)),
            listOf(Condition.TimeRange("9:00", "18:05")), steps("sound_mode")), tools)
        assertEquals("07:30", (spec.trigger as Trigger.Time).at)
        assertEquals(Condition.TimeRange("09:00", "18:05"), spec.conditions[0])
        assertEquals(listOf("sound_mode"), spec.allowedTools)
    }

    @Test fun rejectsBadSpecsWithEveryProblem() {
        try {
            validateRule(RuleSpec("", Trigger.Time(at = "24:00", days = listOf(0, 8)), listOf(Condition.TimeRange("7点", "9:00")), steps("nope")), tools)
            fail("expected RuleSpecException")
        } catch (e: RuleSpecException) {
            val all = e.problems.joinToString("\n")
            listOf("name", "trigger.at", "days", "time_range.from", "nope").forEach { assertTrue("missing '$it' in $all", it in all) }
        }
    }

    @Test fun rejectsScreenEventAndShortIntervals() {
        listOf(
            RuleSpec("a", Trigger.Screen("unlocked"), action = RuleAction.Agent("x")),
            RuleSpec("b", Trigger.Time(everyMinutes = 0), action = RuleAction.Agent("x")),
            RuleSpec("d", Trigger.Screen("on"), action = RuleAction.Agent("x"), cooldownSeconds = -1),
            RuleSpec("e", Trigger.Screen("on"), action = RuleAction.Agent("x"), dailyLimit = -1),
            RuleSpec("c", Trigger.Time(), action = RuleAction.Agent("x")),
        ).forEach { s -> try { validateRule(s, tools); fail("accepted ${s.name}") } catch (_: RuleSpecException) {} }
    }

    @Test fun limitsDefaultToTheOldFixedValues() {
        val old = RpcJson.decodeFromString(RuleSpec.serializer(),
            """{"name":"n","trigger":{"type":"time","everyMinutes":30},"action":{"type":"agent","prompt":"p"}}""")
        assertEquals(60, old.cooldownSeconds)
        assertEquals(50, old.dailyLimit)
        val fast = validateRule(RuleSpec("bot", Trigger.Notification("com.tencent.mobileqq"), action = RuleAction.Agent("reply"), cooldownSeconds = 1, dailyLimit = 0), tools)
        assertEquals(1, fast.cooldownSeconds)
        assertEquals(0, fast.dailyLimit)
        validateRule(RuleSpec("poll", Trigger.Time(everyMinutes = 1), action = RuleAction.Agent("x")), tools)
    }

    @Test fun parserNeverThrows() {
        assertNull(RuleTime.parse("7点"))
        assertNull(RuleTime.parse("24:00"))
        assertEquals("23:59", RuleTime.parse("23:59")?.let(RuleTime::format))
        assertEquals("08:05", RuleTime.parse("8：05")?.let(RuleTime::format))
    }

    @Test fun adbShellAndPhoneShAreNeverDirectSteps() {
        for (tool in listOf("adb_shell", "phone_sh")) {
            val withTool = tools + tool
            try {
                validateRule(RuleSpec("x", Trigger.Time(at = "07:00"), emptyList(), steps(tool)), withTool)
                fail("accepted $tool as a step")
            } catch (e: RuleSpecException) {
                assertTrue(e.problems.toString(), e.problems.any { "$tool cannot be a direct step" in it })
            }
            // As a tool an agent action may use, it is fine (the engine checks each command).
            val agent = validateRule(RuleSpec("y", Trigger.Time(at = "07:00"), emptyList(), RuleAction.Agent("check battery"), listOf(tool)), withTool)
            assertEquals(listOf(tool), agent.allowedTools)
        }
    }

    @Test fun validatesManualCooldownModelAndWorkspace() {
        val spec = validateRule(
            RuleSpec(
                name = "Check repo",
                trigger = Trigger.Manual,
                action = RuleAction.Agent("git status"),
                cooldownSeconds = 0,
                notifyOnSuccess = false,
                modelProvider = " ",
                modelId = " deepseek-flash ",
                workspace = " /sdcard/proj/ ",
            ),
            tools,
        )
        assertEquals("", spec.modelProvider)
        assertEquals("deepseek-flash", spec.modelId)
        assertEquals("/sdcard/proj", spec.workspace)

        listOf(
            spec.copy(cooldownSeconds = -1),
            spec.copy(cooldownSeconds = 86_401),
            spec.copy(workspace = "relative/path"),
        ).forEach { bad ->
            try {
                validateRule(bad, tools)
                fail("accepted invalid spec $bad")
            } catch (_: RuleSpecException) {}
        }
    }

    @Test fun validatesExtraTriggersNewConditionsAndMaxLimit() {
        val spec = validateRule(
            RuleSpec(
                name = "Morning or evening",
                trigger = Trigger.Time(at = "8:30"),
                extraTriggers = listOf(
                    Trigger.Time(at = "18:05"),
                    Trigger.Notification(packageName = " ", keyword = " vip ", excludeKeyword = " ad "),
                ),
                conditions = listOf(
                    Condition.Wifi(connected = true, ssid = " Home "),
                    Condition.Screen("unlocked"),
                    Condition.Bluetooth(false),
                ),
                action = RuleAction.Agent("report"),
            ),
            tools,
        )
        assertEquals("08:30", (spec.trigger as Trigger.Time).at)
        assertEquals("18:05", (spec.extraTriggers[0] as Trigger.Time).at)
        assertEquals(Trigger.Notification(null, "vip", "ad"), spec.extraTriggers[1])
        assertEquals(Condition.Wifi(true, "Home"), spec.conditions[0])

        val tooMany = spec.copy(extraTriggers = List(MAX_RULE_TRIGGERS) { Trigger.Manual })
        val badScreen = spec.copy(conditions = listOf(Condition.Screen("sleep")))
        val badCall = spec.copy(trigger = Trigger.Call("unknown"))
        val badBattHigh = spec.copy(trigger = Trigger.BatteryHigh(1))
        val badNet = spec.copy(trigger = Trigger.Network("5g"))
        val badSound = spec.copy(conditions = listOf(Condition.SoundMode("loud")))
        val badFg = spec.copy(conditions = listOf(Condition.ForegroundApp("  ")))
        listOf(tooMany, badScreen, badCall, badBattHigh, badNet, badSound, badFg).forEach { bad ->
            try {
                validateRule(bad, tools)
                fail("accepted invalid multi-trigger/condition $bad")
            } catch (_: RuleSpecException) {}
        }

        val rich = validateRule(
            RuleSpec(
                name = "Rich triggers",
                trigger = Trigger.Call("missed", " 10086 "),
                extraTriggers = listOf(
                    Trigger.Sms(" Bank ", " OTP ", " promo "),
                    Trigger.AppClosed(" com.video "),
                    Trigger.BatteryHigh(85),
                    Trigger.Network("offline"),
                    Trigger.AirplaneMode(false),
                    Trigger.Boot,
                ),
                conditions = listOf(
                    Condition.InCall(false),
                    Condition.ForegroundApp(" com.chat ", invert = true),
                    Condition.Network("cellular"),
                    Condition.SoundMode("dnd"),
                    Condition.Headset(true),
                ),
                action = RuleAction.Agent("summarize"),
            ),
            tools,
        )
        assertEquals("10086", (rich.trigger as Trigger.Call).number)
        assertEquals(Trigger.Sms("Bank", "OTP", "promo"), rich.extraTriggers[0])
        assertEquals("com.video", (rich.extraTriggers[1] as Trigger.AppClosed).packageName)
        assertEquals("com.chat", (rich.conditions[1] as Condition.ForegroundApp).packageName)
    }

    @Test fun validatesBuiltinStepsVolumeDeltaTimeEndAtAndRevertOnEnd() {
        val crescendo = validateRule(
            RuleSpec(
                name = "Call crescendo + window",
                trigger = Trigger.Call("ringing"),
                extraTriggers = listOf(Trigger.Time(at = "23:00", endAt = "7:00", days = listOf(1, 5))),
                action = RuleAction.Steps(
                    listOf(
                        Step("volume_set", buildJsonObject { put("stream", "ring"); put("percent", 20) }),
                        Step("wait", buildJsonObject { put("seconds", 3.0) }),
                        Step("volume_set", buildJsonObject { put("stream", "ring"); put("delta", 35) }),
                        Step("stop_if", buildJsonObject { put("condition", RpcJson.encodeToJsonElement(Condition.serializer(), Condition.InCall(false))) }),
                        Step("notify", buildJsonObject { put("title", "Ring"); put("text", "{{event.number}}") }),
                        Step("speak", buildJsonObject { put("text", "Call from {{event.number}}") }),
                        Step("vibrate", buildJsonObject { put("ms", 200); put("repeat", 2) }),
                        Step("state_save", buildJsonObject { put("key", "pre"); put("kind", "volume"); put("stream", "ring") }),
                        Step("system_toggle", buildJsonObject { put("feature", "screen_timeout"); put("seconds", 30) }),
                    ),
                ),
                revertOnEnd = true,
                endSteps = listOf(
                    Step("cancel_rule", buildJsonObject { put("ruleName", "Other") }),
                    Step("rule_toggle", buildJsonObject { put("ruleName", "Night"); put("enabled", false) }),
                    Step("state_restore", buildJsonObject { put("key", "pre") }),
                ),
            ),
            tools + "volume_set",
        )
        assertEquals("07:00", (crescendo.extraTriggers[0] as Trigger.Time).endAt)
        assertEquals(listOf("volume_set"), crescendo.allowedTools)
        assertTrue(crescendo.revertOnEnd)
        assertEquals(3, crescendo.endSteps.size)

        listOf(
            crescendo.copy(extraTriggers = listOf(Trigger.Time(everyMinutes = 30, endAt = "07:00"))),
            crescendo.copy(extraTriggers = listOf(Trigger.Time(at = "07:00", endAt = "07:00"))),
            crescendo.copy(action = RuleAction.Steps(listOf(Step("wait", buildJsonObject { put("seconds", 0.05) })))),
            crescendo.copy(action = RuleAction.Steps(listOf(Step("system_toggle", buildJsonObject { put("feature", "unknown"); put("on", true) })))),
            crescendo.copy(action = RuleAction.Steps(listOf(Step("volume_set", buildJsonObject { put("stream", "ring") })))),
        ).forEach { bad ->
            try {
                validateRule(bad, tools + "volume_set")
                fail("accepted invalid routine step/endAt $bad")
            } catch (_: RuleSpecException) {}
        }
    }
}
