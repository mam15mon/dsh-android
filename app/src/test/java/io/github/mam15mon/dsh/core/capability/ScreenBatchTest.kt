package io.github.mam15mon.dsh.core.capability

import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScreenBatchTest {
    @get:Rule val folder = TemporaryFolder()
    private val quantity = """{"resource_id":"item_quantity","quantity":3,"operation_id":"cart"}"""
    private val tap = """{"text":"加入","expect":{"text":"已加入","resource_id":"status"}}"""
    private val batch = """{"operation_id":"one","steps":[
        {"action":"screen_tap","args":{"text":"加入"},"expect":{"text":"已加入"}},
        {"action":"screen_type","args":{"node":"e2","text":"3"}}]}"""

    private var display: Int? = 7
    private var takeover = false
    private var version = 1L
    private var focus: String? = null
    private var truncated = false
    private var ocr: OcrLine? = null
    private var nodes = listOf(node("e1", "加入"), node("e2", "1", "item_quantity", true))
    private var writes = mutableListOf<String>()
    private val calls = mutableListOf<String>()
    private var gate: suspend (String) -> Unit = {}
    private var write: suspend (String, JsonObject) -> ToolResult = { action, args ->
        nodes = if (action == "screen_tap") listOf(node("e3", "已加入", "status"), nodes.last())
            else listOf(nodes.first(), node("e2", args.str("text")!!, "item_quantity", true))
        report()
    }

    private fun node(id: String, text: String, resource: String? = null, editable: Boolean = false) = buildJsonObject {
        put("node", id)
        put("text", text)
        put("resource_id", resource)
        put("editable", editable)
    }

    private fun report(sent: Boolean? = true, expected: Boolean? = true, id: Int = 7) =
        ToolResult.text("""{"screen":"agent","display_id":$id,"package":"shop","action_sent":$sent,"ui_changed":true,"focus_changed":true,"expected_result":$expected}""" + "\ndiff")

    // Reconstruct the executor on each call, sharing only its on-disk journal.
    private fun executor() = ScreenBatch(folder.root, { display }, { takeover }) { action, args, call, dispatch ->
        calls += action
        assertEquals("agent", args.str("screen"))
        assertEquals("outer", call.callId)
        assertEquals(7, call.boundDisplayId)
        gate(action)
        dispatch()
        when (action) {
            "screen_read" -> {
                assertEquals("tree", args.str("return_mode"))
                assertEquals(false, args.bool("include_system_ui"))
                assertEquals(500, args.int("max_nodes"))
                ToolResult.text(buildJsonObject {
                    put("screen", "agent")
                    put("display_id", display)
                    put("package", "shop")
                    put("activity", "Cart")
                    put("page_version", version)
                    put("focused", focus)
                    put("truncated", truncated)
                    put("nodes", JsonArray(nodes))
                    putJsonArray("ocr") {
                        ocr?.let { line -> addJsonObject {
                            put("node", "t${calls.size}")
                            put("text", line.text)
                            put("x", line.x)
                            put("y", line.y)
                        } }
                    }
                }.toString())
            }
            "screen_wait" -> report(sent = false)
            else -> {
                writes += action
                write(action, args)
            }
        }
    }

    private suspend fun invoke(name: String, input: String, reason: String, session: String = "session"): JsonObject {
        val result = executor().tools.single { it.name == name }.invoke(
            Json.parseToJsonElement(input).jsonObject, CallContext(session, "outer", false),
        )
        val json = Json.parseToJsonElement((result.content.single() as Content.Text).text).jsonObject
        assertEquals(reason, json.str("stopReason"))
        assertEquals(reason in listOf("completed", "already_satisfied"), result.ok)
        if (!result.ok) assertEquals(reason, result.errorCode)
        return json
    }

    @Test fun toolsAndLimits() = runBlocking {
        val tools = executor().tools
        assertEquals(5, tools.size)
        for (tool in tools) {
            val screen = tool.descriptor.inputSchema["properties"]!!.jsonObject["screen"]!!.jsonObject
            assertEquals(listOf("agent", "main"), screen.strs("enum"))
            assertTrue("default" in screen.reqStr("description"))
        }
        assertEquals(listOf("screen_wait_until"), tools.filter { it.risk == Risk.read }.map { it.name })
        for (action in listOf("screen_batch", "screen_repeat", "screen_key", "hand_to_user", "shell")) {
            invoke("screen_batch", """{"steps":[{"action":"screen_read","args":{}},{"action":"$action","args":{}}]}""", "action_not_allowed")
        }
        for (bad in listOf("""{"steps":[]}""", batch.replace(""""node":"e2"""", """"screen":"main""""), batch.replace("e2", "t2"),
            batch.replace(""""text":"3"""", """"text":"3","append":true"""), batch.replace(""""text":"已加入"""", """"editable":"true""""))) {
            invoke("screen_batch", bad, "invalid_args")
        }
        invoke("screen_repeat", """{"action":"screen_scroll","args":{"direction":"down"},"count":6}""", "invalid_args")
        invoke("screen_repeat", """{"action":"screen_tap","args":{"node":"e1"},"count":2,"expect":{"text":"a"}}""", "action_not_repeatable")
        invoke("screen_set_quantity", quantity.replace(":3", ":3.5"), "invalid_args")
        assertTrue(calls.isEmpty())
    }

    @Test fun quantityIsAbsoluteAndDurable() = runBlocking {
        val defaultWrite = write
        write = { action, args ->
            assertEquals("screen_type", action)
            assertEquals("e2", args.str("node"))
            assertEquals("3", args.str("text"))
            assertEquals(false, args.bool("append"))
            assertEquals(false, args.bool("submit"))
            defaultWrite(action, args)
        }
        val json = invoke("screen_set_quantity", quantity, "completed")
        assertEquals(1, json.int("completed"))
        assertEquals("Cart", json.str("activity"))
        assertEquals(7, json.int("display_id"))
        assertEquals(true, json.bool("focus_changed"))
        assertTrue(json.long("last_success_at")!! > 0)
        invoke("screen_set_quantity", """{"quantity":3,"operation_id":"cart","resource_id":"item_quantity"}""", "already_satisfied")
        invoke("screen_set_quantity", quantity.replace("cart", "new"), "already_satisfied")
        invoke("screen_set_quantity", quantity.replace(":3", ":4"), "operation_conflict")
        assertEquals(1, writes.size)
        val saved = folder.root.listFiles()!!.single().readText()
        for (value in listOf("shop", "item_quantity", "加入", "session", "cart")) assertFalse(saved.contains(value))
    }

    @Test fun pendingQuantityCannotBeVerifiedByAnotherFieldWithTheSameResourceId() = runBlocking {
        val input = quantity.replace(":3", ":120")
        write = { _, _ ->
            nodes = listOf(nodes.first(), node("e3", "120", "item_quantity", true))
            report()
        }
        repeat(2) {
            assertEquals(0, invoke("screen_set_quantity", input, "state_changed").int("completed"))
        }
        nodes = listOf(nodes.first(), node("e3", "1", "item_quantity", true))
        invoke("screen_set_quantity", input.replace("cart", "another"), "unresolved_write")
        nodes = listOf(nodes.first(), node("e2", "120", "item_quantity", true))
        val late = invoke("screen_set_quantity", input, "already_satisfied")
        assertEquals("verified_after_read", late.getValue("steps").jsonArray.single().jsonObject.str("status"))
        assertEquals(listOf("screen_type"), writes)
    }

    @Test fun recoveringQuantityRequiresTwoMatchingReadsAndNeverResends() = runBlocking {
        write = { _, _ -> report(expected = null) }
        invoke("screen_set_quantity", quantity, "expect_unconfirmed")
        val saved = folder.root.listFiles()!!.single().readText()
        val original = nodes
        val target = node("e2", "3", "item_quantity", true)
        suspend fun unstable(reason: String = "unresolved_write", change: () -> Unit) {
            nodes = listOf(original.first(), target)
            var reads = 0
            gate = { if (it == "screen_read" && ++reads == 2) change() }
            val result = invoke("screen_set_quantity", quantity, reason)
            assertEquals(0, result.int("completed"))
            assertNull(result["last_success_at"])
            assertEquals(saved, folder.root.listFiles()!!.single().readText())
            focus = null
            truncated = false
            display = 7
            takeover = false
        }
        unstable { nodes = original }
        unstable { nodes = listOf(nodes.first(), node("e3", "3", "item_quantity", true)) }
        unstable { nodes = listOf(nodes.first(), JsonObject(target + ("bounds" to JsonArray(listOf(0, 10, 20, 30).map(::JsonPrimitive))))) }
        unstable { focus = "e2" }
        unstable("incomplete_tree") { truncated = true }
        unstable("screen_changed") { display = 8 }
        unstable("user_took_over") { takeover = true }
        gate = {}
        val verified = invoke("screen_set_quantity", quantity, "already_satisfied")
        assertEquals("verified_after_read", verified.getValue("steps").jsonArray.single().jsonObject.str("status"))
        assertNotNull(verified["last_success_at"])
        assertEquals(listOf("screen_type"), writes)
    }

    @Test fun incompleteTreesStopBeforeApprovalAfterApprovalAndOnReadback() = runBlocking {
        for (at in 1..3) {
            truncated = false
            var reads = 0
            gate = { if (it == "screen_read" && ++reads == at) truncated = true }
            val stopped = invoke("screen_set_quantity", quantity, "incomplete_tree", "root$at")
            assertEquals(0, stopped.int("completed"))
            assertEquals(if (at == 3) 1 else 0, writes.size)
        }
        gate = {}
        truncated = false
        invoke("screen_set_quantity", quantity, "already_satisfied", "root3")
        assertEquals(listOf("screen_type"), writes)
    }

    @Test fun timeoutDuringPendingRecheckKeepsTheJournalAndDoesNotSendAgain() = runBlocking {
        write = { _, _ -> report(expected = null) }
        invoke("screen_set_quantity", quantity, "expect_unconfirmed")
        val saved = folder.root.listFiles()!!.single().readText()
        nodes = listOf(nodes.first(), node("e2", "3", "item_quantity", true))
        val tool = executor().tools.single { it.name == "screen_set_quantity" }
        val call = CallContext("session", "outer", false).apply { executionMs = 80 }
        val result = tool.invoke(Json.parseToJsonElement(quantity).jsonObject, call)
        assertEquals("timeout", result.errorCode)
        assertEquals(saved, folder.root.listFiles()!!.single().readText())
        invoke("screen_set_quantity", quantity, "already_satisfied")
        assertEquals(listOf("screen_type"), writes)
    }

    @Test fun pendingTapMustKeepOcrTextAndPositionAcrossFreshReads() = runBlocking {
        val input = """{"text":"加入","expect":{"text":"已加入"}}"""
        write = { _, _ -> report(expected = null) }
        invoke("screen_find_and_tap", input, "expect_unconfirmed")
        val line = OcrLine("已加入", 20, 40)
        for (next in listOf(null, line.copy(x = 80), line)) {
            ocr = line
            var reads = 0
            gate = { if (it == "screen_read" && ++reads == 2) ocr = next }
            invoke("screen_find_and_tap", input, if (next == line) "already_satisfied" else "unresolved_write")
        }
        assertEquals(listOf("screen_tap"), writes)
    }

    @Test fun quantityNeedsOneEditableNumericQuantityField() = runBlocking {
        nodes = nodes + nodes.last()
        invoke("screen_set_quantity", quantity, "ambiguous_target")
        nodes = listOf(node("e1", "3", "item_quantity"))
        invoke("screen_set_quantity", quantity, "not_editable")
        nodes = listOf(node("e1", "3", "account", true))
        invoke("screen_set_quantity", quantity.replace("item_quantity", "account"), "not_quantity")
        nodes = listOf(node("e1", "?", "item_quantity", true))
        invoke("screen_set_quantity", quantity, "not_quantity")
        assertTrue(writes.isEmpty())
    }

    @Test fun ambiguousTapAndSplitExpectation() = runBlocking {
        nodes = nodes + nodes.first()
        invoke("screen_find_and_tap", tap, "ambiguous_target")
        nodes = listOf(nodes.first(), node("e2", "已加入"), node("e3", "unrelated", "status"))
        write = { _, _ -> report() }
        invoke("screen_find_and_tap", tap, "verification_failed")
        invoke("screen_find_and_tap", tap, "unresolved_write")
        invoke("screen_find_and_tap", tap.replaceFirst("{", """{"operation_id":"another","""), "unresolved_write")
        assertEquals(1, writes.size)
    }

    @Test fun partialProgressSurvivesRestartAndNoSecondAdd() = runBlocking {
        gate = { if (it == "screen_type") throw BatchStop("not_authorized") }
        val stopped = invoke("screen_batch", batch, "not_authorized")
        assertEquals(1, stopped.int("completed"))
        assertEquals(2, stopped.int("total"))
        gate = {}
        val resumed = invoke("screen_batch", batch, "completed")
        assertEquals(2, resumed.int("completed"))
        invoke("screen_batch", batch, "already_satisfied")
        assertEquals(listOf("screen_tap", "screen_type"), writes)
    }

    @Test fun unknownAndNegativeResultsNeverTriggerAnotherWrite() = runBlocking {
        write = { _, _ -> report(sent = null) }
        invoke("screen_batch", batch, "action_unconfirmed")
        invoke("screen_batch", batch, "unresolved_write")
        write = { _, _ -> report(expected = null) }
        invoke("screen_batch", batch, "expect_unconfirmed", "second")
        write = { _, _ -> ToolResult.text("Tapped") }
        invoke("screen_batch", batch, "invalid_result", "third")
        write = { _, _ -> report(id = 9) }
        invoke("screen_batch", batch, "screen_changed", "fourth")
        assertEquals(List(4) { "screen_tap" }, writes)
    }

    @Test fun cancellationLeavesPendingAndLateEvidenceCanResolveIt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        write = { _, _ -> started.complete(Unit); awaitCancellation() }
        val run = launch { invoke("screen_find_and_tap", tap, "completed") }
        withTimeout(5000) { started.await() }
        run.cancelAndJoin()
        invoke("screen_find_and_tap", tap, "unresolved_write")
        nodes = listOf(node("e4", "已加入", "status"))
        val late = invoke("screen_find_and_tap", tap, "already_satisfied")
        assertEquals(JsonNull, late.getValue("steps").jsonArray.single().jsonObject["action_sent"])
        assertEquals(1, writes.size)
    }

    @Test fun afterApprovalRecheckScreenAndTarget() = runBlocking {
        gate = { if (it == "screen_tap") display = 8 }
        invoke("screen_find_and_tap", tap, "screen_changed")
        display = 7
        gate = { if (it == "screen_tap") takeover = true }
        invoke("screen_find_and_tap", tap, "user_took_over")
        takeover = false
        gate = { if (it == "screen_tap") nodes = listOf(node("e1", "其他")) }
        invoke("screen_find_and_tap", tap, "state_changed")
        display = null
        invoke("screen_set_quantity", quantity.replaceFirst("{", """{"screen":"agent","""), "agent_display_off")
        assertTrue(writes.isEmpty())
    }

    @Test fun approvalBindsOcrTextAndPositionButNotTransientLineIds() = runBlocking {
        val product = OcrLine("商品 A", 20, 40)
        nodes = listOf(nodes.first())
        for (changed in listOf(product.copy(text = "商品 B"), product.copy(x = 120))) {
            ocr = product
            gate = { if (it == "screen_tap") ocr = changed }
            invoke("screen_find_and_tap", tap, "state_changed")
            assertTrue(writes.isEmpty())
        }
        gate = {}
        ocr = product
        invoke("screen_find_and_tap", tap, "completed")
        assertEquals(listOf("screen_tap"), writes)
    }

    @Test fun approvalReleasesScreenButKeepsRootJournalExclusive() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val tool = ScreenBatch(folder.root, { 7 }, { false }) { _, _, call, dispatch ->
            if (call.sessionId == "a/child") call.waitFor("approval") {
                waiting.complete(Unit)
                answer.await()
            }
            dispatch()
            ToolResult.text("""{"screen":"agent","display_id":7,"package":"shop","nodes":[]}""")
        }.tools.single { it.name == "screen_batch" }
        val input = Json.parseToJsonElement("""{"steps":[{"action":"screen_read","args":{}}]}""").jsonObject
        suspend fun runBatch(sid: String) = tool.invoke(input, CallContext(sid, "outer", false))
        withTimeout(5_000) {
            val first = async { runBatch("a/child") }
            waiting.await()
            assertEquals("batch_busy", runBatch("a").errorCode)
            assertTrue(runBatch("b").ok)
            answer.complete(Unit)
            assertTrue(first.await().ok)
        }
    }

    @Test fun blockedWhileWaitingDoesNotDispatchAndReleasesReservation() = runBlocking {
        var allowed = true
        var sent = false
        val tool = ScreenBatch(folder.root, { 7 }, { false }) { _, _, call, dispatch ->
            call.waitFor("unlock") { allowed = false }
            dispatch()
            sent = true
            ToolResult.text("""{"screen":"agent","display_id":7,"package":"shop","nodes":[]}""")
        }.tools.single { it.name == "screen_batch" }
        val input = Json.parseToJsonElement("""{"steps":[{"action":"screen_read","args":{}}]}""").jsonObject
        val context = CallContext("a", "one", false).apply { runAllowed = { allowed } }
        try {
            tool.invoke(input, context)
            fail("Blocked session must stop")
        } catch (_: RunBlocked) {
            assertFalse(sent)
        }
        assertTrue(withTimeout(5_000) { tool.invoke(input, CallContext("a", "two", false)) }.ok)
    }

    @Test fun paymentAndPermissionRequireUserEvenByNode() = runBlocking {
        for (label in listOf("立即付款", "确认授权", "Pay now", "Allow")) {
            nodes = listOf(node("e1", label))
            invoke("screen_batch", """{"steps":[{"action":"screen_tap","args":{"node":"e1"},"expect":{"text":"完成"}}]}""", "user_action_required")
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun alternateSelectorCannotTapSameButtonTwice() = runBlocking {
        write = { _, _ ->
            nodes = nodes + node("e4", "已加入")
            report()
        }
        val result = invoke("screen_batch", """{"steps":[
            {"action":"screen_tap","args":{"text":"加入"},"expect":{"text":"已加入"}},
            {"action":"screen_tap","args":{"node":"e1"},"expect":{"text":"另一状态"}}]}""", "duplicate_tap")
        assertEquals(1, result.int("completed"))
        assertEquals(1, writes.size)
    }

    @Test fun scrollMustMoveVisibleContentInRequestedDirection() = runBlocking {
        fun row(y: Int) = JsonObject(node("e1", "商品") + ("bounds" to JsonArray(listOf(0, y, 20, y + 20).map(::JsonPrimitive))))
        nodes = listOf(row(300))
        write = { _, _ ->
            nodes = if (writes.size == 1) listOf(row(200)) else nodes + node("e2", "仅徽标变化")
            report(expected = null)
        }
        val result = invoke("screen_repeat", """{"action":"screen_scroll","args":{"direction":"down"},"count":3}""", "scroll_unconfirmed")
        assertEquals(1, result.int("completed"))
        assertEquals(2, writes.size)
    }

    @Test fun explicitAndDefaultScreenShareOneOperationEvenAfterToastDisappears() = runBlocking {
        val implicit = tap.replaceFirst("{", """{"operation_id":"join",""")
        val explicit = implicit.replaceFirst("{", """{"screen":"agent",""")
        val original = nodes
        for ((first, second) in listOf(implicit to explicit, explicit to implicit)) {
            invoke("screen_find_and_tap", first, "completed", first)
            nodes = original
            invoke("screen_find_and_tap", second, "state_changed", first)
            display = null
            invoke("screen_find_and_tap", implicit, "screen_changed", first)
            display = 8
            invoke("screen_find_and_tap", explicit, "screen_changed", first)
            display = 7
        }
        assertEquals(listOf("screen_tap", "screen_tap"), writes)
    }

    @Test fun resumedReadCannotReplaceVerifiedWindowOrFocus() = runBlocking {
        val original = nodes
        for (withRead in listOf(false, true)) {
            nodes = original
            val sid = "resume$withRead"
            val plan = if (!withRead) batch else batch.replace("""{"action":"screen_type"""",
                """{"action":"screen_read","args":{}},{"action":"screen_type"""")
            var reads = 0
            gate = { if (it == "screen_read" && ++reads == 4) throw BatchStop("cancelled") }
            assertEquals(1, invoke("screen_batch", plan, "cancelled", sid).int("completed"))
            gate = {}
            version++
            assertEquals(1, invoke("screen_batch", plan, "state_changed", sid).int("completed"))
            version--
            focus = "e2"
            invoke("screen_batch", plan, "state_changed", sid)
            focus = null
        }
        assertEquals(listOf("screen_tap", "screen_tap"), writes)
    }

    @Test fun guardStoppingOnFinalReadLeavesNoPendingTapAfterReset() = runBlocking {
        val guard = ActionGuard()
        val state = ScreenState()
        val info = ScreenInfo(7, 1080, 2400)
        val ids = StableIds()
        val call = CallContext("session", "outer", false)
        var approvals = 0
        val read = object : Tool("screen_read", ToolGroup.Screen, Risk.read, true, "", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val label = if (writes.isEmpty()) "加入" else "已加入"
                val frame = ids.assign("shop", listOf(UiElement("Button", label, null, "status", 20, 30)))
                return state.result(ScreenRequest(name, args, call.boundDisplayId != null), info, frame, Recognition())
            }
        }
        val click = object : Tool("screen_tap", ToolGroup.Screen, Risk.write, true, "", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                writes += name
                return report()
            }
        }
        val batch = ScreenBatch(folder.root, { 7 }, { false }) { action, args, context, before ->
            val tool = if (action == "screen_read") read else click
            if (tool === click) approvals++
            guard.before("session", tool, args)?.let { throw BatchStop("loop_guard") }
            before()
            if (tool === click) guard.before("session", tool, args)?.let { throw BatchStop("loop_guard") }
            guard.after("session", tool, args, tool.invoke(args, context))
        }
        val tool = batch.tools.single { it.name == "screen_find_and_tap" }
        val input = Json.parseToJsonElement(tap).jsonObject
        val args = buildJsonObject { put("return_mode", "tree") }
        repeat(11) { guard.after("session", read, args, read.invoke(args, call)) }
        val stopped = tool.invoke(input, call)
        assertEquals("loop_guard", stopped.errorCode)
        assertTrue(writes.isEmpty())
        guard.reset("session")
        assertTrue(tool.invoke(input, call).ok)
        assertEquals(2, approvals)
        assertEquals(listOf("screen_tap"), writes)
    }

    @Test fun onlyConfirmedRejectionClearsPendingAndAllowsFreshApproval() = runBlocking {
        val normal = write
        var approvals = 0
        gate = { if (it == "screen_tap") approvals++ }
        fun receipt(sent: Boolean) = ToolResult.error("rejected",
            (report(sent, false).content.first() as Content.Text).text)
        write = { _, _ -> receipt(false) }
        val rejected = invoke("screen_find_and_tap", tap, "rejected")
        assertEquals(JsonPrimitive(false), rejected.getValue("steps").jsonArray.single().jsonObject["action_sent"])
        write = { _, _ -> receipt(true) }
        val failed = invoke("screen_find_and_tap", tap, "rejected")
        val step = failed.getValue("steps").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), step["action_sent"])
        assertEquals(JsonPrimitive(false), step["expected_result"])
        write = normal
        invoke("screen_find_and_tap", tap, "unresolved_write")
        assertEquals(2, approvals)
        assertEquals(5, calls.count { it == "screen_read" })
    }

    @Test fun corruptionCannotResetJournal() = runBlocking {
        invoke("screen_find_and_tap", tap, "completed")
        folder.root.listFiles()!!.single().writeText("{")
        nodes = listOf(node("e1", "加入"))
        invoke("screen_find_and_tap", tap, "journal_error")
        assertEquals(1, writes.size)
    }

    private val waitThenTap = """{"steps":[
        {"action":"screen_read","args":{}},
        {"action":"screen_wait","args":{"text":"就绪"}},
        {"action":"screen_tap","args":{"text":"加入"},"expect":{"text":"已加入"}}]}"""

    @Test fun waitMustKeepTheReadProductWhenReadyAppearsInTheSameWindow() = runBlocking {
        val input = waitThenTap.replace(""""args":{}""", """"args":{},"expect":{"text":"商品 A"}""")
        nodes = listOf(node("e1", "加入"))
        ocr = OcrLine("商品 A", 20, 40)
        gate = {
            if (it == "screen_wait") {
                ocr = OcrLine("商品 B", 20, 40)
                nodes = nodes + node("e4", "就绪")
            }
        }
        assertEquals(1, invoke("screen_batch", input, "state_changed").int("completed"))
        assertTrue(writes.isEmpty())
        assertFalse("screen_tap" in calls)

        // Retry from the original checkpoint with only the readiness node added.
        nodes = listOf(node("e1", "加入"))
        ocr = OcrLine("商品 A", 20, 40)
        gate = { if (it == "screen_wait") nodes = nodes + node("e4", "就绪") }
        assertEquals(3, invoke("screen_batch", input, "completed").int("completed"))
        assertEquals(listOf("screen_tap"), writes)
    }

    @Test fun samePageWaitCanObserveANewNodeBeforeApproval() = runBlocking {
        gate = { if (it == "screen_wait") nodes = nodes + node("e4", "就绪") }
        assertEquals(3, invoke("screen_batch", waitThenTap, "completed").int("completed"))
        assertEquals(listOf("screen_tap"), writes)
        assertEquals(listOf("screen_tap", "screen_read", "screen_read"), calls.takeLast(3))
    }

    @Test fun waitCannotOverwriteAChangedCheckpointOrFollowANewWindow() = runBlocking {
        ocr = OcrLine("商品 A", 20, 40)
        gate = { if (it == "screen_wait") throw BatchStop("wait_timeout") }
        assertEquals(1, invoke("screen_batch", waitThenTap, "wait_timeout").int("completed"))
        ocr = ocr!!.copy(text = "商品 B")
        gate = {}
        invoke("screen_batch", waitThenTap, "state_changed")
        assertEquals(1, calls.count { it == "screen_wait" })
        ocr = ocr!!.copy(text = "商品 A")
        gate = {
            if (it == "screen_wait") {
                version++
                nodes = nodes + node("e4", "就绪")
            }
        }
        assertEquals(1, invoke("screen_batch", waitThenTap, "state_changed").int("completed"))
        assertTrue(writes.isEmpty())
    }

    @Test fun waitAndRepeatRequireObservedResults() = runBlocking {
        val expect = """{"expect":{"text":"1","editable":true}}"""
        invoke("screen_wait_until", expect, "completed")
        invoke("screen_wait_until", expect.replace("1", "加入"), "condition_not_met")
        gate = { if (it == "screen_wait") throw BatchStop("wait_timeout") }
        invoke("screen_wait_until", expect, "wait_timeout")
        val repeated = invoke("screen_repeat", """{"action":"screen_read","args":{},"count":3}""", "completed")
        assertEquals(3, repeated.int("completed"))
        assertTrue(writes.isEmpty())
    }
}
