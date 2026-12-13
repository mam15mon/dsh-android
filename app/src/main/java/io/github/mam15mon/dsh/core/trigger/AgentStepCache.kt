package io.github.mam15mon.dsh.core.trigger

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.core.capability.ActionOutcome
import io.github.mam15mon.dsh.core.capability.Content
import io.github.mam15mon.dsh.core.capability.ToolResult
import io.github.mam15mon.dsh.core.capability.confirmedExpectation
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.model.Step
import io.github.mam15mon.dsh.core.model.ruleIdOfSession
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

@Singleton
class AgentStepCache @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("dsh_agent_step_cache", Context.MODE_PRIVATE)
    private val recorder = Recorder()
    private val serializer = ListSerializer(Step.serializer())

    fun observe(sessionId: String, tool: String, args: JsonObject, result: ToolResult) = recorder.observe(sessionId, tool, args, result)
    fun finish(sessionId: String, ok: Boolean, ruleId: Long, enabled: Boolean) {
        recorder.finish(sessionId, ok, enabled)?.let { prefs.edit().putString(ruleId.toString(), RpcJson.encodeToString(serializer, it)).apply() }
    }
    fun get(ruleId: Long): List<Step>? = prefs.getString(ruleId.toString(), null)?.let {
        RpcJson.decodeFromString(serializer, it).takeUnless { steps -> steps.any { step -> step.tool == "screen_type" } }
    }
    fun count(ruleId: Long): Int = get(ruleId)?.size ?: 0
    fun clear(ruleId: Long) { prefs.edit().remove(ruleId.toString()).apply() }
}

internal class Recorder {
    private class Recording(val steps: MutableList<Step> = mutableListOf(), var tainted: Boolean = false)
    private val recordings = mutableMapOf<String, Recording>()
    private val readOnly = setOf("screen_read", "screen_capture", "screen_wait", "app_guide", "app_note", "app_list", "app_info", "device_info", "device_status", "battery_info", "setting_get", "file_search", "file_list", "file_read", "file_stat", "rule_list", "rule_check", "phone_watch", "browser_read", "browser_screenshot")
    private val actions = setOf("app_launch", "app_open_link", "screen_tap", "screen_key", "screen_swipe")
    private val tapped = Regex("Tapped(?: at -?\\d+,-?\\d+)? \\[([^\\]\\n]+)]")

    @Synchronized
    fun observe(sessionId: String, tool: String, args: JsonObject, result: ToolResult) {
        if (ruleIdOfSession(sessionId) == null) return
        val recording = recordings.getOrPut(sessionId) { Recording() }
        if (result.errorCode in setOf("loop_guard", "user_took_over")) recording.tainted = true
        if (tool in readOnly) return
        // Input focus and transient node ids cannot be reconstructed in a later rule run.
        if (tool !in actions || "expect" in args && (!result.ok ||
                (result.content.firstOrNull() as? Content.Text)?.text?.confirmedExpectation() != true)) {
            recording.tainted = true
            return
        }
        if (!result.ok) return
        fun selected(vararg keys: String): JsonObject = JsonObject(keys.mapNotNull { key -> args[key]?.let { key to it } }.toMap())
        when (tool) {
            "app_launch", "app_open_link" -> {
                val optional = if (tool == "app_launch") "activity" else "package"
                val required = if (tool == "app_launch") "package" else "url"
                val values = selected(required).toMutableMap()
                (args[optional] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { values[optional] = args.getValue(optional) }
                recording.steps.add(Step(tool, JsonObject(values)))
            }
            "screen_tap" -> {
                if (result.outcome != ActionOutcome.Effective) return
                val label = (args["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.length in 1..30 }
                    ?: result.content.filterIsInstance<Content.Text>().firstNotNullOfOrNull { tapped.find(it.text)?.groupValues?.get(1)?.takeIf { label -> label.length in 1..30 } }
                if (label != null) {
                    recording.steps.add(Step("screen_wait", buildJsonObject {
                        put("text", label); put("timeoutSeconds", 8)
                        args["screen"]?.let { put("screen", it) }
                    }))
                    recording.steps.add(Step(tool, JsonObject(selected("kind", "screen", "expect") + ("text" to JsonPrimitive(label)))))
                } else if (args["x"] != null && args["y"] != null) {
                    recording.steps.add(Step("wait", buildJsonObject { put("seconds", 1.0) }))
                    recording.steps.add(Step(tool, selected("x", "y", "kind", "screen", "expect")))
                } else recording.tainted = true
            }
            "screen_key" -> recording.steps.add(Step(tool, selected("key", "screen", "expect")))
            "screen_swipe" -> recording.steps.add(Step(tool, args))
        }
    }

    @Synchronized
    fun finish(sessionId: String, ok: Boolean, enabled: Boolean): List<Step>? {
        val recording = recordings.remove(sessionId) ?: return null
        return recording.steps.toList().takeIf { enabled && ok && !recording.tainted && it.size in 1..20 }
    }
}
