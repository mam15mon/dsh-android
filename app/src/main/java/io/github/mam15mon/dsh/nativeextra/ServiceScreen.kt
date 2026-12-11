package io.github.mam15mon.dsh.nativeextra

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mam15mon.dsh.BuildConfig
import io.github.mam15mon.dsh.core.capability.Frame
import io.github.mam15mon.dsh.core.capability.StableIds
import io.github.mam15mon.dsh.core.capability.UiElement
import io.github.mam15mon.dsh.core.capability.tools.DatetimeNodePort
import io.github.mam15mon.dsh.core.capability.tools.DatetimeSetter
import io.github.mam15mon.dsh.core.capability.tools.ListNodePort
import io.github.mam15mon.dsh.core.capability.tools.ListValueSetter
import io.github.mam15mon.dsh.core.capability.tools.ScreenNodeId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeoutException

/** Lives in the privileged process for both Root and Shizuku; nodes never cross a UID boundary. */
class ServiceScreen(private val exec: (String, Long) -> String) {
    private val uiLock = Any()
    private val thread = HandlerThread("dsh-device-ui").apply { start() }
    private val automation = AutomationConnection(
        connect = {
            val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
            val type = Class.forName("android.app.IUiAutomationConnection")
            val ui = UiAutomation::class.java.getConstructor(Looper::class.java, type).newInstance(thread.looper, connection)
            UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType).invoke(ui, 1) // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
            ui
        },
        serviceInfo = { it.serviceInfo },
        setServiceInfo = { ui, info -> ui.serviceInfo = info },
        waitForIdle = UiAutomation::waitForIdle,
        disconnect = { UiAutomation::class.java.getMethod("disconnect").invoke(it) },
    )
    private val views = object : LinkedHashMap<String, StableIds>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StableIds>?) = size > 64
    }
    private class Read(val frame: Frame, val nodes: List<AccessibilityNodeInfo>, val bounds: Rect?)

    private fun read(session: String, display: Int): Read = synchronized(uiLock) { automation.use { ui ->
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val elements = ArrayList<UiElement>()
        val windows = (if (Build.VERSION.SDK_INT >= 30) ui.windowsOnAllDisplays.get(display).orEmpty()
            else { require(display == 0); ui.windows }).mapNotNull { w -> w.root?.let { w to it } }
        val apps = windows.filter { it.first.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val shown = apps.filter { it.second.packageName?.toString() != BuildConfig.APPLICATION_ID }.ifEmpty { apps }
            .sortedByDescending { it.first.isActive || it.first.isFocused }
        val activeRoot = if (Build.VERSION.SDK_INT >= 30 && display == 0 && shown.isEmpty()) ui.rootInActiveWindow else null
        shown.forEach { walk(it.second, 0, false, nodes, elements) }
        activeRoot?.let { walk(it, 0, false, nodes, elements) }
        windows.filter { it.first.type == AccessibilityWindowInfo.TYPE_SYSTEM }.forEach { walk(it.second, 0, true, nodes, elements) }
        val pkg = (shown.firstOrNull()?.second ?: activeRoot)?.packageName?.toString()
        val ids = views.getOrPut("$session|$display") { StableIds() }
        val bounds = (shown.firstOrNull()?.first ?: windows.firstOrNull()?.first)?.let { Rect().also(it::getBoundsInScreen) }?.takeUnless { it.isEmpty }
        Read(ids.assign(pkg, elements), nodes, bounds)
    } }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, system: Boolean, nodes: MutableList<AccessibilityNodeInfo>, elements: MutableList<UiElement>) {
        if (!n.isVisibleToUser || depth >= 40 || elements.size >= 1500) return
        val text = if (n.isPassword) null else n.text?.toString()?.take(120)
        val desc = n.contentDescription?.toString()?.take(120)
        val interesting = !text.isNullOrBlank() || !desc.isNullOrBlank() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
        if (interesting) {
            val bounds = Rect().also(n::getBoundsInScreen)
            val flags = buildList {
                if (n.isClickable) add("click"); if (n.isLongClickable) add("long"); if (n.isEditable) add("edit")
                if (n.isScrollable) add("scroll"); if (n.isCheckable) {
                    val checked = if (android.os.Build.VERSION.SDK_INT >= 36) n.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE else @Suppress("DEPRECATION") n.isChecked
                    add(if (checked) "checked" else "unchecked")
                }
                if (!n.isEnabled) add("disabled"); if (n.isFocused) add("focused")
            }
            nodes += n
            elements += UiElement(n.className?.toString()?.substringAfterLast('.') ?: "View", text, desc,
                n.viewIdResourceName?.substringAfter(":id/"), bounds.centerX(), bounds.centerY(), depth, flags, n.isEditable, system)
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1, system, nodes, elements) }
    }

    private fun index(session: String, display: Int, args: JSONObject, r: Read): Int? {
        val id = args.optString("node").trim().takeIf { it.isNotBlank() }
        if (id != null && ScreenNodeId.isText(id)) error("Unknown text id $id; privileged screen has no text recognition ids")
        if (id != null && !ScreenNodeId.isElement(id)) {
            require(id.removePrefix("#").isNotEmpty()) { "Resource id is empty" }
            val matches = r.nodes.indices.filter { ScreenNodeId.matches(id, r.nodes[it].viewIdResourceName) }
            require(matches.size == 1) { "Resource id $id matched ${matches.size} elements; use a unique id" }
            return matches.single()
        }
        if (id != null) return when (val found = views.getValue("$session|$display").resolve(StableIds.normalize(id), r.frame)) {
            is StableIds.Lookup.Found -> found.index
            is StableIds.Lookup.Relocated -> found.index
            else -> error("Element $id is stale or unknown; call screen_read again")
        }
        val text = args.optString("text").takeIf { it.isNotBlank() } ?: return null
        return r.frame.elements.indexOfFirst { it.text == text || it.desc == text }.takeIf { it >= 0 }
            ?: r.frame.elements.indexOfFirst { it.label?.contains(text, true) == true }.takeIf { it >= 0 }
            ?: error("No element with text '$text'; call screen_read again")
    }

    private fun command(cmd: String) {
        val output = exec(cmd, 15_000)
        check(output.substringBefore('\n') == "0") { output.substringAfter('\n').take(1000) }
    }

    fun invoke(method: String, raw: String, session: String, display: Int): String = try {
        val args = JSONObject(raw)
        var before = read(session, display)
        if (method == "screen_wait") {
            val waitText = args.optString("text").trim().takeIf { it.isNotEmpty() }
            val waitPkg = args.optString("package").trim().takeIf { it.isNotEmpty() }
            require(waitText != null || waitPkg != null) { "Give text and/or package" }
            val until = SystemClock.elapsedRealtime() + args.optInt("timeoutMs", 10000).coerceIn(500, 30000)
            while (true) {
                val found = waitText == null || before.frame.elements.any { it.label?.contains(waitText, true) == true }
                val textOk = waitText == null || if (args.optBoolean("gone")) !found else found
                if (textOk && (waitPkg == null || before.frame.packageName == waitPkg)) break
                if (SystemClock.elapsedRealtime() >= until) return result(before, "Timed out waiting").toString()
                Thread.sleep(500); before = read(session, display)
            }
        }
        if (method == "screen_set_datetime") {
            val port = DatetimeNodePort({ read(session, display).nodes }, uiLock)
            val outcome = runBlocking { DatetimeSetter(port).set(args.getString("datetime"), args.optBoolean("confirm", false)) }
            if (outcome.code != null) return JSONObject().put("ok", false).put("code", outcome.code).put("text", outcome.reason).toString()
            val after = read(session, display)
            return result(after, "Datetime set: ${outcome.actual}").put("unchanged", before.frame.fingerprint == after.frame.fingerprint).toString()
        }
        if (method == "screen_set_list_value") {
            val i = try { index(session, display, args, before) } catch (e: Exception) {
                return JSONObject().put("ok", false).put("code", "list_not_found").put("text", e.message).toString()
            }
            val container = i?.let { ListNodePort.container(before.nodes[it]) }
                ?: return JSONObject().put("ok", false).put("code", "list_not_found").put("text", "No scrollable list found for the given node").toString()
            val outcome = runBlocking { ListValueSetter(ListNodePort(container, uiLock), ListValueSetter.cycleHint(container.viewIdResourceName)).set(args.getString("value")) }
            if (outcome.code != null) return JSONObject().put("ok", false).put("code", outcome.code)
                .put("text", "${outcome.reason}; actual selected value: ${outcome.actual ?: "unknown"}").toString()
            val after = read(session, display)
            return result(after, "List selected value: ${outcome.actual}").put("unchanged", before.frame.fingerprint == after.frame.fingerprint).toString()
        }
        if (method == "screen_read" || method == "screen_wait") result(before, "Screen ($display)").toString()
        else {
            var tapLabel: String? = null
            var tapX = 0
            var tapY = 0
            synchronized(uiLock) { when (method) {
                "screen_tap" -> {
                    val i = index(session, display, args, before)
                    val x = i?.let { before.frame.elements[it].x } ?: args.getInt("x")
                    val y = i?.let { before.frame.elements[it].y } ?: args.getInt("y")
                    tapLabel = i?.let { before.frame.elements[it].label }
                    tapX = x; tapY = y
                    require(x >= 0 && y >= 0)
                    command(if (args.optString("kind") == "long") "input -d $display swipe $x $y $x $y 700" else "input -d $display tap $x $y")
                }
                "screen_swipe" -> {
                    val xy = listOf("x1", "y1", "x2", "y2").map { args.getInt(it) }
                    require(xy.all { it >= 0 })
                    command("input -d $display swipe ${xy.joinToString(" ")} ${args.optInt("durationMs", 300).coerceIn(50, 5000)}")
                }
                "screen_scroll" -> {
                    val i = index(session, display, args, before)
                    val node = i?.let { ListNodePort.container(before.nodes[it]) } ?: if (i == null) before.nodes.firstOrNull { it.isScrollable } else null
                    val direction = args.getString("direction")
                    require(direction in listOf("down", "up", "left", "right"))
                    if (node == null || !node.performAction(if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                        if (i != null) return JSONObject().put("ok", false).put("code", "scroll_failed").put("text", "The selected element cannot scroll in that direction").toString()
                        val b = before.bounds ?: return JSONObject().put("ok", false).put("code", "scroll_failed").put("text", "No visible window bounds for scrolling").toString()
                        val x1 = if (direction == "left") b.left + b.width() / 4 else if (direction == "right") b.right - b.width() / 4 else b.centerX()
                        val x2 = if (direction == "left") b.right - b.width() / 4 else if (direction == "right") b.left + b.width() / 4 else b.centerX()
                        val y1 = if (direction == "up") b.top + b.height() / 4 else if (direction == "down") b.bottom - b.height() / 4 else b.centerY()
                        val y2 = if (direction == "up") b.bottom - b.height() / 4 else if (direction == "down") b.top + b.height() / 4 else b.centerY()
                        try { command("input -d $display swipe $x1 $y1 $x2 $y2 300") }
                        catch (e: Exception) { return JSONObject().put("ok", false).put("code", "scroll_failed").put("text", e.message ?: "Swipe failed").toString() }
                    }
                }
                "screen_type" -> {
                    val i = index(session, display, JSONObject().apply { if (args.has("node")) put("node", args.getString("node")) }, before)
                    val node = i?.let { before.nodes[it] } ?: before.nodes.firstOrNull { it.isEditable && it.isFocused }
                    check(node != null && node.isEditable) { "No editable field is focused; tap the field first" }
                    if (i != null && !node.isFocused) {
                        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        Thread.sleep(150)
                        if (!node.refresh() || !node.isFocused) {
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            Thread.sleep(150)
                        }
                        if (!node.refresh() || !node.isFocused) return JSONObject().put("ok", false).put("code", "focus_failed").put("text", "The target field did not receive focus").toString()
                    }
                    val text = args.getString("text")
                    val value = if (args.optBoolean("append")) node.text?.toString().orEmpty() + text else text
                    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) })) {
                        check(text.all { it.code in 0x20..0x7e }) { "This field does not support setting text through its UI node" }
                        if (!args.optBoolean("append")) {
                            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, node.text?.length ?: 0)
                            })
                            command("input -d $display keyevent 67")
                        }
                        command("input -d $display text ${shellQuote(text.replace(" ", "%s"))}")
                    }
                    if (args.optBoolean("submit")) command("input -d $display keyevent 66")
                }
                "screen_key" -> {
                    val key = args.getString("key")
                    require(display == 0 || key in listOf("enter", "search", "delete", "back", "home")) { "This key is only supported on the main screen (screen: \"main\")" }
                    if (key == "notifications" || key == "quick_settings") {
                        require(display == 0) { "The shade is only available on the main screen" }
                        command("cmd statusbar ${if (key == "notifications") "expand-notifications" else "expand-settings"}")
                    } else {
                        val code = mapOf("back" to 4, "home" to 3, "recents" to 187, "enter" to 66, "search" to 84, "delete" to 67, "lock_screen" to 223)[key] ?: error("Invalid key")
                        command("input -d $display keyevent $code")
                    }
                }
                "screen_set_wheel" -> error("Wheel-specific node operations are not implemented by the privileged screen backend; use screen_swipe or choose accessibility")
                else -> error("Unsupported screen method $method")
            } }
            Thread.sleep(400)
            val after = read(session, display)
            var title = if (method == "screen_tap") tapLabel?.let { "Tapped [$it]" } ?: "Tapped at $tapX,$tapY"
                else "Action sent; verify the screen below"
            if (before.frame.packageName != null && after.frame.packageName != null && after.frame.packageName != before.frame.packageName) {
                title += "\nEffect: switched to ${after.frame.packageName} (${after.frame.packageName})."
            }
            result(after, title, fullTree = method == "screen_scroll").put("unchanged", before.frame.fingerprint == after.frame.fingerprint).toString()
        }
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("text", e.cause?.message ?: e.message ?: e.javaClass.simpleName).toString()
    }

    private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun result(r: Read, title: String, fullTree: Boolean = false) = JSONObject().put("ok", true).put("fingerprint", r.frame.fingerprint)
        .put("packageName", r.frame.packageName ?: "")
        .put("readable", r.frame.readableCount).put("text", "$title · ${r.frame.packageName ?: "unknown app"}\n${if (fullTree) r.frame.render() else r.frame.render().take(24000)}")

    fun capture(): ByteArray = synchronized(uiLock) {
        val bitmap = automation.use { it.takeScreenshot() } ?: error("Screenshot unavailable or protected")
        try { ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() } }
        finally { bitmap.recycle() }
    }

    fun close() = synchronized(uiLock) {
        try { automation.close() } finally { thread.quitSafely() }
    }

    /** Called under the ServiceScreen lock. */
    internal class AutomationConnection<T : Any>(
        private val connect: () -> T,
        private val serviceInfo: (T) -> AccessibilityServiceInfo?,
        private val setServiceInfo: (T, AccessibilityServiceInfo) -> Unit,
        private val waitForIdle: (T, Long, Long) -> Unit,
        private val disconnect: (T) -> Unit,
    ) {
        private var connected: T? = null

        private fun getOrConnect(): T {
            connected?.let { return it }
            val ui = connect()
            try {
                serviceInfo(ui)?.let { info ->
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    setServiceInfo(ui, info)
                }
                runCatching { waitForIdle(ui, 100, 1_500) }.getOrElse {
                    if (it !is TimeoutException) throw it
                }
            } catch (failure: Throwable) {
                disconnectAfterFailure(ui, failure)
                throw failure
            }
            connected = ui
            return ui
        }

        fun <R> use(operation: (T) -> R): R {
            var retry = true
            while (true) {
                val ui = getOrConnect()
                try {
                    return operation(ui)
                } catch (failure: Exception) {
                    if (!failure.isDisconnection()) throw failure
                    disconnectAfterFailure(ui, failure)
                    if (!retry) throw failure
                    retry = false
                }
            }
        }

        private fun Throwable.isDisconnection(): Boolean =
            generateSequence(this) { it.cause }.any {
                it is DeadObjectException ||
                    (it is IllegalStateException && it.message?.startsWith("UiAutomation not connected") == true)
            }

        private fun disconnectAfterFailure(ui: T, failure: Throwable) {
            connected = null
            runCatching { disconnect(ui) }.onFailure {
                if (it !== failure) failure.addSuppressed(it)
            }
        }

        fun close() {
            val ui = connected
            connected = null
            ui?.let(disconnect)
        }
    }
}
