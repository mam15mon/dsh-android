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
import io.github.mam15mon.dsh.core.capability.ActionGuard
import io.github.mam15mon.dsh.core.capability.ActionOutcome
import io.github.mam15mon.dsh.core.capability.AgentScreen
import io.github.mam15mon.dsh.core.capability.AppKnowledge
import io.github.mam15mon.dsh.core.capability.CallContext
import io.github.mam15mon.dsh.core.capability.Frame
import io.github.mam15mon.dsh.core.capability.InvalidArgsException
import io.github.mam15mon.dsh.core.capability.LimitNotice
import io.github.mam15mon.dsh.core.capability.OcrLine
import io.github.mam15mon.dsh.core.capability.OcrRegion
import io.github.mam15mon.dsh.core.capability.OutwardAction
import io.github.mam15mon.dsh.core.capability.PermissionMissingException
import io.github.mam15mon.dsh.core.capability.SchemaBuilder
import io.github.mam15mon.dsh.core.capability.ScreenDiff
import io.github.mam15mon.dsh.core.capability.ScreenOcr
import io.github.mam15mon.dsh.core.capability.ScreenTarget
import io.github.mam15mon.dsh.core.capability.StableIds
import io.github.mam15mon.dsh.core.capability.TextInput
import io.github.mam15mon.dsh.core.capability.Tool
import io.github.mam15mon.dsh.core.capability.ToolDescriptor
import io.github.mam15mon.dsh.core.capability.ToolResult
import io.github.mam15mon.dsh.core.capability.ToolSet
import io.github.mam15mon.dsh.core.capability.bool
import io.github.mam15mon.dsh.core.capability.int
import io.github.mam15mon.dsh.core.capability.ocrRegion
import io.github.mam15mon.dsh.core.capability.optStr
import io.github.mam15mon.dsh.core.capability.reqStr
import io.github.mam15mon.dsh.core.capability.str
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
        /** The last read sent to the model: the base of the next diff. */
        @Volatile var shown: Frame? = null
        @Volatile var reads = 0
        @Volatile var ocr: List<OcrLine> = emptyList()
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

    private suspend fun settle() = delay(400)

    private fun metrics(displayId: Int): DisplayMetrics = DisplayMetrics().also { m ->
        val dm = context.getSystemService(DisplayManager::class.java)
        val d = dm.getDisplay(displayId) ?: dm.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION") d.getRealMetrics(m)
    }

    private fun where(t: ScreenTarget) = if (t.agent) "agent screen" else "user's screen"

    private fun header(f: Frame, t: ScreenTarget, g: Int) = metrics(t.displayId).let {
        "App: ${f.packageName} · read #$g · ${where(t)} ${it.widthPixels}x${it.heightPixels} px"
    }

    private fun body(f: Frame, max: Int): String {
        val text = f.render().ifBlank { return "(no readable elements; try screen_capture, or screen_read with ocr: true)" }
        if (text.length <= max) return text
        val cut = text.lastIndexOf('\n', max).takeIf { it > 0 } ?: max
        val hidden = text.substring(cut).count { it == '\n' }
        return text.substring(0, cut) + "\n…(truncated: $hidden more elements; use screen_scroll or screen_read for the full list)"
    }

    /**
     * Sends [r] in full and makes it the base of the next diff. Adds recognized text when the tree
     * has too little ([forceOcr]: always), and app knowledge the first time the conversation is in an app.
     */
    private suspend fun full(call: CallContext, t: ScreenTarget, r: Read, max: Int, forceOcr: Boolean, region: OcrRegion? = null): String {
        val v = view(call, t.displayId)
        val g = ++v.reads
        if (r.frame.packageName != null || r.frame.elements.isNotEmpty()) v.shown = r.frame
        return "${header(r.frame, t, g)}\n${body(r.frame, max)}" + ocrSection(t, r.frame, v, forceOcr, region) + visit(call, t, r.frame)
    }

    /** Text recognition fallback (§3.3); also resets the `t` ids when not run. */
    private suspend fun ocrSection(t: ScreenTarget, f: Frame, v: View, forceOcr: Boolean, region: OcrRegion?): String {
        val force = forceOcr || region != null
        if (!force && f.readableCount >= ScreenOcr.SPARSE) { v.ocr = emptyList(); return "" }
        val (bmp, captureTime) = measureTimedValue { screenshot(t) }
        val captureSummary = "screenshot ${captureTime.inWholeMilliseconds}ms"
        if (bmp == null) {
            v.ocr = emptyList()
            return if (force) "\n(text recognition unavailable: no screenshot of this screen · $captureSummary)" else ""
        }
        if (isBlank(bmp)) {
            v.ocr = emptyList()
            return if (force) "\n(text recognition skipped: the page is protected · $captureSummary)" else ""
        }
        val (result, ocrTime) = recognize(bmp, region)
        val timing = "$captureSummary, ocr ${ocrTime.inWholeMilliseconds}ms"
        val lines = result.getOrElse {
            v.ocr = emptyList()
            if (it is InvalidArgsException || it is CancellationException) throw it
            return "\n(text recognition failed: ${it.message} · $timing)"
        }
        v.ocr = lines
        val title = "text recognized from the screenshot" + (region?.let { " (${it.label})" } ?: "")
        if (lines.isEmpty()) return "\n-- $title: none ($timing) --"
        return "\n-- $title (tap with node \"t<n>\" · $timing) --\n" + ScreenOcr.render(lines)
    }

    private suspend fun recognize(bitmap: Bitmap, region: OcrRegion? = null) = measureTimedValue { runCatching { ocr.read(bitmap, region) } }
        .also { (result, duration) ->
            val detail = result.getOrNull()?.let { "${it.size} lines" } ?: "failed"
            screenTrace.recordStep("ocr", duration.inWholeMilliseconds, region?.let { "${it.label} · $detail" } ?: detail)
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

    /**
     * The read after an action: effects (no change, rate-limit message, another app, an app pulled
     * back from the user's screen), then only the differences from the read the model last saw,
     * unless the page changed.
     */
    private suspend fun after(call: CallContext, t: ScreenTarget, before: Frame?, done: String, watch: AgentScreen.Watch? = null, fullTree: Boolean = false): ToolResult {
        val started = SystemClock.elapsedRealtime()
        val spill: String?
        val protected: Boolean
        val r = try {
            settle()
            spill = agent.pullBack(call.sessionId, watch)
            protected = t.agent && agent.showsProtected(t.displayId)
            if (protected || DshAccessibilityService.instance == null) null else read(call, t.displayId)
        } finally {
            screenTrace.recordStep("page_load", SystemClock.elapsedRealtime() - started, "after settle+read display=${t.displayId}")
        }
        if (protected) return protectedScreen(call, t, "screen")
        if (r == null) return ToolResult.text(done)
        val v = view(call, t.displayId)
        // A custom-drawn screen has (almost) no tree: whether it changed is judged by its recognized text.
        val sparse = r.frame.readableCount < ScreenOcr.SPARSE
        val textBefore = v.ocr.map { it.text }
        val shown = v.shown
        // Diffs leave out the status bar and shade: when the shade opened or closed, the full read shows it.
        val shade = before != null && before.systemUiChanged(r.frame)
        val screen = if (!fullTree && shown != null && !sparse && !shade) {
            val diff = ScreenDiff.of(shown, r.frame)
            if (diff.pageChanged) null
            else {
                val g = ++v.reads
                v.shown = r.frame
                val stale = if (v.ocr.isNotEmpty()) "\nText ids (t…) from earlier reads are no longer valid; use screen_read with ocr: true for new ones." else ""
                v.ocr = emptyList()
                (if (diff.empty) "Screen unchanged since read #${g - 1} (read #$g)."
                else "Screen now (read #$g) — changes since read #${g - 1}; everything else is unchanged:\n" + diff.render(shown, r.frame).trimEnd()) +
                    stale + visit(call, t, r.frame)
            }
        } else null
        val screenText = screen ?: "Screen now — ${full(call, t, r, if (fullTree) Int.MAX_VALUE else 6000, forceOcr = false)}"
        val noEffect = before != null && before.fingerprint == r.frame.fingerprint && !shade && spill == null &&
            (!sparse || (textBefore.isNotEmpty() && textBefore == v.ocr.map { it.text }))
        val effects = buildList {
            if (noEffect) add("Effect: nothing changed on screen.")
            LimitNotice.find(before, r.frame)?.let {
                add("Effect: the app says \"$it\" — it is limiting these actions. Stop repeating them and tell the user.")
            }
            if (before != null && r.frame.packageName != before.packageName && r.frame.packageName != null)
                add("Effect: switched to ${agent.label(r.frame.packageName)} (${r.frame.packageName}).")
            spill?.let(::add)
        }
        return ToolResult.text((listOf(done) + effects + screenText).joinToString("\n"))
            .withOutcome(if (noEffect) ActionOutcome.NoEffect else ActionOutcome.Effective, r.frame.fingerprint)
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
                val screen = DshAccessibilityService.instance?.let { "\nScreen now — ${full(call, now, read(call, now.displayId), 6000, forceOcr = false)}" } ?: ""
                ToolResult.text("$why; the user handled it and tapped 处理好了." + (if (back) " The app is back on the agent screen." else "") +
                    " Continue from the screen below; do not ask them to repeat it.$screen")
            }
        }
    }

    private suspend fun shellKey(code: Int, d: Int): Boolean = shizuku.available && shizuku.exec("input -d $d keyevent $code").code == 0

    /** An element (or recognized text line) the model referred to by id or text. */
    private class Hit(val node: AccessibilityNodeInfo?, val x: Int, val y: Int, val label: String?, val note: String? = null)

    /** Resolves `node` (e…, t…, or a bare number) / `text` against the fresh read [r]. Null when neither was given. */
    private fun locate(call: CallContext, d: Int, args: JsonObject, r: Read): Hit? {
        args.str("node")?.takeIf { it.isNotBlank() }?.let { raw ->
            val key = raw.trim()
            if (!ScreenNodeId.isElement(key) && !ScreenNodeId.isText(key)) {
                if (key.removePrefix("#").isEmpty()) throw InvalidArgsException("Resource id is empty")
                val matches = r.snap.nodes.indices.filter { ScreenNodeId.matches(key, r.snap.nodes[it].viewIdResourceName) }
                if (matches.size != 1) throw InvalidArgsException("Resource id $raw matched ${matches.size} elements; use a unique id")
                return hit(r, matches.single(), null)
            }
            val id = StableIds.normalize(raw)
            val v = view(call, d)
            if (id.startsWith("t")) {
                val line = id.drop(1).toIntOrNull()?.let { v.ocr.getOrNull(it - 1) }
                    ?: throw InvalidArgsException("Unknown text id $raw; call screen_read again (text ids come from text recognition)")
                return Hit(null, line.x, line.y, line.text)
            }
            return when (val l = v.ids.resolve(id, r.frame)) {
                is StableIds.Lookup.Found -> hit(r, l.index, null)
                is StableIds.Lookup.Relocated -> hit(r, l.index, "$id was gone; used the matching element now listed as ${l.newId}.")
                StableIds.Lookup.Gone -> throw InvalidArgsException("Element $id is no longer on screen (it changed or disappeared); call screen_read and use a current id.")
                StableIds.Lookup.Unknown -> throw InvalidArgsException("Unknown element id $raw; call screen_read first.")
            }
        }
        val text = args.str("text")?.takeIf { it.isNotBlank() } ?: return null
        val els = r.frame.elements
        val i = els.indexOfFirst { it.text == text || it.desc == text }.takeIf { it >= 0 }
            ?: els.indexOfFirst { (it.label ?: "").contains(text, ignoreCase = true) }.takeIf { it >= 0 }
        if (i != null) return hit(r, i, null)
        val line = view(call, d).ocr.firstOrNull { it.text.contains(text, ignoreCase = true) }
            ?: throw InvalidArgsException("No element with text '$text'; call screen_read")
        return Hit(null, line.x, line.y, line.text)
    }

    private fun hit(r: Read, i: Int, note: String?): Hit {
        val e = r.frame.elements[i]
        return Hit(r.snap.nodes[i], e.x, e.y, e.label, note)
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
            screen()
        }) {
        abstract suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult

        override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
            val t = agent.target(call.sessionId, args.optStr("screen"))
            t.off?.let { return ToolResult.error("agent_display_off", it) }
            if (t.agent && risk != Risk.read && agent.userTookOver(call.sessionId)) return ToolResult.error("user_took_over",
                "The user took the app over from the agent screen and is using it on their own screen. Do not operate it; wait for their message or ask them.")
            val r = if (name != "phone_watch" && (shizuku.rootMode || (shizuku.available && DshAccessibilityService.instance == null))) {
                if (t.agent && name in setOf("screen_read", "screen_capture") && agent.showsProtected(t.displayId))
                    return protectedScreen(call, t, name)
                val watch = if (t.agent && risk == Risk.write) agent.watch(call.sessionId) else null
                val pr = privileged.invokeDetailed(name, args, call, t.displayId)
                var result = pr.toolResult
                if (t.agent && risk == Risk.write) {
                    val spill = agent.pullBack(call.sessionId, watch)
                    if (agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
                    if (spill != null) result = result.appendText(spill)
                }
                pr.packageName?.let { pkg ->
                    val v = view(call, t.displayId)
                    if (pkg != v.lastPackage) {
                        v.lastPackage = pkg
                        if (t.agent) agent.mute(call.sessionId, pkg)
                        knowledge.firstVisitNotice(call.sessionId, pkg)?.let { result = result.appendText(it) }
                    }
                }
                result
            } else run(args, call, t)
            return t.note?.let { r.prependText(it) } ?: r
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
            "Read UI elements as [e12] Type \"text\" #resource-id {flags} @x,y (screen-pixel center). " +
                "Stable ids work with screen_tap/screen_type/screen_scroll. {wheel} marks a picker for screen_set_wheel. " +
                "Sparse trees include tappable OCR lines [t1]…. Prefer this over screenshots.", {
                bool("ocr", "Force screenshot OCR")
                int("ocrX", "Region left (px). Give all four region fields to run OCR.")
                int("ocrY", "Region top (px)")
                int("ocrWidth", "Region width (px)")
                int("ocrHeight", "Region height (px)")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val region = args.ocrRegion()
                if (t.agent && agent.showsProtected(t.displayId)) return protectedScreen(call, t, name)
                val (r, duration) = measureTimedValue { read(call, t.displayId) }
                val v = view(call, t.displayId)
                val same = v.shown?.fingerprint == r.frame.fingerprint
                val textBefore = v.ocr.map { it.text }
                val text = full(call, t, r, 12000, forceOcr = args.bool("ocr") == true, region = region)
                val unchanged = same && textBefore == v.ocr.map { it.text }
                return ToolResult.text("$text\n(read ${duration.inWholeMilliseconds}ms)")
                    .withOutcome(if (unchanged) ActionOutcome.ReadUnchanged else ActionOutcome.ReadChanged, r.frame.fingerprint)
            }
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
            "Tap an element (id from the latest screen read: e12, or a recognized text line: t3), visible text, or screen-pixel coordinates. " +
                "Returns the effect and what changed on screen.", {
                string("node", "Element id from the latest screen read (e12) or recognized text id (t3)")
                string("text", "Visible text/description of the element to tap")
                number("x", "X in screen pixels"); number("y", "Y in screen pixels")
                string("kind", "Tap kind", enum = listOf("tap", "long"))
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val long = args.str("kind") == "long"
                val px = args.int("x"); val py = args.int("y")
                // Coordinates still work through Shizuku alone, without effects (no accessibility tree to compare).
                if (DshAccessibilityService.instance == null && px != null && py != null && shizuku.available)
                    return ToolResult.text(if (tapAt(px.toFloat(), py.toFloat(), long, d)) "Tapped at $px,$py (Shizuku; no accessibility service, so the effect is unknown)" else "Tap was cancelled")
                fun target(r: Read) = locate(call, d, args, r) ?: run {
                    val x = px ?: throw InvalidArgsException("Give node, text, or x/y")
                    val y = py ?: throw InvalidArgsException("missing y")
                    Hit(null, x, y, labelAt(r, x, y))
                }
                var r = read(call, d)
                var hit = target(r)
                // The wait can be long: find the target again on the screen as it is after it.
                val paced = pace(call, r.frame.packageName, hit)?.also { r = read(call, d); hit = target(r) }
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val c = hit.node?.takeIf { it.refresh() }?.let(::clickable)
                var tapped = true
                val done = if (c != null && c.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK)) {
                    "Tapped [${hit.label ?: "element"}]"
                } else {
                    val (x, y) = hit.node?.let { n -> Rect().also(n::getBoundsInScreen).let { it.centerX() to it.centerY() } } ?: (hit.x to hit.y)
                    tapped = tapAt(x.toFloat(), y.toFloat(), long, d)
                    if (tapped) "Tapped at $x,$y" + (hit.label?.let { " [$it]" } ?: "") else "Tap was cancelled"
                }
                if (tapped && outward(hit)) r.frame.packageName?.let { guard.pacing.noteDone(it, SystemClock.elapsedRealtime()) }
                return after(call, t, r.frame, listOfNotNull(paced, hit.note, done).joinToString("\n"), watch)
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
            "Type text into an editable field (element id, or the focused field). Replaces the field's content unless append=true. " +
                "submit=true then presses the keyboard's Enter/Search key. Works in WebView/Flutter fields too (falls back to the DSH keyboard, Shizuku or paste).", {
                string("text", "Text to enter", required = true)
                string("node", "Editable element id from the latest screen read (default: focused field)")
                bool("append", "Append instead of replacing")
                bool("submit", "Press Enter/Search afterwards (for search boxes without a button)")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                val r = read(call, d)
                val hit = locate(call, d, args.only("node"), r)
                val text = args.reqStr("text")
                val append = args.bool("append") == true
                val focused = if (hit == null) focusedInput(d, r) else null
                // Without a field id, typing goes to whatever holds input focus: with no focused field and no
                // keyboard showing, the text would go nowhere (or be pasted somewhere), so do not try.
                if (hit == null && focused?.isEditable != true && !svc().imeShown(d)) return ToolResult.error("no_focus",
                    "No input field has focus on this screen and no keyboard is showing, so nothing was typed. " +
                        "Tap the field first (screen_tap), or pass its id as node, then call screen_type again.")
                val target = hit?.node ?: focused
                if (hit != null) {
                    val node = hit.node ?: return ToolResult.error("focus_failed", "The target has no focusable node")
                    if (!node.isFocused) {
                        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        delay(150)
                        if (!node.refresh() || !node.isFocused) {
                            clickable(node)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            delay(150)
                        }
                        if (!node.refresh() || !node.isFocused) return ToolResult.error("focus_failed", "The target field did not receive focus")
                    }
                }
                val before = target?.takeUnless { it.isPassword }?.let { TextInput.shownText(it) }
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
                return after(call, t, r.frame, listOfNotNull(hit?.note, "Entered text (${out.method})$submitted$readBack").joinToString("\n"), watch)
            }

            private fun focusedInput(d: Int, r: Read): AccessibilityNodeInfo? =
                if (d == Display.DEFAULT_DISPLAY) svc().findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                else r.snap.nodes.firstOrNull { it.isEditable && it.isFocused }
        },
        object : ScreenTool("screen_set_wheel", Risk.write, true,
            "Set a wheel picker to a value in one call (time/date/number spinners, NumberPicker, the scrolling columns in alarm, " +
                "train/flight booking and similar apps) instead of swiping it step by step. Give the wheel's id (marked {wheel} in screen_read) " +
                "or the id of the value it shows now (e12, or t3 for recognized text), and the value as the wheel writes it (\"07\", \"40\", \"下午\", \"2026年\"). " +
                "One column per call: for hour and minute call it twice. Uses the picker's text field, scroll actions or slow drags, reading the value back after each move. " +
                "Returns the value now shown (with the previous value, attempts and method), or wheel_at_end / wheel_unreadable / wheel_not_moving / wheel_not_reached with what it shows.", {
                string("node", "Id of the wheel or of the value it currently shows (e12 / t3)", required = true)
                string("value", "Target value as shown on the wheel", required = true)
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val d = t.displayId
                if (t.agent && agent.showsProtected(d)) return protectedScreen(call, t, name)
                val value = args.reqStr("value").trim().ifEmpty { throw InvalidArgsException("value is empty") }
                val r = read(call, d)
                val hit = locate(call, d, args.only("node"), r) ?: throw InvalidArgsException("Give node: the id of the wheel or of the value it shows (call screen_read first)")
                val (x, y) = hit.node?.let { n -> Rect().also(n::getBoundsInScreen).let { it.centerX() to it.centerY() } } ?: (hit.x to hit.y)
                val m = metrics(d)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val setter = WheelSetter(svc(), d, m.heightPixels, m.density) {
                    screenshot(t)?.takeUnless { isBlank(it) }?.let { b -> recognize(b).value.getOrNull() }
                }
                return when (val out = setter.set(hit.node, x, y, value)) {
                    is WheelSetter.Done -> after(call, t, r.frame, listOfNotNull(hit.note,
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
                return after(call, t, r.frame, "Datetime set: ${out.actual}", watch)
            }
        },
        object : ScreenTool("screen_set_list_value", Risk.write, true,
            "Select a visible or scrollable list value and verify the selected value.", {
                string("node", "Element id or resource id of the list or an item", required = true)
                string("value", "Target display text", required = true)
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val r = read(call, t.displayId)
                val hit = try { locate(call, t.displayId, args.only("node"), r) } catch (e: InvalidArgsException) {
                    return ToolResult.error("list_not_found", e.message ?: "List not found")
                }
                val container = ListNodePort.container(hit?.node)
                    ?: return ToolResult.error("list_not_found", "No scrollable list found for the given node")
                val value = args.reqStr("value")
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ListValueSetter(ListNodePort(container), ListValueSetter.cycleHint(container.viewIdResourceName)).set(value) }
                if (out.code != null) return ToolResult.error(out.code, "${out.reason}; actual selected value: ${out.actual ?: "unknown"}")
                return after(call, t, r.frame, "List selected value: ${out.actual}", watch)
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
                svc().swipe(i("x1").toFloat(), i("y1").toFloat(), i("x2").toFloat(), i("y2").toFloat(), (args.int("durationMs") ?: 300).toLong().coerceIn(50, 5000), d)
                return after(call, t, before, "Swiped")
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
                val hit = locate(call, d, args.only("node"), r)
                val watch = if (t.agent) agent.watch(call.sessionId) else null
                val n = if (hit != null) ListNodePort.container(hit.node) else r.snap.nodes.firstOrNull { it.isScrollable }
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
                return after(call, t, r.frame, "Scrolled $dir", watch, fullTree = true)
            }
        },
        object : ScreenTool("screen_key", Risk.write, true,
            "Press a key. enter/search = the keyboard's action key in the focused field (submit a search box or a form); delete = backspace; " +
                "back/home/recents; notifications/quick_settings open the shade; lock_screen turns the screen off. " +
                "On the agent screen only enter/search/delete/back/home apply.", {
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
                            else -> GLOBAL_ACTION_NOTIFICATIONS
                        }
                        if (d != Display.DEFAULT_DISPLAY) {
                            val code = when (key) { "back" -> 4; "home" -> 3; else -> throw InvalidArgsException("'$key' only works on the user's screen (screen: \"main\")") }
                            if (!shellKey(code, d)) return ToolResult.error("shizuku_unavailable", "Keys on the agent screen need Shizuku.")
                            "Pressed $key"
                        } else if (svc().performGlobalAction(global)) "Pressed $key" else return ToolResult.error("failed", "Android refused '$key'.")
                    }
                }
                if (key == "lock_screen") return ToolResult.text(done)
                return after(call, t, r.frame, done, watch)
            }
        },
        object : ScreenTool("screen_wait", Risk.read, true,
            "Wait until an element with this text appears (or disappears with gone=true), or until an app is in front, instead of sleeping and polling. " +
                "Returns the screen when the condition holds or after the timeout.", {
                string("text", "Visible text/description to wait for")
                string("package", "Wait until this app is in front")
                bool("gone", "Wait for the text to disappear instead")
                int("timeoutMs", "Default 10000, max 30000")
            }) {
            override suspend fun run(args: JsonObject, call: CallContext, t: ScreenTarget): ToolResult {
                val text = args.optStr("text"); val pkg = args.optStr("package")
                if (text == null && pkg == null) throw InvalidArgsException("Give text and/or package")
                val gone = args.bool("gone") == true
                val started = SystemClock.elapsedRealtime()
                val until = started + (args.int("timeoutMs") ?: 10_000).coerceIn(500, 30_000)
                while (true) {
                    val snap = svc().snapshot(t.displayId)
                    val hasText = text == null || snap.elements.any { e -> (e.text ?: "").contains(text, true) || (e.desc ?: "").contains(text, true) }
                    val ok = (pkg == null || snap.packageName == pkg) && (if (gone && text != null) !hasText else hasText)
                    if (ok || SystemClock.elapsedRealtime() > until) {
                        val status = if (ok) "condition met" else "timed out"
                        screenTrace.recordStep("page_load", SystemClock.elapsedRealtime() - started, "screen_wait display=${t.displayId} · $status")
                        val r = Read(snap, view(call, t.displayId).ids.assign(snap.packageName, snap.elements))
                        return ToolResult.text("${if (ok) "Condition met" else "Timed out waiting"} — ${full(call, t, r, 6000, forceOcr = false)}")
                            .withOutcome(null, r.frame.fingerprint)
                    }
                    delay(500)
                }
            }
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
