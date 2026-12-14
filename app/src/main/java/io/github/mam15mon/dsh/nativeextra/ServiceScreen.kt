package io.github.mam15mon.dsh.nativeextra

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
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
import io.github.mam15mon.dsh.core.capability.matches
import io.github.mam15mon.dsh.core.capability.withNodeContent
import io.github.mam15mon.dsh.core.capability.actualText
import io.github.mam15mon.dsh.core.capability.setOnce
import kotlinx.serialization.json.Json
import io.github.mam15mon.dsh.core.capability.tools.DatetimeNodePort
import io.github.mam15mon.dsh.core.capability.tools.DatetimeSetter
import io.github.mam15mon.dsh.core.capability.tools.ListNodePort
import io.github.mam15mon.dsh.core.capability.tools.ListValueSetter
import io.github.mam15mon.dsh.core.capability.tools.ScreenNodeId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.zip.GZIPOutputStream
import android.util.Base64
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
        var appTruncated = false
        var systemTruncated = false
        shown.forEach { if (walk(it.second, 0, false, nodes, elements)) appTruncated = true }
        activeRoot?.let { appTruncated = walk(it, 0, false, nodes, elements) }
        windows.filter { it.first.type == AccessibilityWindowInfo.TYPE_SYSTEM }.forEach {
            if (walk(it.second, 0, true, nodes, elements)) systemTruncated = true
        }
        val pkg = (shown.firstOrNull()?.second ?: activeRoot)?.packageName?.toString()
        val ids = views.getOrPut("$session|$display") { StableIds() }
        val bounds = (shown.firstOrNull()?.first ?: windows.firstOrNull()?.first)?.let { Rect().also(it::getBoundsInScreen) }?.takeUnless { it.isEmpty }
        Read(ids.assign(pkg, elements, appTruncated, systemTruncated), nodes, bounds)
    } }

    internal fun walk(n: AccessibilityNodeInfo, depth: Int, system: Boolean, nodes: MutableList<AccessibilityNodeInfo>, elements: MutableList<UiElement>): Boolean {
        if (!n.isVisibleToUser) return false
        val interesting = n.isPassword || !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
        if (depth >= 40 || elements.size >= 1500) return interesting || n.childCount > 0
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
            elements += UiElement(n.className?.toString()?.substringAfterLast('.') ?: "View", null, null,
                n.viewIdResourceName?.substringAfter(":id/"), bounds.centerX(), bounds.centerY(), depth, flags, n.isEditable, system).withNodeContent(n, bounds)
        }
        var truncated = false
        for (i in 0 until n.childCount) n.getChild(i)?.let {
            if (walk(it, depth + 1, system, nodes, elements)) {
                if (elements.size >= 1500) return true
                truncated = true
            }
        }
        return truncated
    }

    private fun index(session: String, display: Int, args: JSONObject, r: Read): Int? {
        val id = args.optString("node").trim().takeIf { it.isNotBlank() }
        if (id != null && ScreenNodeId.isText(StableIds.normalize(id))) error("Unknown text id $id; privileged screen has no text recognition ids")
        if (id != null && !ScreenNodeId.isElement(StableIds.normalize(id))) {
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
        return r.frame.textIndex(text) ?: error("No matching text; call screen_read again")
    }

    private fun command(cmd: String) {
        val output = exec(cmd, 15_000)
        check(output.substringBefore('\n') == "0") { output.substringAfter('\n').take(1000) }
    }

    fun invoke(method: String, raw: String, session: String, display: Int): String {
        var sent: Boolean? = false
        return try {
            val args = JSONObject(raw)
            val client = args.optBoolean("_frame")
            val previous = synchronized(uiLock) { views["$session|$display"]?.latest }
            var before = read(session, display)
            if (client && method == "screen_read") {
                // Keep large trees below the Binder transaction limit without splitting a live snapshot.
                val bytes = ByteArrayOutputStream()
                GZIPOutputStream(bytes).use { it.write(Json.encodeToString(before.frame).toByteArray()) }
                return JSONObject().put("ok", true).put("frame", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)).toString()
            }
            if (method == "screen_wait") {
                val waitText = args.optString("text").trim().takeIf { it.isNotEmpty() }
                val waitPkg = args.optString("package").trim().takeIf { it.isNotEmpty() }
                require(waitText != null || waitPkg != null) { "Give text and/or package" }
                val until = SystemClock.elapsedRealtime() + args.optInt("timeoutMs", 10000).coerceIn(500, 30000)
                while (true) {
                    val found = waitText == null || before.frame.elements.any { it.containsText(waitText) }
                    val textOk = waitText == null || if (args.optBoolean("gone")) !found else found
                    if (textOk && (waitPkg == null || before.frame.packageName == waitPkg) && SystemClock.elapsedRealtime() <= until) break
                    if (SystemClock.elapsedRealtime() >= until) return result(before, "Timed out waiting").put("ok", false).put("code", "wait_timeout").toString()
                    Thread.sleep(500); before = read(session, display)
                }
            }
            if (method == "screen_read" || method == "screen_wait") result(before, "Screen ($display)").toString()
            else {
                var tapLabel: String? = null
                var tapX = 0
                var tapY = 0
                synchronized(uiLock) {
                    if (client) {
                        check(previous != null && previous.seq == args.getInt("_seq") && previous.pageVersion == args.getLong("_page") &&
                            before.frame.seq == previous.seq + 1 && previous.sameLayout(before.frame)) { "Screen changed before dispatch; read again" }
                    }
                    check(views.getValue("$session|$display").latest === before.frame) { "Screen expired; read again" }
                }
                fun setterResult(title: String): String {
                    if (client) return JSONObject().put("ok", true).put("text", title).put("action_sent", true).toString()
                    val after = read(session, display)
                    return result(after, title).put("unchanged", before.frame.fingerprint == after.frame.fingerprint).toString()
                }
                if (method == "screen_set_datetime") {
                    val port = DatetimeNodePort({ read(session, display).nodes }, uiLock)
                    val outcome = runBlocking { DatetimeSetter(port).set(args.getString("datetime"), args.optBoolean("confirm", false)) }
                    if (outcome.code != null) return JSONObject().put("ok", false).put("code", outcome.code).put("text", outcome.reason).toString()
                    return setterResult("Datetime set: ${outcome.actual}")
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
                    return setterResult("List selected value: ${outcome.actual}")
                }
                synchronized(uiLock) {
                    check(views.getValue("$session|$display").latest === before.frame) { "Screen expired; read again" }
                    when (method) {
                        "screen_tap" -> {
                            val i = index(session, display, args, before)
                            if (i != null) check(before.nodes[i].matches(before.frame.elements[i])) { "Tap target expired; read again" }
                            val x = i?.let { before.frame.elements[it].x } ?: args.getInt("x")
                            val y = i?.let { before.frame.elements[it].y } ?: args.getInt("y")
                            tapLabel = i?.let { before.frame.elements[it].label }
                            tapX = x; tapY = y
                            require(x >= 0 && y >= 0)
                            sent = null
                            command(if (args.optString("kind") == "long") "input -d $display swipe $x $y $x $y 700" else "input -d $display tap $x $y")
                        }
                        "screen_swipe" -> {
                            val xy = listOf("x1", "y1", "x2", "y2").map { args.getInt(it) }
                            require(xy.all { it >= 0 })
                            sent = null
                            command("input -d $display swipe ${xy.joinToString(" ")} ${args.optInt("durationMs", 300).coerceIn(50, 5000)}")
                        }
                        "screen_scroll" -> {
                            val i = index(session, display, args, before)
                            if (i != null) check(before.nodes[i].matches(before.frame.elements[i])) { "Scroll target expired" }
                            val node = if (i != null) ListNodePort.container(before.nodes[i]) else before.nodes.firstOrNull { it.isScrollable }
                            val direction = args.getString("direction")
                            require(direction in listOf("down", "up", "left", "right"))
                            val action = if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                            sent = null
                            if (node == null || !node.performAction(action)) {
                                if (i != null) return JSONObject().put("ok", false).put("code", "scroll_failed")
                                    .put("text", "The selected element cannot scroll in that direction").toString()
                                val b = before.bounds ?: error("No visible window bounds for scrolling")
                                val x1 = if (direction == "left") b.left + b.width() / 4 else if (direction == "right") b.right - b.width() / 4 else b.centerX()
                                val x2 = if (direction == "left") b.right - b.width() / 4 else if (direction == "right") b.left + b.width() / 4 else b.centerX()
                                val y1 = if (direction == "up") b.top + b.height() / 4 else if (direction == "down") b.bottom - b.height() / 4 else b.centerY()
                                val y2 = if (direction == "up") b.bottom - b.height() / 4 else if (direction == "down") b.top + b.height() / 4 else b.centerY()
                                sent = null
                                command("input -d $display swipe $x1 $y1 $x2 $y2 300")
                            }
                        }
                        "screen_type" -> {
                            val i = index(session, display, JSONObject().apply { if (args.has("node")) put("node", args.getString("node")) }, before)
                            val node = i?.let { before.nodes[it] } ?: before.nodes.firstOrNull { it.isEditable && it.isFocused }
                            check(node != null && node.isEditable && node.matches(before.frame.elements[before.nodes.indexOf(node)])) { "No editable field is focused; tap the field first" }
                            if (i != null && !node.isFocused && !args.optBoolean("_batch")) {
                                val element = before.frame.elements[i]
                                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                                Thread.sleep(150)
                                if (node.matches(element) && !node.isFocused) {
                                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    Thread.sleep(150)
                                }
                                if (!node.matches(element) || !node.isFocused) return JSONObject().put("ok", false)
                                    .put("code", "focus_failed").put("text", "The target field did not receive focus").toString()
                            }
                            val text = args.getString("text")
                            require(!args.optBoolean("append") || !node.isPassword) { "Cannot append to a hidden value" }
                            require(!args.optBoolean("submit") || node.isFocused) { "Focus the field before submitting" }
                            val value = if (args.optBoolean("append")) node.actualText().orEmpty() + text else text
                            sent = null
                            check(node.setOnce(value)) { "Input not acknowledged; verify before continuing" }
                            sent = true
                            if (args.optBoolean("submit")) {
                                check(node.refresh() && node.isFocused && node.actualText() == value) { "Input sent; submission withheld" }
                                command("input -d $display keyevent 66")
                            }
                        }
                        "screen_key" -> {
                            val key = args.getString("key")
                            require(display == 0 || key in listOf("enter", "search", "delete", "back", "home")) { "This key is only supported on the main screen (screen: \"main\")" }
                            sent = null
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
                    }
                    sent = true
                }
                var title = if (method == "screen_tap") tapLabel?.let { "Tapped [$it]" } ?: "Tapped at $tapX,$tapY"
                    else "Action sent; verify the screen below"
                if (client) return JSONObject().put("ok", true).put("text", title).put("action_sent", true).toString()
                Thread.sleep(400)
                val after = read(session, display)
                if (before.frame.packageName != null && after.frame.packageName != null && after.frame.packageName != before.frame.packageName) {
                    title += "\nEffect: switched to ${after.frame.packageName} (${after.frame.packageName})."
                }
                result(after, title, fullTree = method == "screen_scroll").put("unchanged", before.frame.fingerprint == after.frame.fingerprint).toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("action_sent", sent ?: JSONObject.NULL)
                .put("text", e.cause?.message ?: e.message ?: e.javaClass.simpleName).toString()
        }
    }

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
