package io.github.mam15mon.dsh.core.capability

import kotlinx.serialization.json.*

internal class BatchStop(val reason: String) : Exception(reason)

internal fun requireBatch(ok: Boolean, reason: String = "invalid_args") {
    if (!ok) throw BatchStop(reason)
}

internal class BatchProgress {
    var total = 0
    var screen: String? = null
    var display: Int? = null
    var pkg: String? = null
    var activity: String? = null
    var focusChanged = false
    var lastSuccessAt: Long? = null
    val verified = mutableListOf<String>()
    var sent: Boolean? = null
    var expected: Boolean? = null

    fun result(reason: String): ToolResult {
        val json = buildJsonObject {
            put("completed", verified.size)
            put("total", total)
            put("stopReason", reason)
            putJsonArray("steps") {
                verified.forEachIndexed { i, status ->
                    addJsonObject {
                        put("index", i)
                        put("status", status)
                        put("action_sent", when (status) {
                            "previously_verified", "verified_after_read" -> null
                            else -> status == "verified"
                        })
                        put("expected_result", true)
                    }
                }
                if (verified.size < total) addJsonObject {
                    put("index", verified.size)
                    put("status", reason)
                    put("action_sent", sent)
                    put("expected_result", expected)
                }
            }
            put("screen", screen)
            put("display_id", display)
            put("package", pkg)
            put("activity", activity)
            if (focusChanged) put("focus_changed", true)
            lastSuccessAt?.let { put("last_success_at", it) }
        }.toString()
        return if (reason == "completed" || reason == "already_satisfied") ToolResult.text(json)
        else ToolResult.error(reason, json)
    }
}

private fun JsonObject.stringField(key: String): String? {
    if (key !in this) return null
    val value = this[key] as? JsonPrimitive
    requireBatch(value != null && value.isString && value.content.isNotBlank() && value.content.length <= 256)
    return value!!.content
}

private fun JsonObject.only(vararg keys: String) = requireBatch(this.keys.all { it in keys })

private fun JsonObject.integer(key: String, range: IntRange): Int {
    val value = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    requireBatch(value != null && value in range)
    return value!!
}

internal data class BatchStep(val action: String, val args: JsonObject, val expect: JsonObject?) {
    val writes get() = action != "screen_read" && action != "screen_wait"
    val quantity get() = action == "screen_type" && "resource_id" in args

    companion object {
        private fun parse(step: JsonObject): BatchStep {
            step.only("action", "args", "expect")
            val action = step.stringField("action") ?: throw BatchStop("invalid_args")
            val args = step["args"] as? JsonObject ?: throw BatchStop("invalid_args")
            val expect = if ("expect" in step) {
                val e = step["expect"] as? JsonObject ?: throw BatchStop("invalid_args")
                e.only("text", "resource_id", "editable")
                e.stringField("text")
                e.stringField("resource_id")
                if ("editable" in e) requireBatch(e["editable"] in listOf(JsonPrimitive(true), JsonPrimitive(false)))
                requireBatch(e.isNotEmpty())
                e
            } else null
            args.stringField("node")?.let { requireBatch(it.matches(Regex("e[1-9][0-9]*"))) }
            when (action) {
                "screen_read" -> args.only()
                "screen_wait" -> {
                    args.only("text", "package", "timeoutMs")
                    val text = args.stringField("text")
                    val pkg = args.stringField("package")
                    requireBatch(text != null || pkg != null || expect != null)
                    if ("timeoutMs" in args) args.integer("timeoutMs", 500..10000)
                }
                "screen_tap" -> {
                    args.only("node", "text", "resource_id")
                    args.stringField("text")
                    args.stringField("resource_id")
                    requireBatch(args.isNotEmpty() && expect != null && ("text" in expect || "resource_id" in expect))
                }
                "screen_type" -> {
                    args.only("node", "text")
                    requireBatch("node" in args && args.stringField("text") != null)
                }
                "screen_scroll" -> {
                    args.only("node", "direction")
                    requireBatch(args.stringField("direction") in listOf("up", "down", "left", "right"))
                }
                else -> throw BatchStop("action_not_allowed")
            }
            val goal = if (action == "screen_type" && expect == null) buildJsonObject {
                put("editable", true)
                put("text", args.getValue("text"))
            } else expect
            return BatchStep(action, args, goal)
        }

        fun plan(name: String, input: JsonObject): List<BatchStep> {
            requireBatch(input.toString().length <= 8000)
            if ("screen" in input) requireBatch(input.stringField("screen") in listOf("agent", "main"))
            input.stringField("operation_id")
            val args = JsonObject(input - "screen" - "operation_id")
            return when (name) {
                "screen_batch" -> {
                    args.only("steps")
                    val steps = args["steps"] as? JsonArray ?: throw BatchStop("invalid_args")
                    requireBatch(steps.size in 1..8)
                    steps.map { parse(it as? JsonObject ?: throw BatchStop("invalid_args")) }
                }
                "screen_repeat" -> {
                    val count = args.integer("count", 1..5)
                    val step = parse(JsonObject(args - "count"))
                    requireBatch(step.action in listOf("screen_scroll", "screen_read", "screen_wait"), "action_not_repeatable")
                    List(count) { step }
                }
                "screen_wait_until", "screen_find_and_tap" -> {
                    val wait = name == "screen_wait_until"
                    if (wait) args.only("expect", "timeoutMs") else args.only("text", "resource_id", "expect")
                    listOf(parse(buildJsonObject {
                        put("action", if (wait) "screen_wait" else "screen_tap")
                        put("args", JsonObject(args - "expect"))
                        put("expect", args["expect"] ?: throw BatchStop("invalid_args"))
                    }))
                }
                "screen_set_quantity" -> {
                    args.only("resource_id", "quantity")
                    val id = args.stringField("resource_id") ?: throw BatchStop("invalid_args")
                    val value = args.integer("quantity", 1..999).toString()
                    listOf(BatchStep("screen_type", buildJsonObject {
                        put("resource_id", id)
                        put("text", value)
                    }, buildJsonObject {
                        put("resource_id", id)
                        put("text", value)
                        put("editable", true)
                    }))
                }
                else -> throw BatchStop("invalid_args")
            }
        }
    }
}
