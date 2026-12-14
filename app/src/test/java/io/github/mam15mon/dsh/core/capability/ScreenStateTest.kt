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

    @Test fun boundedTreesRemainWholeAndExplicitReadsKeepUnchangedNodes() {
        val read = request("""{"return_mode":"tree","max_nodes":1}""", "screen_read")
        val ocr = Recognition(listOf(OcrLine("first", 1, 1), OcrLine("second", 2, 2)))
        repeat(2) {
            val tree = Json.parseToJsonElement(state.result(read, info, frame, ocr).text()).jsonObject
            assertEquals(true, tree.bool("truncated"))
            assertEquals("12", tree.getValue("nodes").jsonArray.single().jsonObject.str("text"))
            assertEquals("first", tree.getValue("ocr").jsonArray.single().jsonObject.str("text"))
        }
        val full = state.result(request("{}", "screen_read"), info, frame, ocr).text()
        assertTrue(full.contains("Buy") && full.contains("Clock") && full.contains("second"))
        val clipped = ids.assign("app", listOf(a.copy(truncated = true)))
        assertEquals(true, state.result(read, info, clipped, Recognition()).meta().bool("truncated"))
    }

    @Test fun collectionLimitsSurviveSerializationAndRespectSystemFiltering() = runBlocking {
        val tree = request("""{"return_mode":"tree","include_system_ui":false}""", "screen_read")
        val all = request("""{"return_mode":"tree"}""", "screen_read")
        val gone = request("""{"text":"Missing","gone":true,"ocr":false}""", "screen_wait")
        for (app in listOf(true, false)) {
            val partial = ids.assign("app", frame.elements, appTruncated = app, systemTruncated = !app)
            val decoded = Json.decodeFromString<Frame>(Json.encodeToString(partial))
            assertEquals(true, state.result(all, info, decoded, Recognition()).meta().bool("truncated"))
            assertEquals(app, state.result(tree, info, decoded, Recognition()).meta().bool("truncated"))
            assertEquals(app, state.result(ScreenRequest("screen_read", tree.args, true), info, decoded, Recognition())
                .batchData!!.bool("truncated"))
            val tap = ScreenRequest("screen_tap", request("""{"expect":{"text":"Buy"}}""").args, true)
            val receipt = state.result(tap, info, decoded, Recognition(), frame)
            assertEquals(if (app) "incomplete_tree" else null, receipt.errorCode)
            assertEquals(if (app) null else true, receipt.batchData!!.bool("expected_result"))
            assertEquals(if (app) null else true, gone.matches(decoded, Recognition()))
            assertFalse(decoded.safeForOcr)
            val call = CallContext("sid", "call", false, boundDisplayId = 7)
            call.batchFrame = frame
            if (app) assertThrows(InvalidArgsException::class.java) { runBlocking { call.checkBatchFrame(decoded) } }
            else call.checkBatchFrame(decoded)
        }
    }

    @Test fun samePageRemovalOfShortenedTextMarksTheDiffAsTruncated() {
        val old = ids.assign("app", listOf(a, b, b.copy(text = "X".repeat(512), truncated = true)))
        val current = ids.assign("app", listOf(a, b))
        val diff = state.result(request("{}"), info, current, Recognition(), old).text()
        assertTrue(diff.contains("- [") && diff.contains("truncated"))
        assertFalse(diff.contains("page changed"))
    }

    @Test fun pageChangeOnlyListsCurrentNodesAndCountsRemovedBeforeApplyingLimit() {
        val next = ids.assign("other", listOf(b.copy(text = "Confirm"), a.copy(text = "13"), bar))
        val diff = state.result(request("""{"max_nodes":1}"""), info, next, Recognition(), frame)
        assertTrue(diff.text().contains("removed 2"))
        assertTrue(diff.text().contains("Confirm") && diff.text().contains("truncated"))
        assertFalse(diff.text().contains("Buy") || diff.text().contains("Clock") || diff.text().contains("- ["))
        val same = state.result(request("{}"), info, ids.assign("other", next.elements.drop(1)), Recognition(), next)
        assertTrue(same.text().contains("- [") && same.text().contains("Confirm"))
        assertFalse(same.text().contains("Quantity"))
    }

    @Test fun batchCarriesTreeAndReceiptsThroughGuardNotesWithoutRendering() {
        val args = request("""{"return_mode":"tree","include_system_ui":false}""", "screen_read").args
        val read = ScreenRequest("screen_read", args, batch = true)
        val result = state.result(read, info, frame, Recognition())
        assertTrue(result.content.isEmpty())
        assertEquals(ActionOutcome.ReadChanged, result.outcome)
        val tree = result.appendText("guard").batchData!!
        assertEquals("e1", tree.str("focused"))
        assertEquals(2, tree.getValue("nodes").jsonArray.size)
        val action = ScreenRequest("screen_tap", request("""{"expect":{"text":"Buy"}}""").args, batch = true)
        val moving = state.result(action, info, frame, Recognition(), frame, stable = false)
        assertTrue(moving.content.isEmpty())
        assertEquals("expect_unconfirmed", moving.errorCode)
        val receipt = moving.batchData!!
        assertEquals(JsonNull, receipt["expected_result"])
        assertEquals(true, receipt.bool("action_sent"))
        assertEquals(frame.fingerprint, moving.screen)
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

    @Test fun waitSkipsOcrForImpossibleAndTreeOnlyConditions() = runBlocking {
        val impossible = listOf(
            """{"package":"other","text":"elsewhere","ocr":true}""",
            """{"expect":{"resource_id":"count","text":"Buy"}}""",
            """{"text":"elsewhere","expect":{"editable":true,"resource_id":"buy"}}""",
            """{"text":"Buy","gone":true}""",
        )
        for (json in impossible) {
            assertNull(request(json, "screen_wait").waitRecognition(frame) { error("unnecessary OCR") })
        }
        val met = request("""{"text":"Buy","expect":{"editable":true},"package":"app"}""", "screen_wait")
        assertTrue(state.observe(met, info, { frame }, { error("tree already suffices") }).ok)
        val gone = request("""{"text":"Missing","gone":true}""", "screen_wait")
        val failure = gone.waitRecognition(frame) { Recognition(error = "unavailable") }
        assertNull(gone.matches(frame, failure!!))
    }

    @Test fun waitRequiresStableLayoutAndRecognizedTextBeforeSuccess() = runBlocking {
        val req = request("""{"expect":{"text":"Ready"},"timeoutMs":2000}""", "screen_wait")
        var reads = 0
        var captures = 0
        val result = state.observe(req, info, {
            ids.assign("app", listOf(a.copy(x = if (++reads == 1) 1 else 2)))
        }, {
            val line = OcrLine("Ready", if (++captures <= 2) 10 else 30, 20)
            Recognition(listOf(line), timing = "$captures ms")
        })
        assertTrue(result.ok)
        assertEquals(4, captures)
        val moving = request("""{"text":"Quantity","timeoutMs":500}""", "screen_wait")
        val timeout = state.observe(moving, info, {
            ids.assign("app", listOf(a.copy(x = ++reads)))
        }, { error("unnecessary OCR") })
        assertEquals("wait_timeout", timeout.errorCode)
    }

    @Test fun earlyStableChangeAndDelayedNavigationBothRequireFreshMatchingSamples() = runBlocking {
        val req = request("""{"expect":{"text":"Ready"}}""")
        for (delayReads in listOf(0, 4)) {
            var reads = 0
            val (after, stable) = state.settledFrame(frame, req, { Recognition() }) {
                if (++reads <= delayReads) frame else ids.assign("app", listOf(b.copy(text = "Ready")))
            }
            assertTrue(stable)
            assertEquals(delayReads + 2, reads)
            assertEquals("Ready", after.elements.single().text)
        }
    }

    @Test fun ocrOnlyWriteNeedsTwoFreshScreenshotsAndAStillCurrentTree() = runBlocking {
        val canvas = ids.assign("app", listOf(b.copy(text = null)))
        val req = request("""{"x":30,"y":40,"expect":{"text":"Ready"}}""")
        val line = OcrLine("Ready", 30, 40)
        val single = state.result(req, info, canvas, Recognition(listOf(line)), canvas)
        assertEquals("expect_unconfirmed", single.errorCode)
        assertEquals(JsonNull, single.meta()["expected_result"])
        for (changePage in listOf(false, true)) {
            var reads = 0
            var captures = 0
            val (after, stable, ocr) = state.settledFrame(canvas, req, {
                assertEquals(2 + captures, reads)
                Recognition(listOf(line), timing = "${++captures} ms")
            }) {
                reads++
                if (changePage && captures == 2) ids.assign("other", listOf(b)) else canvas
            }
            val result = state.result(req, info, after, ocr, canvas, stable = stable)
            assertEquals(4, reads)
            assertEquals(2, captures)
            assertEquals(!changePage, result.ok)
            assertEquals(if (changePage) null else true, result.meta().bool("expected_result"))
            if (changePage) assertFalse(result.text().contains("Ready"))
        }
    }

    @Test fun stableOcrIsAlsoRequiredForAnOcrOnlyChangeWithoutExpect() = runBlocking {
        val req = request("{}")
        val old = Recognition(listOf(OcrLine("Old", 10, 20)))
        val new = Recognition(listOf(OcrLine("New", 10, 20)))
        state.result(request("{}", "screen_read"), info, frame, old)
        assertEquals(JsonNull, state.result(req, info, frame, new, frame).meta()["ui_changed"])
        state.result(request("{}", "screen_read"), info, frame, old)
        var captures = 0
        val (after, stable, ocr) = state.settledFrame(frame, req, { captures++; new }) { frame }
        val confirmed = state.result(req, info, after, ocr, frame, stable = stable)
        assertEquals(2, captures)
        assertEquals(true, confirmed.meta().bool("ui_changed"))
    }

    @Test fun singleOrMovingOcrHitCannotConfirmOrReleaseTheWriteGuard() = runBlocking {
        val req = request("""{"x":30,"y":40,"expect":{"text":"Ready"}}""")
        for (moving in listOf(false, true)) {
            val guard = ScreenWriteGuard()
            var captures = 0
            var writes = 0
            suspend fun tap() = guard.invoke("root", 7, req.name, req.args) {
                writes++
                val (after, stable, lines) = state.settledFrame(frame, req, {
                    val x = ++captures
                    if (moving || x == 1) Recognition(listOf(OcrLine("Ready", x, 40))) else Recognition()
                }) { frame }
                state.result(req, info, after, lines, frame, stable = stable)
            }
            val failed = tap()
            assertEquals("expect_unconfirmed", failed.errorCode)
            assertNotEquals(true, failed.meta().bool("expected_result"))
            assertTrue(captures >= 2)
            assertEquals("unresolved_write", tap().errorCode)
            assertEquals(1, writes)
        }
    }

    @Test fun batchSkipsSupplementaryOcrAndRejectsASingleFinalHit() = runBlocking {
        val args = request("""{"expect":{"text":"Buy"}}""").args
        val req = ScreenRequest("screen_tap", args, batch = true)
        val canvas = ids.assign("app", listOf(b.copy(text = null)))
        assertTrue(state.settledFrame(canvas, req, { error("Node suffices") }) { frame }.stable)
        assertTrue(state.settledFrame(canvas, ScreenRequest("screen_tap", args), { error("Node suffices") }) { frame }.stable)
        var reads = 0
        var captures = 0
        val (after, stable, ocr) = state.settledFrame(frame, req, {
            captures++
            Recognition(listOf(OcrLine("Buy", 20, 40)))
        }) {
            ids.assign("app", listOf(b.copy(text = null, x = minOf(8, ++reads))))
        }
        assertEquals(1, captures)
        val result = state.result(req, info, after, ocr, frame, stable = stable)
        assertFalse(result.ok)
        assertEquals(JsonNull, result.batchData!!["expected_result"])
    }

    @Test fun unchangedSamplesDoNotEndAWriteBeforeDelayedNavigation() = runBlocking {
        var reads = 0
        val (after, stable) = state.settledFrame(frame, request("{}"), { Recognition() }) {
            if (++reads <= 2) frame else ids.assign("next", listOf(b))
        }
        assertTrue(stable)
        assertEquals("next", after.packageName)
        assertEquals(4, reads)
    }

    @Test fun continuousAnimationAndFailedReadNeverConfirmActions() = runBlocking {
        val req = request("""{"expect":{"text":"Buy"}}""")
        var reads = 0
        val (after, stable) = state.settledFrame(frame, req, { Recognition() }) { ids.assign("app", listOf(b.copy(y = ++reads))) }
        assertFalse(stable)
        val result = state.result(req, info, after, Recognition(), frame, stable = stable)
        assertEquals("expect_unconfirmed", result.errorCode)
        assertEquals(JsonNull, result.meta()["expected_result"])
        assertEquals(JsonNull, result.meta()["ui_changed"])
        try {
            state.settledFrame(frame, req, { Recognition() }) { error("read failed") }
            fail("A failed read must not reuse the previous frame")
        } catch (e: IllegalStateException) {
            assertEquals("read failed", e.message)
        }
    }

    @Test fun scrollingWaitsForMatchingPositions() = runBlocking {
        var reads = 0
        val (final, stable) = state.settledFrame(frame, request("{}", "screen_scroll"), { Recognition() }) {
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
