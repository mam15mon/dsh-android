package io.github.mam15mon.dsh.core.capability.tools

import io.github.mam15mon.dsh.core.capability.CallContext
import io.github.mam15mon.dsh.core.capability.InvalidArgsException
import io.github.mam15mon.dsh.core.capability.Tool
import io.github.mam15mon.dsh.core.capability.ToolResult
import io.github.mam15mon.dsh.core.capability.ToolSet
import io.github.mam15mon.dsh.core.capability.bool
import io.github.mam15mon.dsh.core.capability.long
import io.github.mam15mon.dsh.core.data.RuleDao
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.engine.EngineCalls
import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.ToolGroup
import io.github.mam15mon.dsh.core.session.SessionStore
import io.github.mam15mon.dsh.core.trigger.RuleSpecException
import io.github.mam15mon.dsh.core.trigger.TriggerHub
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

internal suspend fun confirmRule(
    call: CallContext, tool: String, spec: RuleSpec,
    confirmAutomation: suspend (String, String, String, RuleSpec) -> Boolean,
): Boolean {
    val allowed = call.waitFor("approve $tool") { confirmAutomation(call.sessionId, call.callId, tool, spec) }
    if (allowed) EngineCalls.ensureCallActive()
    return allowed
}

@Singleton
class RuleTools @Inject constructor(
    private val rules: RuleDao,
    private val hub: Provider<TriggerHub>,
    private val sessions: Provider<SessionStore>,
) : ToolSet {
    private fun parse(el: kotlinx.serialization.json.JsonElement?): RuleSpec {
        el ?: throw InvalidArgsException("missing 'rule' (a RuleSpec object)")
        val spec = runCatching { RpcJson.decodeFromJsonElement(RuleSpec.serializer(), el) }
            .getOrElse { throw InvalidArgsException("Invalid rule JSON: ${it.message?.lineSequence()?.firstOrNull()}. Expected the RuleSpec format from rule_create.") }
        return try { hub.get().validate(spec) } catch (e: RuleSpecException) {
            throw InvalidArgsException("Invalid rule (nothing was saved): " + e.problems.joinToString("; "))
        }
    }

    private fun notes(spec: RuleSpec): String {
        val h = hub.get()
        val missing = h.missingPrerequisites(spec)
        val caveats = h.caveats(spec)
        return buildString {
            if (missing.isNotEmpty()) append("\nWARNING: it cannot fire until DSH has: ${missing.joinToString()}. Ask the user to grant it (DSH → Settings → Permissions).")
            caveats.forEach { append("\nNote: $it.") }
        }
    }

    override val tools = listOf(
        object : Tool("rule_create", ToolGroup.Rules, Risk.write, false, RULE_DOC, {
            obj("rule", "RuleSpec JSON as documented", required = true)
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                if (call.unattended) throw InvalidArgsException("Automations cannot create automations")
                val spec = parse(args["rule"])
                if (!confirmRule(call, name, spec, sessions.get()::confirmAutomation))
                    return ToolResult.error("not_authorized", "The user did not approve saving this automation.")
                val id = hub.get().create(spec)
                return ToolResult.text("Automation #$id \"${spec.name}\" created and enabled. Allowed tools: ${spec.allowedTools}" + notes(spec))
            }
        },
        object : Tool("rule_list", ToolGroup.Rules, Risk.read, false, "List automation IDs, names and enabled status.", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext) = ToolResult.text(JsonArray(rules.all().map { rule ->
                val spec = hub.get().decode(rule)
                buildJsonObject {
                    put("id", rule.id)
                    put("enabled", rule.enabled)
                    put("name", JsonPrimitive(spec?.name))
                }
            }).toString())
        },
        object : Tool("rule_get", ToolGroup.Rules, Risk.dangerous, false, "Read one automation's private configuration with user approval.", {
            int("id", "Automation id", required = true)
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                if (call.unattended || !call.viaEngine) return ToolResult.error("not_authorized", "Rule details require approval in an interactive conversation.")
                val id = args.long("id") ?: throw InvalidArgsException("missing 'id'")
                val rule = rules.get(id) ?: throw InvalidArgsException("No automation #$id")
                return ToolResult.text(rule.specJson)
            }
        },
        object : Tool("rule_check", ToolGroup.Rules, Risk.read, false, "Check one automation's current conditions without exposing values or firing it. Triggers require an event.", {
            int("id", "Automation id", required = true)
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val id = args.long("id") ?: throw InvalidArgsException("missing 'id'")
                val rule = rules.get(id) ?: throw InvalidArgsException("No automation #$id")
                val h = hub.get()
                val spec = h.decode(rule) ?: throw InvalidArgsException("Invalid automation #$id")
                val geofences = h.checkGeofences(spec)
                return ToolResult.text(buildJsonObject {
                    put("id", id)
                    put("enabled", rule.enabled)
                    put("conditions", JsonArray(h.checkConditions(spec)))
                    put("triggers", "event_required")
                    if (geofences.isNotEmpty()) put("geofences", JsonArray(geofences))
                }.toString())
            }
        },
        object : Tool("rule_update", ToolGroup.Rules, Risk.write, false, "Enable/disable an automation, or replace its whole spec (same RuleSpec format as rule_create).", {
            int("id", "Automation id", required = true); bool("enabled", "On/off"); obj("rule", "New RuleSpec (optional)")
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                if (call.unattended) throw InvalidArgsException("Automations cannot change automations")
                val id = args.long("id") ?: throw InvalidArgsException("missing 'id'")
                val spec = args["rule"]?.let(::parse)
                val existing = rules.get(id) ?: throw InvalidArgsException("No automation #$id")
                val confirmed = spec ?: hub.get().decode(existing) ?: throw InvalidArgsException("Invalid automation #$id")
                if (!confirmRule(call, name, confirmed, sessions.get()::confirmAutomation))
                    return ToolResult.error("not_authorized", "The user did not approve updating this automation.")
                val saved = hub.get().update(existing, spec, args.bool("enabled"))
                    ?: throw InvalidArgsException("Automation #$id changed while awaiting approval. Read it again before updating.")
                return ToolResult.text("Updated #$id" + (if (spec != null) ". Allowed tools: ${saved.allowedTools}" + notes(saved) else ""))
            }
        },
        object : Tool("rule_delete", ToolGroup.Rules, Risk.write, false, "Delete an automation.", {
            int("id", "Automation id", required = true)
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                if (call.unattended) throw InvalidArgsException("Automations cannot delete automations")
                val id = args.long("id") ?: throw InvalidArgsException("missing 'id'")
                rules.get(id) ?: throw InvalidArgsException("No automation #$id")
                hub.get().delete(id)
                return ToolResult.text("Deleted")
            }
        },
    )

    private companion object {
        val RULE_DOC = """
Create an automation (approval needed).
RuleSpec: {"name":str,"trigger":T,"extraTriggers":[T..OR],"conditions":[C..AND],"action":A,"revertOnEnd":bool,"endSteps":[S..],"allowedTools":[tools],"cooldownSeconds":60,"dailyLimit":50,"notifyOnSuccess":true}
T ("type":): manual|boot|time(at="HH:mm",endAt?,days=[1..7],everyMinutes>=1,onceAtEpochMs)|wifi(connected,ssid?)|bluetooth(connected,deviceName?)|network(type="wifi|cellular|offline")|power(connected)|battery_low|battery_high(percent)|headset(plugged)|airplane_mode(enabled)|screen(event="on|off|unlock")|app_opened|app_closed(packageName)|geofence(lat,lng,radiusM=200,enter)|notification(packageName?,keyword?,excludeKeyword?)|call(event="ringing|answered|ended|missed",number?)|sms(sender?,keyword?,excludeKeyword?)
C ("type":): time_range(from="HH:mm",to="HH:mm")|days(days)|battery(min?,max?)|charging(charging)|wifi(connected,ssid?)|screen(state="on|off|unlocked|locked")|bluetooth(connected)|in_call(inCall)|foreground_app(packageName,invert?)|network(type="wifi|cellular|offline")|sound_mode(mode="normal|vibrate|silent|dnd")|headset(plugged)
A: {"type":"steps","steps":[S..]} (0 tokens) | {"type":"agent","prompt":"task"}
S: {"tool":name,"args":{..}}. Extra steps: wait(seconds),notify(title?,text?),speak(text),vibrate(ms?,repeat?),state_save(key,kind="volume|sound_mode|dnd|brightness",stream?),state_restore(key),cancel_rule(ruleId|ruleName),rule_toggle(ruleId|ruleName,enabled),stop_if(condition:C),system_toggle(feature="auto_rotate|screen_timeout|dark_mode|power_save|nfc",on|seconds). volume_set accepts percent|delta. Text vars: {{event.number|sender|text|app|summary}},{{time}},{{battery}},{{rule.name}}.""".trim()
    }
}
