package io.github.mam15mon.dsh.core.capability.tools

import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.core.capability.*
import io.github.mam15mon.dsh.core.diagnostics.ScreenTraceLog
import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import io.github.mam15mon.dsh.nativeextra.PhoneShell
import io.github.mam15mon.dsh.core.session.SessionStore
import io.github.mam15mon.dsh.core.session.TakeoverAnswer
import io.github.mam15mon.dsh.service.DshAccessibilityService
import io.github.mam15mon.dsh.service.ScreenSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.hypot
import kotlin.time.measureTimedValue

/**
 * Reading and operating a screen through the accessibility service (Shizuku `input` as fallback):
 * the conversation's agent screen when it has one (AgentScreen), else the user's screen. Element ids
 * are stable across reads, reads after an action only send what changed, and every action reports
 * its measured effect (docs/AGENT-SCREEN-V2.md §3).
 */
@Singleton
class ScreenTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizuku: PhoneShell,
    private val privileged: io.github.mam15mon.dsh.nativeextra.PrivilegedScreen,
    private val textInput: TextInput,
    private val sessions: dagger.Lazy<SessionStore>,
    private val agent: AgentScreen,
    private val ocr: ScreenOcr,
    private val knowledge: AppKnowledge,
    private val guard: ActionGuard,
    private val screenTrace: ScreenTraceLog,
) : ToolSet {
    /** What the model has seen of one screen of one conversation. */
    private class View {
        val ids = StableIds()
        val state = ScreenState()
        @Volatile var lastPackage: String? = null
    }
    private val views = ConcurrentHashMap<String, View>()
    private fun view(call: CallContext, d: Int): View {
        if (views.size > 32) {
            val active = agent.displays.value.values
            views.keys.removeIf { key ->
                val display = key.substringAfterLast('|').toIntOrNull()
                display != null && display != Display.DEFAULT_DISPLAY && display !in active
            }
        }
        return views.getOrPut("${call.sessionId.substringBefore('/')}|$d") { View() }
    }

    /** A live snapshot with stable ids assigned. */
    private class Read(val snap: ScreenSnapshot, val frame: Frame)

    private fun svc() = DshAccessibilityService.instance ?: throw PermissionMissingException("Accessibility service (DSH screen control)")

    private fun read(call: CallContext, d: Int): Read {
        val snap = svc().snapshot(d)
        return Read(snap, view(call, d).ids.assign(snap.packageName, snap.elements))
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        repeat(6) {
            val c = cur ?: return null
            if (c.isClickable) return c
            cur = c.parent
        }
        return null
    }

    private fun canWrite(call: CallContext, t: ScreenTarget): Boolean =
        (!t.agent || agent.current(call.sessionId) == t.displayId) &&
            (!t.agent && call.boundDisplayId == null || !agent.userTookOver(call.sessionId))

    private suspend fun settle() = delay(400)

    private fun metrics(displayId: Int): DisplayMetrics = DisplayMetrics().also { m ->
        val dm = context.getSystemService(DisplayManager::class.java)
        val d = dm.getDisplay(displayId) ?: throw InvalidArgsException("Display unavailable")
        @Suppress("DEPRECATION") d.getRealMetrics(m)
    }

    private fun where(t: ScreenTarget) = if (t.agent) "agent screen" else "user's screen"

    private fun info(t: ScreenTarget) = metrics(t.displayId).let { ScreenInfo(t.displayId, it.widthPixels, it.heightPixels) }

    private suspend fun screenTasks() = if (shizuku.available) agent.tasks() else emptyList()

    private suspend fun recognize(args: JsonObject, t: ScreenTarget, frame: Frame) = ocr.observe(args, frame, screenTrace) {
        screenshot(t)?.also { if (isBlank(it)) { it.recycle(); error("Protected screen") } }
    }

    private suspend fun observe(call: CallContext, t: ScreenTarget, request: ScreenRequest): ToolResult {
        if (t.agent && agent.showsProtected(t.displayId)) return protectedScreen(call, t, request.name)
        var last: Frame? = null
        val (result, duration) = measureTimedValue {
            view(call, t.displayId).state.observe(request, info(t),
                { read(call, t.displayId).frame.also { last = it } }, { recognize(request.args, t, it) }, ::screenTasks)
        }
        screenTrace.recordStep(if (request.wait) "page_load" else "read", duration.inWholeMilliseconds,
            "${request.name} display=${t.displayId} · ${result.errorCode ?: "ok"}")
        if (call.boundDisplayId != null && request.read) call.batchFrame = last
        val notice = last?.let { visit(call, t, it) }.orEmpty()
        return if (notice.isBlank() || request.mode == "tree") result else result.appendText(notice)
    }

    /** First time in an app: its usage knowledge, if any. The agent screen also mutes apps that arrive on it. */
    private suspend fun visit(call: CallContext, t: ScreenTarget, f: Frame): String {
        val v = view(call, t.displayId)
        val pkg = f.packageName ?: return ""
        synchronized(v) {
            val prev = v.lastPackage
            if (pkg == prev) return ""
            v.lastPackage = pkg
            screenTrace.recordAppSwitch(prev, pkg, prev?.let(agent::label), agent.label(pkg), source = "screen_read")
        }
        if (t.agent) agent.mute(call.sessionId, pkg)
        return knowledge.firstVisitNotice(call.sessionId, pkg)?.let { "\n\n$it" } ?: ""
    }

    private suspend fun screenshot(t: ScreenTarget): Bitmap? {
        if (!t.agent) {
            if (shizuku.rootMode || (shizuku.available && DshAccessibilityService.instance == null)) return privileged.capture(t.displayId)
            DshAccessibilityService.instance?.let { return capture(it, t.displayId).bitmap }
        }
        val (bitmap, duration) = measureTimedValue {
            if (t.agent) agent.frame(t.displayId)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } else null
        }
        val detail = bitmap?.let { "${it.width}x${it.height}" } ?: "unavailable"
        screenTrace.recordStep("screenshot", duration.inWholeMilliseconds, "display=${t.displayId} · $detail")
        return bitmap
    }

    /** Accessibility screenshot, retried once when the previous one was less than a second ago. */
    private suspend fun capture(a11y: DshAccessibilityService, d: Int): DshAccessibilityService.Capture {
        val started = SystemClock.elapsedRealtime()
        var detail = "incomplete"
        try {
            var shot = a11y.capture(d)
            if (shot.bitmap == null && shot.errorCode == ERROR_INTERVAL_TOO_SHORT) {
                delay(1_100)
                shot = a11y.capture(d)
            }
            detail = shot.bitmap?.let { "${it.width}x${it.height}" } ?: "failed (${screenshotError(shot.errorCode)})"
            return shot
        } finally {
            screenTrace.recordStep("screenshot", SystemClock.elapsedRealtime() - started, "accessibility display=$d · $detail")
        }
    }

    private suspend fun after(
        call: CallContext, t: ScreenTarget, args: JsonObject, name: String, before: Frame, done: String, watch: AgentScreen.Watch? = null,
    ): ToolResult {
        return try {
            val info = info(t)
            var spill: String? = null
            val started = SystemClock.elapsedRealtime()
            val (frame, stable) = settledFrame(name) {
                if (watch != null) spill = agent.pullBack(call.sessionId, watch)
                read(call, t.displayId).frame
            }
            screenTrace.recordStep("page_load", SystemClock.elapsedRealtime() - started, "after $name display=${t.displayId}")
            if (t.agent && agent.showsProtected(t.displayId))
                return protectedScreen(call, t, "screen").prependText(info.action(null, true, null, null).toString())
            val effects = buildList {
                add(done)
                if (frame.packageName != null && frame.packageName != before.packageName)
                    add("Effect: switched to ${agent.label(frame.packageName)} (${frame.packageName}).")
                spill?.let(::add)
            }
            val result = view(call, t.displayId).state.result(ScreenRequest(name, args), info.copy(tasks = screenTasks()), frame,
                recognize(args, t, frame), before, effects.joinToString("\n"), stable && spill == null)
            val notice = visit(call, t, frame)
            if (notice.isBlank()) result else result.appendText(notice)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val receipt = ScreenInfo(t.displayId, null, null).action(null, true, null, null)
            ToolResult.error("verification_failed", "$receipt\nAction sent; read screen before continuing")
        }
    }

    private companion object {
        const val ERROR_INTERVAL_TOO_SHORT = 3 // AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        const val ERROR_SECURE_WINDOW = 6 /* AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34) */
        const val KINDS = "login, captcha, payment, secure_page, choose, other"
        fun screenshotError(code: Int?) = when (code) {
            null -> "screenshots need Android 11+"
            1 -> "internal error"; 2 -> "accessibility screenshots are not enabled for DSH (re-enable the DSH accessibility service)"
            ERROR_INTERVAL_TOO_SHORT -> "called too often; wait a second"
            4 -> "invalid display"; 5 -> "invalid window"
            else -> "error code $code"
        }

        /**
         * Before Android 14 a FLAG_SECURE window is captured as pure black. Dark UIs are near-black but not
         * uniformly zero, so require every sample on a fine grid to be (almost) exactly black.
         */
        fun isBlank(bmp: Bitmap): Boolean {
            for (y in 0 until 32) for (x in 0 until 32) {
                val p = bmp.getPixel(x * (bmp.width - 1) / 31, y * (bmp.height - 1) / 31)
                if ((p shr 16 and 0xff) + (p shr 8 and 0xff) + (p and 0xff) > 6) return false
            }
            return true
        }
    }

    /** A protected (FLAG_SECURE) page cannot be seen, so it is not operated blind: it goes to the user. */
    private suspend fun protectedScreen(call: CallContext, t: ScreenTarget, toolName: String): ToolResult {
        val pkg = DshAccessibilityService.instance?.snapshot(t.displayId)?.packageName ?: "this app"
        return takeover(call, t, toolName, "${agent.label(pkg)} 的当前页面禁止截图（支付、密码等安全页面），需要你在手机上完成这一步。", "secure_page",
            "The screen of $pkg is protected (screenshots are blocked)")
    }

    /**
     * Hands a step to the user (§2): card 我来处理 / 跳过; 我来处理 moves the agent screen's top task to
     * the user's screen (a step on the user's screen [t] is already in front of them); then 处理好了
     * (moved back, read again) / 我自己做完了 / 不做了. The agent screen is kept while the card waits;
     * a card that times out leaves the app with the user.
     */
    private suspend fun takeover(call: CallContext, t: ScreenTarget, toolName: String, reason: String, kind: String, why: String = "This step needs the user"): ToolResult {
        val sid = call.sessionId
        if (call.unattended || sid.isEmpty()) return ToolResult.error("needs_user",
            "$why ($reason). Automations cannot hand steps to the user; stop and report this.")
        val answer = agent.holding(sid) {
            try {
                call.waitFor("handle it on the phone") {
                    sessions.get().requestTakeover(sid, toolName, reason, kind) { t.agent && agent.handToUser(sid) != null }
                }
            } catch (e: CancellationException) {
                agent.leaveWithUser(sid)
                throw e
            }
        }
        return when (answer) {
            TakeoverAnswer.Skip, TakeoverAnswer.Start -> ToolResult.text("$why; the user skipped it (did not do it). Continue without it if you can; otherwise stop and summarize.")
            TakeoverAnswer.Abort -> { agent.leaveWithUser(sid); ToolResult.error("user_declined", "$why; the user chose not to do it. End this step and summarize.") }
            TakeoverAnswer.DoneByUser -> { agent.leaveWithUser(sid); ToolResult.text("$why; the user finished the task themselves on their screen. " +
                "Do not operate any more: only read the screen (screen: \"main\") to verify, then report.") }
            TakeoverAnswer.Handled -> {
                val back = agent.takeBack(sid)
                val now = agent.target(sid, if (t.agent) null else "main")
                settle()
                val screen = DshAccessibilityService.instance?.let { "\nScreen now — ${read(call, now.displayId).frame.render().take(6000)}" } ?: ""
                ToolResult.text("$why; the user handled it and tapped 处理好了." + (if (back) " The app is back on the agent screen." else "") +
                    " Continue from the screen below; do not ask them to repeat it.$screen")
            }
        }
    }

    private suspend fun shellKey(code: Int, d: Int): Boolean = shizuku.available && shizuku.exec("input -d $d keyevent $code").code == 0

    /** An element (or recognized text line) the model referred to by id or text. */
    private class Hit(val node: AccessibilityNodeInfo?, val x: Int, val y: Int, val label: String?, val note: String? = null)

    /** Resolves `node` (e…, t…, or a bare number) / `text` against the fresh read [r]. Null when neither was given. */
    private suspend fun locate(call: CallContext, t: ScreenTarget, args: JsonObject, r: Read, refresh: Boolean = true): Hit? {
        val key = args.optStr("node")?.trim()
        val id = key?.let(StableIds::normalize)
        val text = args.optStr("text")
        val v = view(call, t.displayId)
        suspend fun current(i: Int, note: String?): Hit {
            val node = r.snap.nodes[i]
            val element = r.frame.elements[i]
            if (node.matches(element)) return Hit(node, element.x, element.y, element.label, note)
            if (refresh && call.boundDisplayId == null) {
                val fresh = read(call, t.displayId)
                if (fresh.frame.pageVersion == r.frame.pageVersion && fresh.frame.packageName == r.frame.packageName) {
                    val original = JsonObject(mapOf("node" to kotlinx.serialization.json.JsonPrimitive(r.frame.ids[i])))
                    return locate(call, t, original, fresh, false) ?: throw InvalidArgsException("Target missing")
                }
            }
            throw InvalidArgsException("Target changed; call screen_read again")
        }
        if (key != null && id != null && !ScreenNodeId.isElement(id) && !ScreenNodeId.isText(id)) {
            if (key.removePrefix("#").isEmpty()) throw InvalidArgsException("Resource id is empty")
            val matches = r.snap.nodes.indices.filter { ScreenNodeId.matches(key, r.snap.nodes[it].viewIdResourceName) }
            if (matches.size != 1) throw InvalidArgsException("Resource id $key matched ${matches.size} elements; use a unique id")
            return current(matches.single(), null)
        }
        if (id != null && !id.startsWith("t")) {
            return when (val l = v.ids.resolve(id, r.frame)) {
                is StableIds.Lookup.Found -> current(l.index, null)
                is StableIds.Lookup.Relocated -> current(l.index, "$id relocated to ${l.newId}.")
                else -> throw InvalidArgsException("Stale or ambiguous node; call screen_read again")
            }
        }
        if (id == null) {
            if (text == null) return null
            r.frame.textIndex(text)?.let { return current(it, null) }
        }
        val line = v.state.freshLine(r.frame, id, text, recognize(ScreenOcr.forTarget(args), t, r.frame).lines)
        if (!read(call, t.displayId).frame.sameLayout(r.frame)) throw InvalidArgsException("Screen changed during OCR")
        return Hit(null, line.x, line.y, line.text)
    }

    /** The labelled element nearest to a coordinate tap (for pacing), within 80 px. */
    private fun labelAt(r: Read, x: Int, y: Int): String? = r.frame.elements.filter { it.label != null }
        .minByOrNull { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) }
        ?.takeIf { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) <= 80 }?.label

    /** A tap that reaches other people: an outward label on something tappable (a plain text label is not). */
    private fun outward(hit: Hit) = OutwardAction.matches(hit.label) && (hit.node == null || clickable(hit.node) != null)

    /**
     * Outward actions (send, post, follow…) in one app are spaced like a person would (§5). Waits
     * before the tap and returns the model-facing note, or null.
     */
    private suspend fun pace(call: CallContext, pkg: String?, hit: Hit): String? {
        if (pkg == null || !outward(hit)) return null
        val budget = call.deadlineMs - SystemClock.elapsedRealtime() - 15_000
        val wait = guard.pacing.waitBefore(pkg, SystemClock.elapsedRealtime()).coerceAtMost(budget.coerceAtLeast(0))
        if (wait < 1_000) return null
        delay(wait)
        return "Waited ${wait / 1000} s before this tap so the app does not take it for automation."
    }

    /** Every screen tool takes `screen`; acting on the agent screen stops while the user has taken it over. */
    private abstract inner class ScreenTool(name: String, risk: Risk, needsUnlock: Boolean, description: String, schema: SchemaBuilder.() -> Unit) :
        Tool(name, ToolGroup.Screen, risk, needsUnlock, description, {
            schema()
            string("screen", "", enum = listOf("agent", "main"))
            if (name != "phone_watch" && name != "screen_capture") {
                val read = name == "screen_read"
                string("return_mode", "", enum = if (read) listOf("full", "tree") else listOf("diff", "full"))
                int("max_nodes", "")
                bool("include_system_ui", "")
                bool("ocr", "")
                if (read) {
                    obj("ocr_region", "left,top,right,bottom")
                    int("ocrX", "All four in px")
                    int("ocrY", "")
                    int("ocrWidth", "")
                    int("ocrHeight", "")
                }
                if (!read) {
                    bool("include_unchanged", "")
                    obj("expect", "text,editable,resource_id")
                }
            }
        }) {
        abstract suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult

        override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
            if (name == "screen_read") args.ocrRegion()
            val initial = agent.current(call.sessionId)
            val t = agent.target(call.sessionId, args.optStr("screen"))
            val action = risk == Risk.write || name == "screen_wait"
            val tree = name == "screen_read" && args.str("return_mode") == "tree"
            val result = try {
                if (action || name == "screen_read") ScreenRequest(name, args)
                if (call.boundDisplayId != null && name == "screen_type" &&
                    (args.optStr("node")?.matches(Regex("e[1-9][0-9]*")) != true ||
                        args.bool("append") == true || args.bool("submit") == true))
                    throw InvalidArgsException("Batch input requires a single node replacement")
                if (!screenBound(args.optStr("screen"), initial, t, agent.current(call.sessionId), call.boundDisplayId))
                    ToolResult.error("screen_changed", "Requested display no longer available")
                else dispatch(args, call, t, tree)
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidArgsException) {
                ToolResult.error("invalid_args", e.message ?: "Invalid screen arguments")
            } catch (e: PermissionMissingException) {
                throw e
            } catch (_: Exception) {
                ToolResult.error("screen_failed", "Screen unavailable; verify before continuing")
            }
            val text = (result.content.firstOrNull() as? Content.Text)?.text
            if (tree && result.ok && text?.startsWith("{") != true)
                return ToolResult.error("screen_unavailable", text ?: "Tree unavailable")
            if (action && text?.startsWith("{\"action_sent\":") != true) {
                val sent = if (result.errorCode in listOf("invalid_args", "screen_changed", "agent_display_off", "user_took_over", "no_focus")) false else null
                return result.prependText(ScreenInfo(call.boundDisplayId ?: t.displayId, null, null).action(null, sent, null, null).toString())
            }
            return result
        }

        private suspend fun dispatch(args: JsonObject, call: CallContext, t: ScreenTarget, tree: Boolean): ToolResult {
            t.off?.let { return ToolResult.error("agent_display_off", it) }
            if (t.agent && risk == Risk.write && agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
            if ((t.agent || call.boundDisplayId != null) && risk != Risk.read && agent.userTookOver(call.sessionId)) return ToolResult.error("user_took_over",
                "The user took the app over from the agent screen and is using it on their own screen. Do not operate it; wait for their message or ask them.")
            val r = if (name != "phone_watch" && (shizuku.rootMode || (shizuku.available && DshAccessibilityService.instance == null))) {
                if (t.agent && name in setOf("screen_read", "screen_capture") && agent.showsProtected(t.displayId))
                    return protectedScreen(call, t, name)
                val watch = if (t.agent && risk == Risk.write) agent.watch(call.sessionId) else null
                val pr = privileged.invokeDetailed(name, args, call, t.displayId) {
                    canWrite(call, t)
                }
                var result = pr.toolResult
                if (t.agent && risk == Risk.write) {
                    val spill = agent.pullBack(call.sessionId, watch)
                    if (agent.showsProtected(t.displayId)) {
                        val meta = (result.content.firstOrNull() as? Content.Text)?.text?.substringBefore('\n')
                        return protectedScreen(call, t, name).prependText(meta ?: info(t).action(null, null, null, null).toString())
                    }
                    if (spill != null) result = result.appendText(spill)
                }
                pr.packageName?.let { pkg ->
                    val v = view(call, t.displayId)
                    if (pkg != v.lastPackage) {
                        v.lastPackage = pkg
                        if (t.agent) agent.mute(call.sessionId, pkg)
                        if (!tree) knowledge.firstVisitNotice(call.sessionId, pkg)?.let { result = result.appendText(it) }
                    }
                }
                result
            } else run(args, call, t)
            return t.note?.takeUnless { tree }?.let { r.appendText(it) } ?: r
        }
    }

    override val tools = listOf(
        object : ScreenTool("phone_watch", Risk.read, true,
            "Observe continuous screen changes as a timestamped keyframe storyboard image. Uses the same agent/main screen routing as screen_capture. For one current frame use screen_capture. Coordinates in the storyboard are thumbnails, not screen coordinates.", {
                int("seconds", "Duration 1-60 seconds, default 10")
                int("fps", "Samples per second 1-3, default 2")
                int("maxFrames", "Maximum retained frames 2-24, default 12")
                int("threshold", "Mean pixel difference 0-255, default 8")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val seconds = (args.int("seconds") ?: 10).coerceIn(1, 60)
                val fps = (args.int("fps") ?: 2).coerceIn(1, 3)
                val cap = (args.int("maxFrames") ?: 12).coerceIn(2, 24)
                val threshold = (args.int("threshold") ?: 8).coerceIn(0, 255)
                val frames = ArrayList<Pair<Long, Bitmap>>()
                var previous: IntArray? = null
                val started = SystemClock.elapsedRealtime()
                var sampled = 0
                try {
                    val end = started + seconds * 1000L
                    var next = started
                    while (SystemClock.elapsedRealtime() <= end) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (t.agent && agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
                        val shot = screenshot(t) ?: throw IllegalStateException("Screen capture unavailable")
                        val thumb = Bitmap.createScaledBitmap(shot, 360, (shot.height * 360f / shot.width).toInt().coerceAtLeast(1), true)
                        if (thumb !== shot) shot.recycle()
                        val tiny = Bitmap.createScaledBitmap(thumb, 32, 32, false)
                        val pixels = IntArray(1024)
                        tiny.getPixels(pixels, 0, 32, 0, 0, 32, 32)
                        tiny.recycle()
                        val old = previous
                        val difference = if (old == null) 255 else pixels.indices.sumOf { i ->
                            kotlin.math.abs(android.graphics.Color.red(pixels[i]) - android.graphics.Color.red(old[i])) +
                            kotlin.math.abs(android.graphics.Color.green(pixels[i]) - android.graphics.Color.green(old[i])) +
                            kotlin.math.abs(android.graphics.Color.blue(pixels[i]) - android.graphics.Color.blue(old[i]))
                        } / (1024 * 3)
                        sampled++
                        val elapsed = SystemClock.elapsedRealtime() - started
                        if (old == null || difference >= threshold || SystemClock.elapsedRealtime() >= end) {
                            if (frames.size == cap) frames.removeAt(1).second.recycle()
                            frames.add(elapsed to thumb)
                            previous = pixels
                        } else thumb.recycle()
                        next += 1000L / fps
                        val remaining = minOf(next, end) - SystemClock.elapsedRealtime()
                        if (remaining > 0) delay(remaining)
                    }
                    check(frames.isNotEmpty()) { "No frames captured" }
                    val cols = minOf(3, frames.size)
                    val cellHeight = frames.maxOf { it.second.height } + 32
                    val board = Bitmap.createBitmap(cols * 360, ((frames.size + cols - 1) / cols) * cellHeight, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = android.graphics.Canvas(board)
                        canvas.drawColor(android.graphics.Color.BLACK)
                        val paint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE; textSize = 20f; isAntiAlias = true }
                        frames.forEachIndexed { i, (time, image) ->
                            val x = (i % cols) * 360f; val y = (i / cols) * cellHeight.toFloat()
                            canvas.drawText("${time / 1000.0}s", x + 8, y + 24, paint)
                            canvas.drawBitmap(image, x, y + 32, null)
                        }
                        val bytes = java.io.ByteArrayOutputStream().use { out -> board.compress(Bitmap.CompressFormat.JPEG, 82, out); out.toByteArray() }
                        return ToolResult.image("image/jpeg", Base64.encodeToString(bytes, Base64.NO_WRAP),
                            "${where(t)}: sampled $sampled frames over ${(SystemClock.elapsedRealtime() - started) / 1000.0}s; retained ${frames.size} keyframes. Times are actual capture times. Use a fresh screen_capture for tap coordinates.")
                    } finally { board.recycle() }
                } finally { frames.forEach { it.second.recycle() } }
            }
        },

        object : ScreenTool("screen_read", Risk.read, true,
            "Read [e12] nodes or [t1] recognized lines in screen pixels. Use tree for JSON, full for text. " +
                "Tap by id. OCR is automatic on sparse pages unless disabled.", {}) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget) =
                observe(call, t, ScreenRequest(name, args))
        },
        object : ScreenTool("screen_capture", Risk.read, true,
            "Screenshot of the screen as an image. Use only when screen_read is not enough (images, canvas, games). " +
                "The image is downscaled; the caption gives the factor to convert image pixels to the screen pixels that screen_tap/screen_swipe take.", {}) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val bmp = if (t.agent) {
                    if (agent.showsProtected(d)) return protectedScreen(call, t, name)
                    screenshot(t) ?: throw IllegalStateException("No frame from the agent screen yet; wait a moment and retry")
                } else {
                    val shot = capture(svc(), d)
                    if (shot.errorCode == ERROR_SECURE_WINDOW) return protectedScreen(call, t, name)
                    val b = shot.bitmap ?: throw IllegalStateException("Screenshot failed: ${screenshotError(shot.errorCode)}")
                    val interactive = context.getSystemService(PowerManager::class.java).isInteractive
                    if (Build.VERSION.SDK_INT < 34 && interactive && isBlank(b)) return protectedScreen(call, t, name)
                    b
                }
                val img = Images.encode(bmp)
                val k = bmp.width.toFloat() / img.width
                val caption = (if (img.width == bmp.width) "image ${img.width}x${img.height} = screen pixels"
                    else "image ${img.width}x${img.height} = screen ${bmp.width}x${bmp.height} scaled ${"%.3f".format(1 / k)}. " +
                        "screen_tap/screen_swipe take SCREEN pixels: multiply image coordinates by ${"%.3f".format(k)}.") + " (${where(t)})"
                return ToolResult.image(Images.MIME, Base64.encodeToString(img.bytes, Base64.NO_WRAP), caption)
            }
        },
        object : ScreenTool("screen_tap", Risk.write, true,
            "Tap by node, unique text or screen pixels. Verify expected_result before repeating.", {
                string("node", "Element id from the latest screen read (e12) or recognized text id (t3)")
                string("text", "Visible text/description of the element to tap")
                number("x", "X in screen pixels"); number("y", "Y in screen pixels")
                string("kind", "Tap kind", enum = listOf("tap", "long"))
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val long = args.str("kind") == "long"
                val px = args.int("x"); val py = args.int("y")
                suspend fun target(r: Read) = locate(call, t, args, r) ?: run {
                    val x = px ?: throw InvalidArgsException("Give node, text, or x/y")
                    val y = py ?: throw InvalidArgsException("missing y")
                    Hit(null, x, y, labelAt(r, x, y))
                }
                var r = read(call, d)
                var hit = target(r)
                // The wait can be long: find the target again on the screen as it is after it.
                val paced = pace(call, r.frame.packageName, hit)?.also {
                    val fresh = read(call, d)
                    if (!r.frame.sameLayout(fresh.frame)) throw InvalidArgsException("Screen changed during wait; read again")
                    r = fresh
                    hit = target(r)
                }
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                call.checkBatchFrame(r.frame)
                if (!canWrite(call, t)) return ToolResult.error("user_took_over", "User took over")
                val c = hit.node?.let(::clickable)
                val tapped = if (c != null && (!long || c.isLongClickable)) {
                    c.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK)
                } else tapAt(hit.x.toFloat(), hit.y.toFloat(), long, d)
                if (!tapped) return ToolResult.error("tap_failed", "Tap not acknowledged; verify before continuing")
                val done = hit.label?.let { "Tapped [$it]" } ?: "Tapped at ${hit.x},${hit.y}"
                if (outward(hit)) r.frame.packageName?.let { guard.pacing.noteDone(it, SystemClock.elapsedRealtime()) }
                return after(call, t, args, name, r.frame, listOfNotNull(paced, hit.note, done).joinToString("\n"), watch)
            }

            private suspend fun tapAt(x: Float, y: Float, long: Boolean, d: Int): Boolean {
                val a11y = DshAccessibilityService.instance
                return if (a11y != null) a11y.tap(x, y, if (long) 700 else 60, d)
                else if (shizuku.available) shizuku.exec(if (long) "input -d $d swipe ${x.toInt()} ${y.toInt()} ${x.toInt()} ${y.toInt()} 700"
                    else "input -d $d tap ${x.toInt()} ${y.toInt()}").code == 0
                else throw PermissionMissingException("Accessibility service (DSH screen control)")
            }
        },
        object : ScreenTool("screen_type", Risk.write, true,
            "Replace text in an editable field or the focused input. Verify the result before continuing.", {
                string("text", "Text to enter", required = true)
                string("node", "Editable element id from the latest screen read (default: focused field)")
                bool("append", "Append instead of replacing")
                bool("submit", "Press Enter/Search afterwards (for search boxes without a button)")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val r = read(call, d)
                val hit = locate(call, t, args.only("node", "ocr", "ocr_region"), r)
                if (hit != null && hit.node?.isEditable != true) throw InvalidArgsException("Target is not editable")
                val text = args.reqStr("text")
                val append = args.bool("append") == true
                val focused = if (hit == null) focusedInput(d, r) else null
                // Without a field id, typing goes to whatever holds input focus: with no focused field and no
                // keyboard showing, the text would go nowhere (or be pasted somewhere), so do not try.
                if (hit == null && focused?.isEditable != true && !svc().imeShown(d)) return ToolResult.error("no_focus",
                    "No input field has focus on this screen and no keyboard is showing, so nothing was typed. " +
                        "Tap the field first (screen_tap), or pass its id as node, then call screen_type again.")
                val target = hit?.node ?: focused
                if (hit != null && call.boundDisplayId == null) {
                    val node = hit.node ?: return ToolResult.error("focus_failed", "The target has no focusable node")
                    if (!node.isFocused) {
                        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        delay(150)
                        if (!node.refresh()) return ToolResult.error("focus_failed", "Target expired")
                        if (!node.isFocused) {
                            clickable(node)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            delay(150)
                        }
                        if (!node.refresh() || !node.isFocused) return ToolResult.error("focus_failed", "The target field did not receive focus")
                    }
                }
                val before = target?.takeUnless { it.isPassword }?.let { TextInput.shownText(it) }
                if (hit != null) {
                    val field = hit.node ?: throw InvalidArgsException("Missing editable field")
                    if (append && field.isPassword) throw InvalidArgsException("Cannot append to a hidden value")
                    if (args.bool("submit") == true && !field.isFocused) return ToolResult.error("no_focus", "Focus the field before submitting")
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    call.checkBatchFrame(r.frame)
                    if (!canWrite(call, t))
                        return ToolResult.error("user_took_over", "Display unavailable or taken over")
                    val value = if (append) before.orEmpty() + text else text
                    if (!field.setOnce(value)) return ToolResult.error("input_failed", "Input not acknowledged; verify before continuing")
                    if (args.bool("submit") == true && (!field.refresh() || !field.isFocused || field.actualText() != value ||
                            pressEnter(false, d, r) == null))
                        return ToolResult.error("submit_failed", "Input sent; submission unconfirmed")
                            .prependText(info(t).action(null, true, null, null).toString())
                    return after(call, t, args, name, r.frame, "Input sent", if (t.agent) agent.watch(call.sessionId) else null)
                }
                val out = textInput.type(svc(), target, text, append, d)
                    ?: return ToolResult.error("input_failed", if (target == null) "No focused input field; tap the field first, then call screen_type again."
                        else "The field did not accept text by any method (set text, keyboard, Shizuku, paste). Tap the field and retry, or ask the user to type it.")
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                // Read back the field that received the text (the focused one when no field was known beforehand).
                val shown = out.fieldText ?: if (target == null) focusedInput(d, read(call, d))?.takeIf { it.isEditable && !it.isPassword }?.let { TextInput.shownText(it) } else null
                val expected = if (append) (before.orEmpty() + text) else text
                val readBack = shown?.let { s ->
                    "; the field now shows: \"${s.take(300)}\"" + if (TextInput.differs(expected, s))
                        " — this differs from the requested text (the field may have rejected, reformatted or truncated it, or kept old text); check and correct it" else ""
                } ?: ""
                val submitted = if (args.bool("submit") == true) " and pressed " + (pressEnter(false, d, r) ?: "Enter (failed: no method worked)") else ""
                return after(call, t, args, name, r.frame, listOfNotNull(hit?.note, "Entered text (${out.method})$submitted$readBack").joinToString("\n"), watch)
            }

            private fun focusedInput(d: Int, r: Read): AccessibilityNodeInfo? =
                if (d == Display.DEFAULT_DISPLAY) svc().findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                else r.snap.nodes.firstOrNull { it.isEditable && it.isFocused }
        },
        object : ScreenTool("screen_set_wheel", Risk.write, true,
            "Set one picker wheel by node or displayed value id (e12/t3). Returns the observed value or failure.", {
                string("node", "Id of the wheel or of the value it currently shows (e12 / t3)", required = true)
                string("value", "Target value as shown on the wheel", required = true)
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                if (t.agent && agent.showsProtected(d)) return protectedScreen(call, t, name)
                val value = args.reqStr("value").trim().ifEmpty { throw InvalidArgsException("value is empty") }
                val r = read(call, d)
                val hit = locate(call, t, args.only("node", "ocr", "ocr_region"), r) ?: throw InvalidArgsException("Give node: the id of the wheel or of the value it shows (call screen_read first)")
                val (x, y) = hit.node?.let { n -> Rect().also(n::getBoundsInScreen).let { it.centerX() to it.centerY() } } ?: (hit.x to hit.y)
                val m = metrics(d)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val setter = WheelSetter(svc(), d, m.heightPixels, m.density) {
                    if (args.bool("ocr") == false) null else recognize(ScreenOcr.forTarget(args),
                        t, read(call, d).frame).lines
                }
                return when (val out = setter.set(hit.node, x, y, value)) {
                    is WheelSetter.Done -> after(call, t, args, name, r.frame, listOfNotNull(hit.note,
                        "Wheel set: value \"${out.value}\" (from \"${out.from}\", ${out.attempts} attempts, method ${out.method})").joinToString("\n"), watch)
                    is WheelSetter.Failed -> ToolResult.error(out.code, listOfNotNull(hit.note, out.message).joinToString("\n"))
                }
            }
        },
        object : ScreenTool("screen_set_datetime", Risk.write, true,
            "Set a date and time in the open picker; optionally confirm the picker.", {
                string("datetime", "Target YYYY-MM-DD HH:mm or YYYY-MM-DDTHH:mm", required = true)
                bool("confirm", "Confirm the picker after verification (default false)")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val r = read(call, t.displayId)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val port = DatetimeNodePort({ read(call, t.displayId).snap.nodes })
                val out = try {
                    DatetimeSetter(port).set(args.reqStr("datetime"), args.bool("confirm") == true)
                } catch (e: CancellationException) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        if (t.agent) agent.pullBack(call.sessionId, watch)
                        if (t.agent) agent.showsProtected(t.displayId)
                    }
                    throw e
                } catch (e: Exception) {
                    val spill = if (t.agent) agent.pullBack(call.sessionId, watch) else null
                    if (t.agent && agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
                    return ToolResult.error("datetime_readback_failed", listOfNotNull(e.message, spill).joinToString("\n"))
                }
                if (out.code != null) {
                    val spill = if (t.agent) agent.pullBack(call.sessionId, watch) else null
                    if (t.agent && agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
                    return ToolResult.error(out.code, listOfNotNull(out.reason, spill).joinToString("\n"))
                }
                return after(call, t, args, name, r.frame, "Datetime set: ${out.actual}", watch)
            }
        },
        object : ScreenTool("screen_set_list_value", Risk.write, true,
            "Select a visible or scrollable list value and verify the selected value.", {
                string("node", "Element id or resource id of the list or an item", required = true)
                string("value", "Target display text", required = true)
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val r = read(call, t.displayId)
                val hit = try { locate(call, t, args.only("node", "ocr"), r) } catch (e: InvalidArgsException) {
                    return ToolResult.error("list_not_found", e.message ?: "List not found")
                }
                val container = ListNodePort.container(hit?.node)
                    ?: return ToolResult.error("list_not_found", "No scrollable list found for the given node")
                val value = args.reqStr("value")
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ListValueSetter(ListNodePort(container), ListValueSetter.cycleHint(container.viewIdResourceName)).set(value) }
                if (out.code != null) return ToolResult.error(out.code, "${out.reason}; actual selected value: ${out.actual ?: "unknown"}")
                return after(call, t, args, name, r.frame, "List selected value: ${out.actual}", watch)
            }
        },
        object : ScreenTool("screen_swipe", Risk.write, true, "Swipe/drag from (x1,y1) to (x2,y2), in screen pixels.", {
            number("x1", "Start X (screen pixels)", required = true); number("y1", "Start Y (screen pixels)", required = true)
            number("x2", "End X (screen pixels)", required = true); number("y2", "End Y (screen pixels)", required = true)
            int("durationMs", "Default 300")
        }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                fun i(k: String) = args.int(k) ?: throw InvalidArgsException("missing $k")
                val before = read(call, d).frame
                val sent = svc().swipe(i("x1").toFloat(), i("y1").toFloat(), i("x2").toFloat(), i("y2").toFloat(), (args.int("durationMs") ?: 300).toLong().coerceIn(50, 5000), d)
                if (!sent) return ToolResult.error("swipe_failed", "Swipe not acknowledged")
                return after(call, t, args, name, before, "Swiped")
            }
        },
        object : ScreenTool("screen_scroll", Risk.write, true, "Scroll the screen or a scrollable element.", {
            string("direction", "Direction", required = true, enum = listOf("down", "up", "left", "right"))
            string("node", "Scrollable element id (optional)")
        }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val dir = args.reqStr("direction")
                val r = read(call, d)
                if (dir !in listOf("down", "up", "left", "right")) throw InvalidArgsException("Invalid direction")
                val hit = locate(call, t, args.only("node", "ocr", "ocr_region"), r)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val n = if (hit != null) ListNodePort.container(hit.node) else r.snap.nodes.firstOrNull { it.isScrollable }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                call.checkBatchFrame(r.frame)
                if (!canWrite(call, t)) return ToolResult.error("user_took_over", "User took over")
                val action = if (dir == "down" || dir == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (n == null || !n.performAction(action)) {
                    if (hit != null) return ToolResult.error("scroll_failed", "The selected element cannot scroll in that direction")
                    val m = metrics(d)
                    val cx = m.widthPixels / 2f; val cy = m.heightPixels / 2f
                    val dy = m.heightPixels * 0.3f; val dx = m.widthPixels * 0.3f
                    val ok = when (dir) {
                        "down" -> svc().swipe(cx, cy + dy, cx, cy - dy, 350, d)
                        "up" -> svc().swipe(cx, cy - dy, cx, cy + dy, 350, d)
                        "right" -> svc().swipe(cx + dx, cy, cx - dx, cy, 350, d)
                        else -> svc().swipe(cx - dx, cy, cx + dx, cy, 350, d)
                    }
                    if (!ok) return ToolResult.error("scroll_failed", "Scroll action and swipe failed")
                }
                return after(call, t, args, name, r.frame, "Scrolled $dir", watch)
            }
        },
        object : ScreenTool("screen_key", Risk.write, true,
            "Press a key. Agent screen supports enter/search/delete/back/home.", {
                string("key", "Key", required = true, enum = listOf("enter", "search", "delete", "back", "home", "recents", "notifications", "quick_settings", "lock_screen"))
        }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val key = args.reqStr("key")
                val d = t.displayId
                val r = read(call, d)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val done: String = when (key) {
                    "enter", "search" -> pressEnter(key == "search", d, r) ?: return ToolResult.error("failed",
                        "Could not press $key: the focused field takes no editor action and Shizuku is not available. Tap the on-screen search/send button instead (screen_read to find it).")
                    "delete" -> when {
                        d == Display.DEFAULT_DISPLAY && svc().deleteBackward() -> "Deleted one character"
                        shellKey(67, d) -> "Pressed delete (Shizuku)"
                        else -> return ToolResult.error("failed", "No focused text field to delete from.")
                    }
                    else -> {
                        val global = when (key) {
                            "back" -> GLOBAL_ACTION_BACK; "home" -> GLOBAL_ACTION_HOME; "recents" -> GLOBAL_ACTION_RECENTS
                            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS; "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
                            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                            else -> throw InvalidArgsException("Invalid key")
                        }
                        if (d != Display.DEFAULT_DISPLAY) {
                            val code = when (key) { "back" -> 4; "home" -> 3; else -> throw InvalidArgsException("'$key' only works on the user's screen (screen: \"main\")") }
                            if (!shellKey(code, d)) return ToolResult.error("shizuku_unavailable", "Keys on the agent screen need Shizuku.")
                            "Pressed $key"
                        } else if (svc().performGlobalAction(global)) "Pressed $key" else return ToolResult.error("failed", "Android refused '$key'.")
                    }
                }
                if (key == "lock_screen") return ToolResult.text(done).prependText(info(t).action(null, true, null, null).toString())
                return after(call, t, args, name, r.frame, done, watch)
            }
        },
        object : ScreenTool("screen_wait", Risk.read, true,
            "Wait for text, package or expect. Fails on timeout.", {
                string("text", "Visible text/description to wait for")
                string("package", "Wait until this app is in front")
                bool("gone", "Wait for the text to disappear instead")
                int("timeoutMs", "Default 10000, max 30000")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget) =
                observe(call, t, ScreenRequest(name, args))
        },
        object : Tool("hand_to_user", ToolGroup.Screen, Risk.read, false,
            "Hand the current step to the user when only they can or should do it: signing in, a captcha, a payment, a protected page, " +
                "or a choice that is theirs to make. The user sees a card with the reason; the app moves to their screen while they handle it " +
                "and comes back afterwards. Returns whether they handled it (then the screen is read again), finished the task themselves, skipped or stopped.", {
                string("reason", "What the user should do, in the user's language (shown to them), e.g. \"请登录你的淘宝账号\"", required = true)
                string("kind", "Kind of step", required = true, enum = KINDS.split(", "))
                screen()
            }, timeoutMs = ToolDescriptor.UNLOCK_TIMEOUT_MS) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult =
                takeover(call, agent.target(call.sessionId, args.optStr("screen")), name, args.reqStr("reason"), args.optStr("kind") ?: "other")
        },
    )

    private fun JsonObject.only(vararg keys: String) = JsonObject(filter { it.key in keys })

    /** Enter/Search in the focused field: accessibility IME action, DSH keyboard, then Shizuku keyevent. Returns how, or null. */
    private suspend fun pressEnter(search: Boolean, d: Int, r: Read): String? {
        if (d == Display.DEFAULT_DISPLAY) {
            if (DshAccessibilityService.instance?.pressImeAction(search) == true) return if (search) "Search" else "Enter"
        } else if (Build.VERSION.SDK_INT >= 30) {
            // The agent screen has its own focus: act on its focused field directly.
            val f = r.snap.nodes.firstOrNull { it.isEditable && it.isFocused }
            if (f != null && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return if (search) "Search" else "Enter"
        }
        if (shellKey(66, d)) return "Enter (Shizuku)"
        return null
    }
}
