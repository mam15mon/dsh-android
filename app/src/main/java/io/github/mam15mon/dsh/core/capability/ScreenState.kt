package io.github.mam15mon.dsh.core.capability

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

/** Conditions describe visibility. Target selection and input readback remain exact. */
internal class ScreenCondition(expect: JsonObject) {
    private val id = expect.str("resource_id")?.substringAfter(":id/")
    private val editable = expect.bool("editable")
    private val label = expect.str("text")
    val textOnly = label != null && id == null && editable == null

    fun node(text: String?, description: String?, resource: String?, edit: Boolean?) =
        (id == null || resource == id) && (editable == null || editable == edit) &&
            (label == null || text?.contains(label, true) == true || description?.contains(label, true) == true)

    fun ocr(text: String?) = textOnly && label != null && text?.contains(label, true) == true
}

/** A changed layout alone is not evidence that an explicit goal was reached. */
internal fun String.confirmedExpectation(): Boolean {
    val receipt = try { Json.parseToJsonElement(substringBefore('\n')) as? JsonObject }
    catch (_: IllegalArgumentException) { null }
    return receipt?.get("expected_result") == JsonPrimitive(true)
}

/** Parsed before dispatch. A malformed expectation must never turn into an unconditional write. */
internal class ScreenRequest(val name: String, val args: JsonObject) {
    val read = name == "screen_read"
    val wait = name == "screen_wait"
    val mode = args.str("return_mode") ?: if (read) "full" else "diff"
    val system = args.bool("include_system_ui") ?: read
    val limit = args.int("max_nodes")?.coerceIn(1, 1500) ?: if (read) Int.MAX_VALUE else 20
    private val expect = args["expect"] as? JsonObject
    private val text = args.optStr("text")
    private val pkg = args.optStr("package")

    init {
        if (mode !in (if (read) listOf("full", "tree") else listOf("diff", "full")))
            throw InvalidArgsException("Invalid return_mode")
        if ("expect" in args && (expect.isNullOrEmpty() || expect.any { (key, value) ->
                val p = value as? JsonPrimitive
                when (key) {
                    "text", "resource_id" -> p?.isString != true || p.content.isBlank()
                    "editable" -> p == null || p.isString || p.booleanOrNull == null
                    else -> true
                }
            })) throw InvalidArgsException("Invalid expect: use text, editable and/or resource_id")
        if (wait && text == null && pkg == null && expect == null) throw InvalidArgsException("Give text, package or expect")
        ScreenOcr.region(args)
    }

    fun visible(frame: Frame) = frame.elements.indices.filter { system || !frame.elements[it].system }

    fun matches(frame: Frame, ocr: Recognition): Boolean? {
        if (frame.packageName == null && frame.elements.isEmpty() && ocr.lines.isEmpty()) return null
        val elements = visible(frame).map { frame.elements[it] }
        if (wait) {
            if (pkg != null && frame.packageName != pkg) return false
            if (text != null) {
                val gone = args.bool("gone") == true
                val found = elements.any { it.containsText(text) } || ocr.lines.any { it.text.contains(text, true) }
                if (!found && (ocr.error != null || elements.isEmpty() && ocr.lines.isEmpty() ||
                    gone && elements.any { !it.sensitive && it.truncated })) return null
                if (found == gone) return false
            }
        }
        val e = expect ?: return if (wait) true else null
        val condition = ScreenCondition(e)
        if (elements.any { !it.sensitive && !it.truncated && condition.node(it.text, it.desc, it.resId, it.editable) }) return true
        if (condition.textOnly) {
            if (ocr.lines.any { condition.ocr(it.text) }) return true
            if (ocr.error != null) return null
        }
        return false
    }
}

internal data class ScreenInfo(
    val display: Int, val width: Int?, val height: Int?, val tasks: List<TaskRow> = emptyList(),
) {
    fun metadata(f: Frame?) = buildJsonObject {
        put("screen", if (display == 0) "main" else "agent")
        put("display_id", display)
        put("package", f?.packageName)
        // TaskInfo supplies both fields from the top ComponentName. Never borrow another display's task.
        val task = tasks.singleOrNull { it.displayId == display && it.visible != false && it.packageName == f?.packageName }
        put("activity", task?.takeIf { it.visible == true && it.packageName.isNotBlank() }?.topActivity?.takeIf { it.isNotBlank() })
        put("width", width)
        put("height", height)
        put("focused", f?.focused)
        put("page_version", f?.pageVersion)
    }

    fun action(f: Frame?, sent: Boolean?, changed: Boolean?, expected: Boolean?, before: Frame? = null) = buildJsonObject {
        put("action_sent", sent)
        put("ui_changed", changed)
        put("expected_result", expected)
        put("retry_recommended", false)
        put("focus_changed", if (before != null && f != null) before.focused != f.focused else null)
        metadata(f).forEach { (k, v) -> put(k, v) }
    }
}

/** Per conversation and display. Only published reads advance the diff and OCR reference. */
internal class ScreenState {
    private var shown: Frame? = null
    private var labels = emptyMap<String, OcrLine>()
    private var nextText = 1
    private var seenAt = 0L

    @Synchronized
    fun freshLine(frame: Frame, id: String?, text: String?, fresh: List<OcrLine>): OcrLine {
        val old = id?.let {
            if (shown?.sameLayout(frame) != true || System.nanoTime() - seenAt > StableIds.TTL * 1_000_000)
                throw InvalidArgsException("Stale OCR page; call screen_read")
            labels[it] ?: throw InvalidArgsException("Unknown OCR node; call screen_read")
        }
        if (old != null && labels.values.count { it.text == old.text } != 1)
            throw InvalidArgsException("Ambiguous OCR node; call screen_read")
        val query = old?.text ?: text ?: throw InvalidArgsException("Missing text")
        val exact = fresh.filter { it.text == query }
        return exact.singleOrNull()?.takeIf {
            old == null || kotlin.math.hypot((it.x - old.x).toDouble(), (it.y - old.y).toDouble()) <= 48
        } ?: throw InvalidArgsException("Text missing, moved or ambiguous; call screen_read")
    }

    suspend fun observe(
        request: ScreenRequest, info: ScreenInfo, read: suspend () -> Frame, recognize: suspend (Frame) -> Recognition,
        tasks: suspend () -> List<TaskRow> = { emptyList() },
    ): ToolResult {
        val timeout = (request.args.int("timeoutMs") ?: 10_000).coerceIn(500, 30_000)
        val end = System.nanoTime() + timeout * 1_000_000L
        while (true) {
            val f = read()
            if (!request.wait) return result(request, info.copy(tasks = tasks()), f, recognize(f))
            val ocr = recognize(f)
            val remaining = (end - System.nanoTime()) / 1_000_000
            if (remaining >= 0 && request.matches(f, ocr) == true)
                return result(request, info.copy(tasks = tasks()), f, ocr, done = "Condition met")
            if (remaining <= 0)
                return ToolResult.error("wait_timeout", "${info.action(f, false, null, false)}\nTimed out waiting for screen condition")
            delay(minOf(250L, remaining))
        }
    }

    @Synchronized
    fun result(
        request: ScreenRequest, info: ScreenInfo, frame: Frame, ocr: Recognition,
        before: Frame? = null, done: String = "", stable: Boolean = true,
    ): ToolResult {
        val old = shown
        val previous = labels.values.toList()
        val lines = ocr.lines.take(request.limit)
        val unchanged = old?.sameLayout(frame) == true && previous == lines
        val changed = when {
            before == null || !stable || frame.packageName == null && frame.elements.isEmpty() -> null
            !before.sameLayout(frame) -> true
            frame.readableCount >= ScreenOcr.SPARSE -> false
            old?.sameLayout(before) == true && previous.isNotEmpty() && lines.isNotEmpty() -> previous != lines
            else -> null
        }
        labels = lines.associateBy { "t${nextText++}" }
        shown = frame
        seenAt = System.nanoTime()
        val visible = request.visible(frame)
        val expected = if (stable) request.matches(frame, ocr) else null
        val text = if (request.mode == "tree") buildJsonObject {
            info.metadata(frame).forEach { (k, v) -> put(k, v) }
            put("truncated", visible.size > request.limit || ocr.lines.size > lines.size || visible.any { frame.elements[it].truncated })
            putJsonArray("nodes") {
                visible.take(request.limit).forEach { i ->
                    val e = frame.elements[i]
                    addJsonObject {
                        put("node", frame.ids[i])
                        put("text", e.text.takeUnless { e.sensitive })
                        put("description", e.desc.takeUnless { e.sensitive })
                        put("resource_id", e.resId)
                        put("editable", e.editable)
                        if (e.sensitive) put("sensitive", true)
                        if (e.truncated) put("truncated", true)
                        put("bounds", e.bounds?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
                    }
                }
            }
            putJsonArray("ocr") {
                labels.forEach { (id, l) -> addJsonObject {
                    put("node", id); put("text", l.text); put("x", l.x); put("y", l.y)
                } }
            }
            ocr.error?.let { put("ocr_error", it) }
        }.toString() else buildString {
            if (request.read) {
                appendLine("App: ${frame.packageName} · read #${frame.seq} · ${info.metadata(frame)}")
            } else {
                appendLine(info.action(frame, !request.wait, changed, expected, before))
                appendLine(done)
                if (!stable) appendLine("Screen still moving; read again before acting.")
                if (changed == false) appendLine("Effect: nothing changed on screen.")
                LimitNotice.find(before, frame)?.takeIf { before != null }?.let {
                    appendLine("Effect: the app says \"$it\". Stop repeating this action.")
                }
            }
            val base = old ?: before
            val diff = if (request.mode == "diff" && base != null) ScreenDiff.of(base, frame, request.system) else null
            val rows = if (diff == null || base == null) visible.map { i ->
                val e = frame.elements[i]
                "  ".repeat(minOf(e.depth, 12)) + e.line(frame.ids[i])
            } else buildList {
                diff.added.forEach { add("+ " + frame.elements[it].line(frame.ids[it])) }
                diff.changed.forEach { add("~ " + frame.elements[it].line(frame.ids[it])) }
                diff.removed.forEach { add("- " + base.elements[it].line(base.ids[it])) }
                if (request.args.bool("include_unchanged") == true) {
                    val edits = (diff.added + diff.changed).toSet()
                    visible.filterNot { it in edits }.forEach { add(frame.elements[it].line(frame.ids[it])) }
                }
            }
            if (rows.isEmpty()) appendLine(if (visible.isEmpty()) "(no readable elements)" else "(no node changes)")
            val body = rows.take(request.limit).joinToString("\n")
            val cap = if (request.read) 12_000 else 6_000
            appendLine(body.take(cap))
            if (rows.size > request.limit || body.length > cap) appendLine("(truncated; use screen_read)")
            ocr.error?.let { appendLine(it) }
            ocr.timing?.let { appendLine("OCR ($it)") }
            labels.forEach { (id, l) -> appendLine("[$id] \"${l.text}\" @${l.x},${l.y}") }
        }.trimEnd()
        val outcome = when {
            request.read -> if (unchanged) ActionOutcome.ReadUnchanged else ActionOutcome.ReadChanged
            changed == true -> ActionOutcome.Effective
            changed == false -> ActionOutcome.NoEffect
            else -> null
        }
        // ActionGuard appends notices to the last text block. Keep the first tree block parseable.
        if (request.mode == "tree" && unchanged) return ToolResult(true,
            listOf(Content.Text(text), Content.Text("Screen unchanged.")), outcome = outcome, screen = frame.fingerprint)
        if (!request.read && "expect" in request.args && expected != true) {
            return ToolResult.error("expect_unconfirmed", text).withOutcome(null, frame.fingerprint)
        }
        return ToolResult.text(text).withOutcome(outcome, frame.fingerprint)
    }
}

/** Only observe after dispatch. Continuous motion leaves verification unknown. */
internal suspend fun settledFrame(name: String, read: suspend () -> Frame): Pair<Frame, Boolean> {
    delay(400)
    var frame = read()
    if (name != "screen_scroll" && name != "screen_swipe") return frame to true
    repeat(6) {
        delay(150)
        val next = read()
        if (next.packageName != null && next.sameLayout(frame)) return next to true
        frame = next
    }
    return frame to false
}

/** A refreshed Android node can now describe a different row in a recycled view. */
internal fun AccessibilityNodeInfo.matches(e: UiElement): Boolean {
    if (!refresh() || !isVisibleToUser || !isEnabled || windowId != e.windowId || isPassword != e.sensitive ||
        isEditable != e.editable || viewIdResourceName?.substringAfter(":id/") != e.resId ||
        (className?.toString()?.substringAfterLast('.') ?: "View") != e.cls) return false
    val box = Rect().also(::getBoundsInScreen)
    return !box.isEmpty && listOf(box.left, box.top, box.right, box.bottom) == e.bounds &&
        (e.sensitive || !e.truncated && actualText() == e.text && contentDescription?.toString() == e.desc)
}

internal fun AccessibilityNodeInfo.actualText(): String? =
    if (isPassword) null else if (isEditable) TextInput.shownText(this) else text?.toString()

internal fun UiElement.withNodeContent(node: AccessibilityNodeInfo, box: Rect): UiElement {
    val raw = node.actualText()
    val description = if (node.isPassword) null else node.contentDescription?.toString()
    return copy(text = raw?.take(512), desc = description?.take(512), sensitive = node.isPassword,
        bounds = listOf(box.left, box.top, box.right, box.bottom), windowId = node.windowId,
        truncated = (raw?.length ?: 0) > 512 || (description?.length ?: 0) > 512)
}

internal fun AccessibilityNodeInfo.setOnce(value: String): Boolean =
    performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
    })

internal fun screenBound(requested: String?, initial: Int?, resolved: ScreenTarget, current: Int?, bound: Int? = null): Boolean {
    if (bound != null && resolved.displayId != bound) return false
    return if (resolved.agent) requested != "main" && resolved.displayId == initial && initial == current
    else requested != "agent" && (requested == "main" || initial == null && current == null)
}
