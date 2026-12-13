package io.github.mam15mon.dsh.core.capability

import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenStateTest {
    private val info = ScreenInfo(7, 1080, 2400)
    private val ids = StableIds()
    private val a = UiElement("EditText", "12", "Quantity", "count", 20, 30, editable = true,
        flags = listOf("focused"), bounds = listOf(10, 20, 30, 40))
    private val b = UiElement("Button", "Buy", null, "buy", 20, 100)
    private val bar = b.copy(text = "Clock", system = true)
    private val frame = ids.assign("app", listOf(a, b, bar))
    private val state = ScreenState()
    private fun request(json: String, name: String = "screen_tap") = ScreenRequest(name, Json.parseToJsonElement(json).jsonObject)
    private fun ToolResult.text() = (content.first() as Content.Text).text
    private fun ToolResult.meta() = Json.parseToJsonElement(text().lineSequence().first()).jsonObject

    @Test fun treeIsAStandaloneObjectAndPreservesWireFields() {
        val copy = Json.decodeFromString<Frame>(Json.encodeToString(frame))
        assertTrue(frame.sameLayout(copy))
        val args = request("""{"return_mode":"tree","include_system_ui":false,"max_nodes":500}""", "screen_read")
        val raw = state.result(args, info, copy, Recognition(listOf(OcrLine("Search", 3, 7)))).text()
        val tree = Json.parseToJsonElement(raw).jsonObject
        assertEquals("agent", tree.str("screen"))
        assertEquals(7, tree.int("display_id"))
        assertEquals(1080, tree.int("width"))
        assertEquals(2400, tree.int("height"))
        assertEquals("e1", tree.str("focused"))
        assertEquals(JsonNull, tree["activity"])
        val nodes = tree.getValue("nodes").jsonArray
        assertEquals(2, nodes.size)
        assertEquals("count", nodes.first().jsonObject.str("resource_id"))
        assertEquals("[10,20,30,40]", nodes.first().jsonObject["bounds"].toString())
        assertEquals("t1", tree.getValue("ocr").jsonArray.single().jsonObject.str("node"))
    }

    @Test fun activityRequiresOneVisibleTaskForThisDisplayAndPackage() {
        val row = TaskRow(10, 7, "app", "app.Cart", true, true)
        val main = row.copy(displayId = 0, topActivity = "app.Other")
        fun page(vararg rows: TaskRow) = info.copy(tasks = rows.toList()).metadata(frame)["activity"]
        assertEquals(JsonPrimitive("app.Cart"), page(main, row))
        assertEquals(JsonNull, page(main, row.copy(packageName = "other")))
        assertEquals(JsonNull, page(row.copy(visible = null)))
        assertEquals(JsonNull, page(row.copy(visible = false)))
        assertEquals(JsonNull, page(row.copy(topActivity = "")))
        assertEquals(JsonNull, page(row, row.copy(taskId = 11)))
    }

    @Test fun hiddenInputCannotMatchOrReachTree() {
        val secret = ids.assign("app", listOf(a.copy(sensitive = true, text = "secret", desc = "hidden")))
        assertFalse(secret.safeForOcr)
        val tree = state.result(request("""{"return_mode":"tree"}""", "screen_read"), info, secret, Recognition()).text()
        assertFalse(tree.contains("secret") || tree.contains("hidden"))
        assertEquals(false, request("""{"expect":{"text":"secret"}}""").matches(secret, Recognition()))
    }

    @Test fun expectationsAreConjunctiveAndIndependentFromDispatchAndLayoutChange() {
        val mixed = request("""{"expect":{"text":"Buy","editable":true,"resource_id":"count"}}""")
        val changed = ids.assign("app", listOf(a.copy(text = "13", flags = emptyList()), b, bar))
        val r = state.result(mixed, info, changed, Recognition(), frame, "Tapped")
        assertEquals(true, r.meta().bool("action_sent"))
        assertEquals(true, r.meta().bool("ui_changed"))
        assertEquals(true, r.meta().bool("focus_changed"))
        assertEquals(false, r.meta().bool("expected_result"))
        assertEquals(false, r.meta().bool("retry_recommended"))
        assertTrue(r.text().contains("~ [e1]"))
        assertFalse(r.text().contains("Buy") || r.text().contains("Clock"))
        assertEquals(true, request("""{"expect":{"text":"Quantity","editable":true,"resource_id":"app:id/count"}}""")
            .matches(changed, Recognition()))
        assertThrows(InvalidArgsException::class.java) { request("""{"expect":{"editable":"true"}}""") }
        assertThrows(InvalidArgsException::class.java) { request("""{"expect":{}}""") }
    }

    @Test fun diffLimitsOnlyRenderingAndDoesNotGuessSuccess() {
        val many = ids.assign("app", (1..30).map { b.copy(text = "row $it") } + bar)
        val args = request("""{"expect":{"text":"row 30"}}""")
        val diff = state.result(args, info, many, Recognition(), frame)
        assertEquals(20, diff.text().lines().count { it.startsWith("+ ") })
        assertEquals(true, diff.meta().bool("expected_result"))
        val still = state.result(request("{}"), info, many, Recognition(), many)
        assertEquals(JsonNull, still.meta()["expected_result"])
        assertEquals(false, still.meta().bool("ui_changed"))
        val moving = state.result(args, info, many, Recognition(), frame, stable = false)
        assertEquals(JsonNull, moving.meta()["expected_result"])
        assertEquals(JsonNull, moving.meta()["ui_changed"])
        val all = state.result(request("""{"include_system_ui":true,"include_unchanged":true,"max_nodes":40}"""), info, many, Recognition(), many)
        assertTrue(all.text().contains("Clock"))
        assertTrue(state.result(request("""{"return_mode":"full"}"""), info, frame, Recognition(), frame).text().contains("Buy"))
    }

    @Test fun ocrNeverSuppliesMissingNodeAttributesOrReusesCoordinates() {
        val line = OcrLine("Go", 50, 20)
        val recognized = Recognition(listOf(line))
        assertTrue(ScreenOcr.enabled(JsonObject(emptyMap()), frame.readableCount))
        assertNull(ScreenOcr.region(request("""{"ocr":false,"ocr_region":123}""").args))
        assertEquals(true, request("""{"expect":{"text":"Go"}}""").matches(frame, recognized))
        assertEquals(false, request("""{"expect":{"text":"Go","editable":false}}""").matches(frame, recognized))
        state.result(request("{}", "screen_read"), info, frame, recognized)
        assertEquals(51, state.freshLine(frame, "t1", null, listOf(line.copy(x = 51))).x)
        assertThrows(InvalidArgsException::class.java) { state.freshLine(frame, "t1", null, listOf(line, line)) }
        assertThrows(InvalidArgsException::class.java) { state.freshLine(frame, "t1", null, listOf(line.copy(y = 400))) }
        state.result(request("{}", "screen_read"), info, frame, recognized)
        assertThrows(InvalidArgsException::class.java) { state.freshLine(frame, "t1", null, listOf(line)) }
    }

    @Test fun waitTimeoutFailsAndGoneDoesNotMatchMissingScreen() = runBlocking {
        val req = request("""{"text":"Buy","gone":true,"timeoutMs":500}""", "screen_wait")
        assertNull(req.matches(Frame(0, null, emptyList(), emptyList()), Recognition()))
        var queries = 0
        suspend fun tasks(): List<TaskRow> {
            queries++
            return listOf(TaskRow(10, 7, "app", "app.Cart", true, true))
        }
        val timeout = state.observe(req, info, { frame }, { Recognition() }, ::tasks)
        assertEquals(0, queries)
        assertFalse(timeout.ok)
        assertEquals("wait_timeout", timeout.errorCode)
        assertEquals(false, timeout.meta().bool("expected_result"))
        val met = state.observe(request("""{"text":"Quantity","package":"app"}""", "screen_wait"), info, { frame }, { Recognition() }, ::tasks)
        assertEquals(1, queries)
        assertEquals("app.Cart", met.meta().str("activity"))
        assertEquals(true, met.meta().bool("expected_result"))
        assertEquals(false, met.meta().bool("action_sent"))
    }

    @Test fun goneNeedsCompleteVisibleTextEvenWithOcrDisabled() = runBlocking {
        val req = request("""{"text":"处理中","gone":true,"ocr":false,"timeoutMs":500}""", "screen_wait")
        val clipped = b.copy(text = "处理中".padEnd(512, 'x'), truncated = true)
        val partial = ids.assign("app", listOf(clipped))
        assertNull(req.matches(partial, Recognition()))
        assertNull(req.matches(ids.assign("app", listOf(clipped.copy(text = "x".repeat(512)))), Recognition()))
        assertEquals("wait_timeout", state.observe(req, info, { partial }, { Recognition() }).errorCode)
        assertEquals(true, req.matches(frame, Recognition()))
    }

    @Test fun scrollingWaitsForMatchingPositions() = runBlocking {
        var reads = 0
        val (final, stable) = settledFrame("screen_scroll") {
            ids.assign("app", listOf(a.copy(y = if (++reads == 1) 50 else 80)))
        }
        assertTrue(stable)
        assertEquals(3, reads)
        assertEquals(80, final.elements.single().y)
    }

    @Test fun bindingsRejectFallbackAndRecreatedAgentDisplays() {
        assertFalse(screenBound("agent", 7, ScreenTarget(0, false), null))
        assertFalse(screenBound("agent", 8, ScreenTarget(8, true), 8, bound = 7))
        assertFalse(screenBound("main", null, ScreenTarget(0, false), null, bound = 7))
        assertFalse(screenBound("agent", 7, ScreenTarget(8, true), 8))
        assertFalse(screenBound("agent", 7, ScreenTarget(7, true), null))
        assertTrue(screenBound("agent", 7, ScreenTarget(7, true), 7))
        assertTrue(screenBound("main", 7, ScreenTarget(0, false), 7))
    }

    @Test fun textTargetCannotSelectAnOppositeActionOrAmbiguousLabel() {
        val other = ids.assign("app", listOf(b.copy(text = "取消关注")))
        assertNull(other.textIndex("关注"))
        assertEquals(true, request("""{"expect":{"text":"关注"}}""").matches(other, Recognition()))
        assertThrows(InvalidArgsException::class.java) { ids.assign("app", listOf(b, b)).textIndex("Buy") }
        assertThrows(InvalidArgsException::class.java) {
            state.freshLine(other, null, "关注", listOf(OcrLine("取消关注", 30, 40)))
        }
    }

    @Test fun unchangedTreeStaysParseableAfterGuardReminder() {
        val read = request("""{"return_mode":"tree"}""", "screen_read")
        val guard = ActionGuard()
        val tool = object : Tool("screen_read", ToolGroup.Screen, Risk.read, true, "", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext) = ToolResult.text("")
        }
        repeat(6) { i ->
            assertNull(guard.before("session", tool, read.args))
            val result = guard.after("session", tool, read.args, state.result(read, info, frame, Recognition()))
            assertEquals("agent", Json.parseToJsonElement(result.text()).jsonObject.str("screen"))
            if (i == 5) assertTrue((result.content.last() as Content.Text).text.contains("[Loop guard]"))
        }
    }
}
