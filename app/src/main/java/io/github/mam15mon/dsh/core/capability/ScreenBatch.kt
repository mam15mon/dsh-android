package io.github.mam15mon.dsh.core.capability

import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Only hashes and progress are persisted. A torn/invalid journal must never look like a new operation. */
internal fun digest(value: JsonElement): String {
    fun sorted(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.toSortedMap().mapValues { sorted(it.value) })
        is JsonArray -> JsonArray(e.map { sorted(it) })
        else -> e
    }
    return MessageDigest.getInstance("SHA-256").digest(sorted(value).toString().toByteArray()).toHexString()
}

private class Journal(directory: File, session: String, private val key: String) {
    private val file = File(directory, digest(JsonPrimitive(session.substringBefore('/'))))
    private val records: MutableMap<String, JsonElement> = if (Files.notExists(file.toPath())) mutableMapOf() else {
        val json = try { Json.parseToJsonElement(file.readText()).jsonObject }
        catch (_: IllegalArgumentException) { throw BatchStop("journal_error") }
        json.toMutableMap()
    }
    val saved get() = records[key]?.jsonObject

    fun save(value: JsonObject) {
        requireBatch(key in records || records.size < 512, "journal_full")
        records[key] = value
        Files.createDirectories(file.parentFile!!.toPath())
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use {
            it.write(JsonObject(records).toString().toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun unresolved(target: String) = records.values.any { it.jsonObject.str("pending") == target }
}

private fun ToolResult.json(allowFailure: Boolean = false): JsonObject {
    val failure = if (ok) "invalid_result" else errorCode ?: "step_failed"
    if (!ok && !allowFailure) throw BatchStop(failure)
    batchData?.let { return it }
    val first = content.filterIsInstance<Content.Text>().firstOrNull()?.text?.substringBefore('\n')
        ?: throw BatchStop(failure)
    return try { Json.parseToJsonElement(first) as? JsonObject ?: throw BatchStop(failure) }
    catch (_: IllegalArgumentException) { throw BatchStop(failure) }
}

private fun JsonObject.exactTarget(condition: JsonObject) = condition.all { (key, value) ->
    this[key] == value || key == "text" && this["description"] == value ||
        key == "resource_id" && str(key) == condition.str(key)?.substringAfter(":id/")
}

private val userDecision = Regex("支付|付款|授权|允许|确认下单|提交订单|(?:^|[^a-z])(pay|payment|authorize|allow|place order)(?![a-z])", RegexOption.IGNORE_CASE)

// The privileged service can outlive the client process.
private val processId = java.util.UUID.randomUUID().toString()

private class Page(val tree: JsonObject) {
    val nodes = (tree["nodes"] as? JsonArray)?.map { it as? JsonObject ?: throw BatchStop("invalid_tree") }
        ?: throw BatchStop("invalid_tree")
    val pkg = tree.optStr("package") ?: throw BatchStop("unknown_package")
    val context by lazy {
        requireBatch(tree.long("page_version") != null && "focused" in tree, "unknown_page")
        digest(buildJsonArray {
            add(processId)
            add(tree.getValue("page_version"))
            add(tree.getValue("focused"))
            add(pkg)
            add(tree["activity"] ?: JsonNull)
            add(tree["width"] ?: JsonNull)
            add(tree["height"] ?: JsonNull)
        })
    }
    val fingerprint by lazy {
        digest(buildJsonArray {
            add(context)
            add(JsonArray(nodes))
            // OCR line ids are assigned anew on every read. Bind the visible text and position.
            tree["ocr"].asList().forEach { add(JsonObject(it.jsonObject - "node")) }
        })
    }

    // A changed clock, badge or unrelated field is not evidence of a scroll.
    fun movedTo(next: Page, direction: String): Boolean {
        val axis = if (direction == "up" || direction == "down") 1 else 0
        fun anchors(page: Page) = page.nodes.filter { it.optStr("text") != null || it.optStr("description") != null }
            .groupBy { JsonObject(it - "bounds" - "node") }
            .mapValues { (_, group) ->
                val bounds = group.singleOrNull()?.get("bounds") as? JsonArray
                (bounds?.getOrNull(axis) as? JsonPrimitive)?.intOrNull
            }
        val after = anchors(next)
        return anchors(this).any { (key, from) ->
            val to = after[key]
            from != null && to != null && if (direction == "down" || direction == "right") to < from else to > from
        }
    }

    fun unique(filter: JsonObject): JsonObject {
        requireBatch(nodes.size <= 500, "tree_limit")
        val matches = nodes.filter { it.exactTarget(filter) }
        requireBatch(matches.isNotEmpty(), "target_missing")
        val match = matches.singleOrNull() ?: throw BatchStop("ambiguous_target")
        requireBatch(match.bool("sensitive") != true && match.bool("truncated") != true, "invalid_target")
        return match
    }

    fun tapTarget(filter: JsonObject): JsonObject {
        val target = unique(filter)
        val labels = listOfNotNull(target.optStr("text"), target.optStr("description"), target.optStr("resource_id"))
        requireBatch(labels.isNotEmpty() && labels.none(userDecision::containsMatchIn), "user_action_required")
        return target
    }

    fun field(step: BatchStep): JsonObject {
        val field = unique(JsonObject(step.args - "text"))
        requireBatch(field["editable"] == JsonPrimitive(true), "not_editable")
        if (step.quantity) {
            val label = field.str("resource_id").orEmpty().substringAfterLast('/')
                .replace(Regex("([a-z])([A-Z])"), "$1 $2") + " " + field.str("description").orEmpty()
            requireBatch(Regex("(?<![a-z])(quantity|qty|count)(?![a-z])|数量|件数", RegexOption.IGNORE_CASE).containsMatchIn(label) &&
                (field.str("text").isNullOrEmpty() || field.str("text")?.toIntOrNull() != null), "not_quantity")
        }
        return field
    }

    fun matches(expect: JsonObject): Boolean {
        val condition = ScreenCondition(expect)
        val found = nodes.any {
            it.bool("sensitive") != true && it.bool("truncated") != true &&
                condition.node(it.str("text"), it.str("description"), it.str("resource_id"), it.bool("editable"))
        } || tree["ocr"].asList().any { condition.ocr(it.jsonObject.str("text")) }
        requireBatch(found || !condition.textOnly || tree.str("ocr_error") == null, "condition_unknown")
        return found
    }

    fun satisfied(step: BatchStep): Boolean {
        if (step.action == "screen_type" && field(step)["text"] != step.args["text"]) return false
        return step.expect?.let(::matches) == true
    }
}

/** The hub supplies the real gate. Its callback runs after approvals/unlock, immediately before dispatch. */
internal class ScreenBatch(
    private val directory: File,
    private val currentDisplay: (String) -> Int?,
    private val tookOver: (String) -> Boolean,
    private val invokeStep: suspend (String, JsonObject, CallContext, suspend () -> Unit) -> ToolResult,
) : ToolSet {
    private val busy = Mutex()
    private val activeRoots = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun tool(name: String, desc: String, schema: SchemaBuilder.() -> Unit) =
        object : Tool(name, ToolGroup.Screen, if (name == "screen_wait_until") Risk.read else Risk.write, true, desc, {
            schema()
            screen()
            if (name != "screen_wait_until") string("operation_id", "Reuse per operation")
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val p = call.batchProgress ?: BatchProgress()
                // Keep the journal exclusive, but let another root use the screen during a card.
                val root = call.sessionId.substringBefore('/')
                if (!activeRoots.add(root)) return p.result("batch_busy")
                return try {
                    call.executeWithin(minOf(60_000L, call.executionMs)) {
                        busy.lock(p)
                        withContext(Dispatchers.IO) { Run(call, p).execute(name, args) }
                    } ?: p.result("timeout")
                } catch (e: BatchStop) {
                    p.result(e.reason)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    p.result("journal_error")
                } catch (_: Exception) {
                    p.result("batch_failed")
                } finally {
                    if (busy.holdsLock(p)) busy.unlock(p)
                    activeRoots.remove(root)
                }
            }
        }

    override val tools = listOf(
        tool("screen_batch", "1-8 same-screen steps: screen_read, screen_wait, screen_scroll, screen_tap (unique node/text/resource_id + expect), screen_type (node,text; replace). expect: text/editable/resource_id on one node.") {
            raw("steps", buildJsonObject {
                put("type", "array")
                put("items", SchemaBuilder().apply {
                    string("action", "", true)
                    obj("args", "", true)
                    obj("expect", "")
                }.build())
            }, true)
        },
        tool("screen_repeat", "Repeat 1-5 times. Stop if unverified.") {
            string("action", "", true, listOf("screen_scroll", "screen_read", "screen_wait"))
            obj("args", "", true)
            int("count", "", true)
            obj("expect", "text,editable,resource_id")
        },
        tool("screen_wait_until", "Wait for one matching node.") {
            obj("expect", "text,editable,resource_id", true)
            int("timeoutMs", "500-10000")
        },
        tool("screen_find_and_tap", "Tap unique exact match once unless expect holds.") {
            string("text", "")
            string("resource_id", "")
            obj("expect", "text or resource_id, optional editable", true)
        },
        tool("screen_set_quantity", "Replace and verify one quantity. No submit/save.") {
            string("resource_id", "", true)
            int("quantity", "Absolute 1-999", true)
        },
    )

    private inner class Run(val call: CallContext, val p: BatchProgress) {
        private val sid = call.sessionId
        private lateinit var screen: String
        private lateinit var boundCall: CallContext

        private suspend fun checkScreen() {
            currentCoroutineContext().ensureActive()
            requireBatch(!tookOver(sid), "user_took_over")
            if (screen == "agent") requireBatch(currentDisplay(sid) == p.display, "screen_changed")
        }

        private fun bound(obj: JsonObject) {
            requireBatch(obj.str("screen") == screen && obj["display_id"] == JsonPrimitive(p.display), "screen_changed")
        }

        private suspend fun send(action: String, args: JsonObject, before: suspend () -> Unit = {}): ToolResult {
            checkScreen()
            val result = invokeStep(action, JsonObject(args + ("screen" to JsonPrimitive(screen))), boundCall) {
                checkScreen()
                before()
                checkScreen()
            }
            if (action == "screen_read" || action == "screen_wait") checkScreen()
            return result
        }

        private suspend fun read(): Page {
            val tree = send("screen_read", buildJsonObject {
                put("return_mode", "tree")
                put("include_system_ui", false)
                put("max_nodes", 500)
            }).json()
            bound(tree)
            val page = Page(tree)
            p.pkg = page.pkg
            p.activity = tree.str("activity")
            requireBatch(tree.bool("truncated") != true, "incomplete_tree")
            return page
        }

        private suspend fun observe(step: BatchStep): Page {
            if (step.action == "screen_wait") {
                val args = if (step.expect == null) step.args else JsonObject(step.args + ("expect" to step.expect))
                val report = send(step.action, args).json()
                bound(report)
                requireBatch(report["expected_result"] == JsonPrimitive(true), "condition_not_met")
            }
            val page = read()
            step.args.str("package")?.let { requireBatch(it == page.pkg, "condition_not_met") }
            step.args.str("text")?.let { text ->
                requireBatch(page.matches(buildJsonObject { put("text", text) }), "condition_not_met")
            }
            if (step.expect != null) requireBatch(page.satisfied(step), "condition_not_met")
            return page
        }

        suspend fun execute(name: String, input: JsonObject): ToolResult {
            val steps = BatchStep.plan(name, input)
            p.total = steps.size
            requireBatch(sid.isNotBlank(), "session_required")
            val agent = currentDisplay(sid)
            screen = input.str("screen") ?: if (agent == null) "main" else "agent"
            p.screen = screen
            p.display = if (screen == "main") 0 else agent ?: throw BatchStop("agent_display_off")
            checkScreen()
            boundCall = CallContext(sid, call.callId, call.unattended, call.deadlineMs, call.viaEngine, p.display)
            boundCall.runAllowed = call.runAllowed
            boundCall.execution = call.execution
            boundCall.batchProgress = p
            boundCall.batchLock = busy
            val signature = digest(buildJsonArray { add(name); add(JsonObject(input - "operation_id" - "screen")) })
            // One operation pins its resolved screen and display in the record, even if the default later changes.
            val key = digest(JsonPrimitive(input.str("operation_id") ?: signature))
            val journal = if (steps.any { it.writes }) Journal(directory, sid, key) else null
            val saved = journal?.saved
            val taps = saved?.get("taps").asList().toMutableSet()
            if (saved != null) {
                requireBatch(saved.str("signature") == signature, "operation_conflict")
                bound(saved)
                val done = saved.int("completed") ?: throw BatchStop("journal_error")
                requireBatch(done in 0..steps.size, "journal_error")
                repeat(done) { p.verified.add("previously_verified") }
            }

            fun checkpoint(page: Page, pending: String? = null, inputNode: JsonElement? = null) {
                journal?.save(buildJsonObject {
                    put("signature", signature)
                    put("screen", screen)
                    put("display_id", p.display)
                    put("completed", p.verified.size)
                    put("context", page.context)
                    put("page", page.fingerprint)
                    put("app", digest(JsonPrimitive(page.pkg)))
                    put("pending", pending)
                    if (inputNode != null) put("pending_node", digest(inputNode))
                    put("taps", JsonArray(taps.toList()))
                })
            }

            if (p.verified.size == steps.size) {
                val now = read()
                val last = steps.last()
                requireBatch(saved!!.str("app") == digest(JsonPrimitive(now.pkg)) &&
                    (if (last.writes && last.expect != null) now.satisfied(last)
                    else now.fingerprint == saved.str("page")), "state_changed")
                return p.result("already_satisfied")
            }

            var app = saved?.str("app")
            for (step in steps.drop(p.verified.size)) {
                val previous = journal?.saved
                val pending = previous?.str("pending")
                p.sent = if (pending == null) false else null
                p.expected = null
                if (!step.writes) {
                    // Verify the checkpoint before waiting for a same-page change.
                    val waiting = step.action == "screen_wait"
                    if (waiting && previous != null) {
                        val before = read()
                        requireBatch(before.fingerprint == previous.str("page"), "state_changed")
                    }
                    val page = observe(step)
                    requireBatch(app == null || app == digest(JsonPrimitive(page.pkg)), "package_changed")
                    if (journal != null) {
                        requireBatch(page.nodes.isNotEmpty(), "incomplete_tree")
                        if (previous != null) requireBatch(
                            if (waiting) previous.str("context") == page.context else previous.str("page") == page.fingerprint,
                            "state_changed")
                        // A wait can add new content, but must not erase read conditions guarding the next write.
                        if (waiting && steps.drop(p.verified.size + 1).any { it.writes }) {
                            for (prior in steps.take(p.verified.size).takeLastWhile { !it.writes }) {
                                if (prior.action == "screen_read" && prior.expect != null)
                                    requireBatch(page.matches(prior.expect), "state_changed")
                            }
                        }
                    }
                    app = digest(JsonPrimitive(page.pkg))
                    p.verified.add("observed")
                    checkpoint(page)
                    continue
                }
                val page = read()
                requireBatch(app == null || app == digest(JsonPrimitive(page.pkg)), "package_changed")
                app = digest(JsonPrimitive(page.pkg))
                requireBatch(page.nodes.isNotEmpty(), "incomplete_tree")
                checkNotNull(journal)
                val context = page.context
                val satisfied = page.satisfied(step)
                if (previous != null && pending == null) requireBatch(previous.str("page") == page.fingerprint, "state_changed")
                val after = if (pending != null) {
                    requireBatch(satisfied, "unresolved_write")
                    requireBatch(previous.str("context") == context, "state_changed")
                    if (step.action == "screen_type") {
                        val node = page.field(step)["node"]
                        requireBatch(node != null && previous.str("pending_node") == digest(node), "state_changed")
                    }
                    // A late value may still roll back. Keep the pending record until both reads
                    // agree on the window, focus, exact nodes, positions and visible OCR lines.
                    delay(150)
                    val fresh = read()
                    requireBatch(fresh.fingerprint == page.fingerprint && fresh.satisfied(step), "unresolved_write")
                    p.verified.add("verified_after_read")
                    p.lastSuccessAt = System.currentTimeMillis()
                    fresh
                } else if (satisfied) {
                    p.verified.add("already_satisfied")
                    page
                } else {
                    val target = when (step.action) {
                        "screen_type" -> page.field(step).also {
                            requireBatch(it["text"] != step.args["text"], "condition_not_met")
                        }
                        "screen_tap" -> page.tapTarget(step.args)
                        else -> step.args["node"]?.let { page.unique(JsonObject(step.args - "direction")) }
                    }
                    val args = buildJsonObject {
                        if (target != null) {
                            val node = target.str("node")
                            requireBatch(node != null && node.matches(Regex("e[1-9][0-9]*")), "invalid_target")
                            put("node", node)
                        }
                        if (step.action == "screen_type") {
                            put("text", step.args.str("text"))
                            put("append", false)
                            put("submit", false)
                        }
                        if (step.action == "screen_scroll") put("direction", step.args.str("direction"))
                        step.expect?.let { put("expect", it) }
                    }
                    val write = digest(buildJsonArray {
                        add(screen); add(page.pkg); add(step.action)
                        add(target?.get("resource_id")?.takeUnless { it == JsonNull } ?: target?.get("text") ?: step.args)
                    })
                    requireBatch(!journal.unresolved(write), "unresolved_write")
                    if (step.action == "screen_tap") requireBatch(taps.add(JsonPrimitive(write)), "duplicate_tap")
                    fun notSent() {
                        p.sent = false
                        if (step.action == "screen_tap") taps.remove(JsonPrimitive(write))
                        checkpoint(page)
                    }
                    val response = try {
                        send(step.action, args) {
                            val fresh = read()
                            requireBatch(fresh.fingerprint == page.fingerprint, "state_changed")
                            requireBatch(!fresh.satisfied(step), "condition_changed")
                            checkpoint(fresh, write, if (step.action == "screen_type") args["node"] else null)
                            p.sent = null
                        }
                    } catch (e: BatchStop) {
                        // The hub's final guard runs after the fresh read, before invoking the write tool.
                        if (e.reason == "loop_guard" && p.sent == null) notSent()
                        throw e
                    }
                    val report = response.json(allowFailure = true)
                    bound(report)
                    if (report["focus_changed"] == JsonPrimitive(true)) p.focusChanged = true
                    p.sent = (report["action_sent"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (p.sent == false) notSent()
                    if (report["expected_result"] == JsonPrimitive(false)) p.expected = false
                    checkScreen()
                    if (!response.ok) throw BatchStop(response.errorCode ?: "step_failed")
                    requireBatch(p.sent == true, "action_unconfirmed")
                    requireBatch(report.str("package") == page.pkg, "package_changed")
                    if (step.expect != null) requireBatch(report["expected_result"] == JsonPrimitive(true), "expect_unconfirmed")
                    val result = read()
                    requireBatch(result.pkg == page.pkg, "package_changed")
                    if (step.action == "screen_type") {
                        requireBatch(result.context == context && result.field(step)["node"] == target?.get("node"), "state_changed")
                    }
                    if (step.action == "screen_scroll" && step.expect == null) {
                        requireBatch(report["ui_changed"] == JsonPrimitive(true) &&
                            page.movedTo(result, step.args.reqStr("direction")), "scroll_unconfirmed")
                    } else if (!result.satisfied(step)) {
                        p.expected = false
                        throw BatchStop("verification_failed")
                    }
                    p.verified.add("verified")
                    p.lastSuccessAt = System.currentTimeMillis()
                    result
                }
                checkpoint(after)
            }
            return p.result(if (p.verified.all { it == "already_satisfied" || it == "verified_after_read" }) "already_satisfied" else "completed")
        }
    }
}
