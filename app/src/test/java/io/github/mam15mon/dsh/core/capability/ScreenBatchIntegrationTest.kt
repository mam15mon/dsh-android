package io.github.mam15mon.dsh.core.capability

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Binder
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Tasks
import io.github.mam15mon.dsh.core.capability.tools.ScreenTools
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import io.github.mam15mon.dsh.core.platform.IShellService
import io.github.mam15mon.dsh.core.platform.ShellAccess
import io.github.mam15mon.dsh.core.platform.ShizukuShell
import io.github.mam15mon.dsh.nativeextra.NativeRoot
import io.github.mam15mon.dsh.nativeextra.PhoneShell
import io.github.mam15mon.dsh.nativeextra.PrivilegedScreen
import io.github.mam15mon.dsh.nativeextra.RootConnection
import io.github.mam15mon.dsh.service.DshAccessibilityService
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class ScreenBatchIntegrationTest {
    @get:Rule val folder = TemporaryFolder()
    private val quantity = """{"resource_id":"item_quantity","quantity":120,"operation_id":"cart"}"""
    private val info = ScreenInfo(7, 1080, 2400)
    private val state = ScreenState()
    private var ids = StableIds()
    private val input = AccessibilityNodeInfo().apply { isEditable = true; text = "1" }
    private var focused = true
    private var button = "加入"
    private var ocr = Recognition()
    private var delayed = false
    private var revert = false
    private var resolved = ScreenTarget(7, true)
    private val approvals = mutableListOf<String>()
    private var taps = 0
    private var allowSave = false
    private var reads = 0
    private var approved: () -> Unit = {}

    private fun frame(): Frame {
        val field = UiElement("EditText", null, null, "item_quantity", 20, 20, editable = true,
            flags = if (focused) listOf("focused") else emptyList()).withNodeContent(input, Rect(0, 0, 40, 40))
        return ids.assign("shop", listOf(field, UiElement("Button", button, null, "status", 20, 60)))
    }

    // Recreate the executor on each request. Only the gate and the app's response are simulated.
    private suspend fun runTool(reason: String, name: String = "screen_set_quantity", raw: String = quantity): JsonObject {
        val executor = ScreenBatch(folder.root, { 7 }, { false }) { action, args, call, dispatch ->
            val request = ScreenRequest(action, args, call.boundDisplayId != null)
            if (!request.read && !request.wait) approvals += action
            if (action == "screen_tap" && button == "保存" && !allowSave) throw BatchStop("not_authorized")
            if (!request.read && !request.wait) approved()
            dispatch()
            val before = frame()
            when {
                request.read -> {
                    reads++
                    call.batchFrame = before
                    state.result(request, info, before, ocr).also {
                        assertTrue(it.content.isEmpty())
                        assertTrue("nodes" in it.batchData!!)
                    }
                }
                request.wait -> state.observe(request, info, { frame() }, { ocr })
                !screenBound(args.str("screen"), resolved.displayId, resolved, resolved.displayId, call.boundDisplayId) ->
                    ToolResult.error("screen_changed", info.action(null, false, null, null).toString())
                else -> {
                    call.checkBatchFrame(before)
                    if (action == "screen_type") {
                        assertEquals(before.ids.first(), args.str("node"))
                        assertEquals(false, args.bool("append"))
                        assertEquals(false, args.bool("submit"))
                        assertTrue(input.setOnce(args.reqStr("text")))
                        if (!delayed) {
                            input.isShowingHintText = false
                            input.text = args.str("text")
                        }
                    } else {
                        assertEquals("screen_tap", action)
                        taps++
                        button = if (button == "保存") "已保存" else "已加入购物车"
                    }
                    state.result(request, info, frame(), ocr, before).also {
                        assertTrue(it.content.isEmpty())
                        assertEquals(true, it.batchData!!.bool("action_sent"))
                        if (revert) { focused = false; input.text = "1" }
                    }
                }
            }
        }
        val result = executor.tools.single { it.name == name }.invoke(
            Json.parseToJsonElement(raw).jsonObject, CallContext("session", "outer", false))
        val json = Json.parseToJsonElement((result.content.first() as Content.Text).text).jsonObject
        assertEquals(reason, json.str("stopReason"))
        assertEquals(reason in listOf("completed", "already_satisfied"), result.ok)
        return json
    }

    @Test fun accessibilityToolsKeepBatchFramesInternalAndExplicitTreesParseable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NativeRoot.setEnabled(context, false)
        val shell = PhoneShell(context, ShizukuShell(context, ShellAccess(context)))
        val trace = ScreenTraceLog()
        val recognizer = ScreenOcr()
        val tools = ScreenTools(context, shell, PrivilegedScreen(context, shell, recognizer, trace),
            TextInput(context, shell), { error("Unexpected handoff") }, AgentScreen(context, shell, SettingsRepository(context)),
            recognizer, AppKnowledge({ emptyList() }), ActionGuard(), trace).tools.associateBy { it.name }
        val service = Robolectric.buildService(DshAccessibilityService::class.java).get()
        input.packageName = "shop"
        input.isVisibleToUser = true
        input.setBoundsInScreen(Rect(0, 0, 40, 40))
        shadowOf(service).setRootInActiveWindow(input)
        DshAccessibilityService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
        try {
            val read = tools.getValue("screen_read")
            val args = buildJsonObject { put("return_mode", "tree"); put("ocr", false); put("screen", "main") }
            val call = CallContext("session", "batch", false, boundDisplayId = 0)
            val page = read.invoke(args, call)
            assertTrue(page.content.toString(), page.content.isEmpty())
            assertEquals("shop", page.batchData!!.str("package"))
            assertEquals("1", call.batchFrame!!.elements.single().text)
            val wait = tools.getValue("screen_wait").invoke(buildJsonObject {
                put("screen", "main"); put("text", "1"); put("timeoutMs", 1000)
            }, call)
            assertTrue(wait.content.isEmpty())
            assertEquals(true, wait.batchData!!.bool("expected_result"))
            val explicit = read.invoke(args, CallContext("session", "read", false))
            val tree = Json.parseToJsonElement((explicit.content.first() as Content.Text).text).jsonObject
            assertEquals(page.batchData, tree)
            assertNull(explicit.batchData)
        } finally {
            service.onDestroy()
        }
    }

    @Test fun bothBackendsVerifyFreshOcrAndDiscardReceiptsWhenAnAppSpills() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val display = ShadowDisplayManager.addDisplay("w400dp-h800dp")
        val settings = SettingsRepository(context)
        val shizuku = ShizukuShell(context, ShellAccess(context))
        val shell = PhoneShell(context, shizuku)
        val agent = AgentScreen(context, shell, settings)
        val trace = ScreenTraceLog()
        val binder = Binder()
        val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val image = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        var main = 1
        var moves = 0
        var spill = false
        var transient = false
        var captures = 0
        var recognized = 0
        var binderReads = 0
        val canvas = Frame(1, "shop", listOf(UiElement("Canvas", null, null, null, 20, 20)), listOf("e1"))
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(Json.encodeToString(canvas).toByteArray()) }
        val encoded = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        val fake = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IShellService::class.java)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "createDisplay" -> display
                "displayFlags", "frameBlank" -> 0
                "releaseDisplay" -> null
                "setAudioMuted" -> true
                "tasks" -> "$main\t0\tother\tother.Main\t1\t1\n3\t$display\tshop\tshop.Cart\t1\t1"
                "moveTask" -> {
                    assertEquals(2, args[0])
                    assertEquals(display, args[1])
                    moves++
                    main = 1
                    true
                }
                "captureDisplay" -> { captures++; image }
                "screen" -> if (args[0] == "screen_read") {
                    binderReads++
                    """{"ok":true,"frame":"$encoded"}"""
                } else {
                    assertEquals("screen_tap", args[0])
                    if (spill) main = 2
                    """{"ok":true,"text":"Tapped"}"""
                }
                else -> error("Unexpected ${method.name}")
            }
        }
        val rootBinder = RootConnection::class.java.getDeclaredField("binder").apply { isAccessible = true }
        rootBinder.set(null, fake)
        ShizukuShell::class.java.getDeclaredField("service").apply { isAccessible = true }.set(shizuku, fake)
        val recognizer = ScreenOcr {
            assertEquals(++recognized, captures)
            Tasks.forResult(if (transient && recognized > 1) emptyList() else listOf(OcrLine("Ready", 30, 40)))
        }
        val tools = ScreenTools(context, shell, PrivilegedScreen(context, shell, recognizer, trace),
            TextInput(context, shell), { error("Unexpected handoff") }, agent, recognizer,
            AppKnowledge({ emptyList() }), ActionGuard(), trace).tools.associateBy { it.name }
        val service = Robolectric.buildService(DshAccessibilityService::class.java).get()
        val button = AccessibilityNodeInfo().apply {
            packageName = "shop"; isVisibleToUser = true; isEnabled = true; isClickable = true
            setBoundsInScreen(Rect(0, 0, 40, 40))
        }
        shadowOf(button).setRefreshReturnValue(true)
        shadowOf(button).setOnPerformActionListener { _, _ ->
            if (spill) {
                main = 2
                service.onDestroy() // The first post-write read will fail.
            }
            true
        }
        shadowOf(service).setWindowsOnDisplay(display, listOf(AccessibilityWindowInfo.obtain().also {
            shadowOf(it).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            shadowOf(it).setRoot(button)
        }))
        val args = Json.parseToJsonElement("""{"screen":"agent","node":"e1","expect":{"text":"Ready"}}""").jsonObject
        val call = CallContext("session", "tap", false)
        suspend fun tap(): ToolResult {
            captures = 0
            recognized = 0
            binderReads = 0
            return tools.getValue("screen_tap").invoke(args, call)
        }
        try {
            NativeRoot.setEnabled(context, true)
            settings.setAgentScreen(true)
            assertEquals(display, agent.target("session", "agent", create = true).displayId)
            for (privileged in listOf(true, false)) {
                NativeRoot.setEnabled(context, privileged)
                if (!privileged) DshAccessibilityService::class.java.getDeclaredMethod("onServiceConnected")
                    .apply { isAccessible = true }.invoke(service)
                spill = false
                transient = false
                val success = tap()
                assertTrue(success.content.toString(), success.ok)
                assertTrue((success.content.first() as Content.Text).text.confirmedExpectation())
                assertEquals(2, captures)
                assertEquals(if (privileged) 5 else 0, binderReads)
                transient = true
                val failure = tap()
                assertEquals("expect_unconfirmed", failure.errorCode)
                assertFalse((failure.content.first() as Content.Text).text.confirmedExpectation())
                assertEquals(2, captures)
                transient = false
                spill = true
                if (privileged) {
                    val batch = CallContext("session", "batch", false, boundDisplayId = display)
                    val read = buildJsonObject { put("return_mode", "tree"); put("ocr", false); put("screen", "agent") }
                    tools.getValue("screen_read").invoke(read, batch)
                    val failed = tools.getValue("screen_tap").invoke(args, batch)
                    assertEquals("verification_failed", failed.errorCode)
                    val data = failed.batchData!!
                    assertEquals(true, data.bool("action_sent"))
                    assertEquals(JsonNull, data["expected_result"])
                    assertNull(failed.outcome)
                    assertNull(failed.screen)
                }
                val moved = tap()
                assertEquals("privileged=$privileged, moves=$moves, ${moved.content}", "verification_failed", moved.errorCode)
                val receipt = Json.parseToJsonElement((moved.content.first() as Content.Text).text.substringBefore('\n')).jsonObject
                assertEquals(true, receipt.bool("action_sent"))
                assertEquals(JsonNull, receipt["expected_result"])
                assertEquals(JsonNull, receipt["ui_changed"])
                assertEquals(if (privileged) 2 else 3, moves)
            }
        } finally {
            if (DshAccessibilityService.instance === service) service.onDestroy()
            agent.release("session")
            settings.setAgentScreen(false)
            NativeRoot.setEnabled(context, false)
            rootBinder.set(null, null)
            ShadowDisplayManager.removeDisplay(display)
        }
    }

    @Test fun approvalMustRereadAndSuccessfulWriteStillNeedsAnIndependentRead() = runBlocking {
        approved = { focused = false }
        runTool("state_changed")
        assertEquals(2, reads)
        assertTrue(shadowOf(input).performedActions.isEmpty())
        focused = true
        approved = {}
        runTool("completed")
        assertEquals(5, reads)
        assertEquals(1, shadowOf(input).performedActions.size)
    }

    @Test fun absolute120SurvivesTrackerRestartAndDoesNotSubmit() = runBlocking {
        runTool("completed")
        ids = StableIds()
        runTool("already_satisfied")
        runTool("already_satisfied", raw = quantity.replace("cart", "new"))
        val action = shadowOf(input).performedActionsWithArgs.single()
        assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action.first.toInt())
        assertEquals("120", action.second.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE))
        assertEquals(listOf("screen_type"), approvals)
    }

    @Test fun savingNeedsItsOwnApprovalAndConfirmationAfterQuantityReadback() = runBlocking {
        button = "保存"
        val steps = """{"steps":[
            {"action":"screen_type","args":{"node":"e1","text":"120"}},
            {"action":"screen_tap","args":{"text":"保存"},"expect":{"text":"已保存"}}]}"""
        assertEquals(1, runTool("not_authorized", "screen_batch", steps).int("completed"))
        assertEquals(0, taps)
        allowSave = true
        assertEquals(2, runTool("completed", "screen_batch", steps).int("completed"))
        assertEquals(listOf("screen_type", "screen_tap", "screen_tap"), approvals)
        assertEquals(1, shadowOf(input).performedActions.size)
        assertEquals(1, taps)
    }

    @Test fun unknownOcrCannotAuthorizeAnotherTap() = runBlocking {
        ocr = Recognition(error = "No screenshot")
        runTool("condition_unknown", "screen_find_and_tap", """{"text":"加入","expect":{"text":"已加入"}}""")
        assertTrue(approvals.isEmpty())
    }

    @Test fun initial120NeedsNoApprovalOrWrite() = runBlocking {
        input.text = "120"
        runTool("already_satisfied")
        assertTrue(approvals.isEmpty())
    }

    @Test fun hintAndOcrAreNotInputAndLateEvidenceDoesNotWriteAgain() = runBlocking {
        input.text = "120"
        input.isShowingHintText = true
        ocr = Recognition(listOf(OcrLine("120", 20, 20)))
        delayed = true
        val failed = runTool("expect_unconfirmed").getValue("steps").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), failed["action_sent"])
        assertEquals(JsonPrimitive(false), failed["expected_result"])
        runTool("unresolved_write")
        input.isShowingHintText = false
        val late = runTool("already_satisfied").getValue("steps").jsonArray.single().jsonObject
        assertEquals(JsonNull, late["action_sent"])
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SET_TEXT), shadowOf(input).performedActions)
    }

    @Test fun losingFocusAndRevertingCannotVerifyOrRepeatTheWrite() = runBlocking {
        revert = true
        runTool("state_changed")
        runTool("unresolved_write")
        assertEquals(1, shadowOf(input).performedActions.size)
    }

    @Test fun exactReadbackRejectsSuffixAndTruncatedTree() = runBlocking {
        input.text = "1200"
        delayed = true
        runTool("verification_failed")
        input.text = "120".padEnd(513, '0')
        runTool("incomplete_tree")
        assertEquals(1, shadowOf(input).performedActions.size)
    }

    @Test fun finalResolutionCannotMoveToMainOrAnotherAgentDisplay() = runBlocking {
        for (target in listOf(ScreenTarget(0, false), ScreenTarget(9, true))) {
            resolved = target
            runTool("screen_changed")
        }
        assertEquals("1", input.text.toString())
        assertEquals(0, taps)
        assertEquals(2, approvals.size)
    }

    @Test fun actualReceiptsAndTreeAgreeOnOcrSubstringsAndNodeAttributes() = runBlocking {
        val wait = """{"expect":{"text":"added"}}"""
        val tap = """{"text":"加入","expect":{"text":"added"}}"""
        ocr = Recognition(listOf(OcrLine("Already ADDED!", 20, 20)))
        runTool("completed", "screen_wait_until", wait)
        runTool("already_satisfied", "screen_find_and_tap", tap)
        assertEquals(0, taps)
        runTool("completed", "screen_find_and_tap",
            """{"text":"加入","expect":{"text":"已加入","resource_id":"status","editable":false}}""")
        runTool("already_satisfied", "screen_find_and_tap", """{"text":"加入","expect":{"text":"已加入"}}""")
        runTool("target_missing", "screen_find_and_tap", """{"text":"加入","expect":{"text":"added","editable":false}}""")
        assertEquals(1, taps)
    }
}
