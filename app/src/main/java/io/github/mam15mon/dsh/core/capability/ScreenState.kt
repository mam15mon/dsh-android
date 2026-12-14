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
internal class ScreenRequest(val name: String, val args: JsonObject, val batch: Boolean = false) {
    val read = name == "screen_read"
    val wait = name == "screen_wait"
    val mode = args.str("return_mode") ?: if (read) "full" else "diff"
    val system = args.bool("include_system_ui") ?: read
    val limit = args.int("max_nodes")?.coerceIn(1, 1500) ?: if (read) Int.MAX_VALUE else 20
    private val expect = args["expect"] as? JsonObject
    private val text = args.optStr("text")
    private val pkg = args.optStr("package")
    private val gone = args.bool("gone") == true
    private val condition = expect?.let(::ScreenCondition)
    val explicitOcr: Boolean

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
        explicitOcr = ScreenOcr.region(args) != null || args.bool("ocr") == true
    }

    fun visible(frame: Frame) = frame.elements.indices.filter { system || !frame.elements[it].system }

    private fun elements(frame: Frame) = frame.elements.asSequence().filter { system || !it.system }

    private fun hasNode(frame: Frame, condition: ScreenCondition) = elements(frame).any {
        !it.sensitive && !it.truncated && condition.node(it.text, it.desc, it.resId, it.editable)
    }

    fun canCheckText(frame: Frame) = condition?.textOnly == true &&
        (explicitOcr || ScreenOcr.enabled(args, frame.readableCount))

    /** OCR can supply text only. A missing required node or wrong app rules out this sample. */
    suspend fun waitRecognition(frame: Frame, recognize: suspend (Frame) -> Recognition): Recognition? {
        if (pkg != null && frame.packageName != pkg) return null
        val missing = condition?.takeUnless { hasNode(frame, it) }
        if (missing != null && !missing.textOnly) return null
        val found = text != null && elements(frame).any { it.containsText(text) }
        if (text != null && gone && (found || frame.truncated(system) || elements(frame).any { !it.sensitive && it.truncated })) return null
        return if (args.bool("ocr") != false && (explicitOcr || missing != null || text != null && !found))
            recognize(frame) else Recognition()
    }

    fun stable(previous: Frame, current: Frame) = current.sameLayout(previous) &&
        (!system || previous.systemTruncated == current.systemTruncated && previous.elements == current.elements)

    fun matches(frame: Frame, ocr: Recognition, verifiedOnly: Boolean = false): Boolean? {
        if (frame.packageName == null && frame.elements.isEmpty() && ocr.lines.isEmpty()) return null
        if (wait) {
            if (pkg != null && frame.packageName != pkg) return false
            if (text != null) {
                val elements = elements(frame)
                val found = elements.any { it.containsText(text) } || ocr.lines.any { it.text.contains(text, true) }
                if (!found && (ocr.error != null || elements.none() && ocr.lines.isEmpty() ||
                    gone && (frame.truncated(system) || elements.any { !it.sensitive && it.truncated }))) return null
                if (found == gone) return false
            }
        }
        val condition = condition ?: return if (wait) true else null
        if (hasNode(frame, condition)) return true
        if (condition.textOnly) {
            if (ocr.lines.any { condition.ocr(it.text) }) return true.takeIf { !verifiedOnly || ocr.verified }
            if (ocr.error != null) return null
        }
        return false
    }
}

internal data class ScreenInfo(
    val display: Int, val width: Int?, val height: Int?, val tasks: List<TaskRow> = emptyList(),
) {
    fun spillResult(note: String, batch: Boolean): ToolResult {
        val meta = action(null, true, null, null)
        return if (batch) ToolResult(false, emptyList(), errorCode = "verification_failed", batchData = meta)
        else ToolResult.error("verification_failed", "$meta\n$note Read the screen before continuing.")
    }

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
        var candidate: Frame? = null
        var lines = emptyList<OcrLine>()
        while (true) {
            val f = read()
            if (!request.wait) return result(request, info.copy(tasks = tasks()), f, recognize(f))
            val ocr = if (System.nanoTime() < end) request.waitRecognition(f, recognize) else null
            val remaining = (end - System.nanoTime()) / 1_000_000
            if (remaining > 0 && ocr != null && request.matches(f, ocr) == true) {
                if (candidate != null && request.stable(candidate, f) && lines == ocr.lines)
                    return result(request, info.copy(tasks = tasks()), f, ocr, done = "Condition met")
                candidate = f
                lines = ocr.lines
            } else candidate = null
            if (remaining <= 0)
                return ToolResult.error("wait_timeout", "${info.action(f, false, null, false)}\nTimed out waiting for screen condition")
            delay(minOf(if (candidate == null) 250L else 150L, remaining))
        }
    }

    data class Settled(val frame: Frame, val stable: Boolean, val ocr: Recognition = Recognition())

    /** Sample motion for up to 1.3 s of delays. Space out polls on a stationary page
     * with a missing goal, but check a positive OCR sample again on the next frame. */
    suspend fun settledFrame(
        before: Frame, request: ScreenRequest, recognize: suspend (Frame) -> Recognition, read: suspend () -> Frame,
    ): Settled {
        val goal = "expect" in request.args
        val end = System.nanoTime() + 1_300_000_000L
        delay(100)
        var frame = read()
        var candidate: Recognition? = null
        var remaining = 8
        var ticks = 1
        while (true) {
            delay(150L * ticks)
            remaining -= ticks
            val next = read()
            val stable = next.packageName != null && request.stable(frame, next)
            frame = next
            ticks = 1
            if (!stable) {
                if (remaining == 0) return Settled(frame, false)
                candidate = null
                continue
            }
            val missing = goal && request.matches(frame, Recognition()) != true
            val byText = missing && request.canCheckText(frame)
            // Allow delayed navigation even when the first two trees match the old page.
            if (!byText && remaining > 5 && request.stable(before, frame)) continue
            if (missing && !byText && remaining > 0) {
                ticks = minOf(2, remaining)
                continue
            }
            val supplement = !request.batch && (!goal || request.explicitOcr || request.mode == "full")
            val ocr = if (byText || supplement) recognize(frame) else Recognition()
            if (byText && request.matches(frame, ocr) != true) {
                if (candidate != null) return Settled(frame, false, ocr)
                if (ocr.error != null || remaining == 0 || System.nanoTime() >= end) return Settled(frame, true, ocr)
                ticks = minOf(2, remaining)
                continue
            }
            val compareLines = !goal && before.sameLayout(frame) && frame.readableCount < ScreenOcr.SPARSE &&
                ocr.lines.isNotEmpty() && synchronized(this) { shown?.sameLayout(before) == true && labels.isNotEmpty() }
            if (!compareLines && !byText) return Settled(frame, true, ocr)
            if (candidate?.lines == ocr.lines) {
                // Screenshot capture and recognition suspend. Never certify a page that changed meanwhile.
                val fresh = read()
                return if (fresh.safeForOcr && request.stable(frame, fresh)) Settled(fresh, true, ocr.copy(verified = true))
                else Settled(fresh, false)
            }
            if (remaining == 0 || System.nanoTime() >= end) return Settled(frame, false, ocr)
            candidate = ocr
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
            ocr.verified && old?.sameLayout(before) == true && previous.isNotEmpty() && lines.isNotEmpty() -> previous != lines
            else -> null
        }
        labels = lines.associateBy { "t${nextText++}" }
        shown = frame
        seenAt = System.nanoTime()
        val outcome = when {
            request.read -> if (unchanged) ActionOutcome.ReadUnchanged else ActionOutcome.ReadChanged
            changed == true -> ActionOutcome.Effective
            changed == false -> ActionOutcome.NoEffect
            else -> null
        }
        if (request.batch && !request.read && frame.truncated(request.system))
            return ToolResult(false, emptyList(), errorCode = "incomplete_tree", screen = frame.fingerprint,
                batchData = info.action(frame, !request.wait, null, null, before))
        val expected = if (stable) request.matches(frame, ocr, verifiedOnly = !request.read && !request.wait) else null
        val unconfirmed = !request.read && "expect" in request.args && expected != true
        val receipt = if (request.read) null else info.action(frame, !request.wait, changed, expected, before)
        if (request.batch && receipt != null) return ToolResult(!unconfirmed, emptyList(),
            errorCode = if (unconfirmed) "expect_unconfirmed" else null, outcome = outcome.takeUnless { unconfirmed },
            screen = frame.fingerprint, batchData = receipt)

        val visible = request.visible(frame)
        val clippedContent = frame.truncated(request.system) || ocr.lines.size > lines.size || visible.any { frame.elements[it].truncated }
        val text = if (request.mode == "tree") {
            val tree = buildJsonObject {
                info.metadata(frame).forEach { (k, v) -> put(k, v) }
                put("truncated", visible.size > request.limit || clippedContent)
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
            }
            if (request.batch) return ToolResult(true, emptyList(), outcome = outcome, screen = frame.fingerprint, batchData = tree)
            tree.toString()
        } else buildString {
            if (request.read) {
                appendLine("App: ${frame.packageName} · read #${frame.seq} · ${info.metadata(frame)}")
            } else {
                appendLine(receipt)
                appendLine(done)
                if (!stable) appendLine("Screen still moving; read again before acting.")
                if (changed == false) appendLine("Effect: nothing changed on screen.")
                if (before != null) LimitNotice.find(before, frame)?.let {
                    appendLine("Effect: the app says \"$it\". Stop repeating this action.")
                }
            }
            val base = old ?: before
            val diff = if (request.mode == "diff" && base != null) ScreenDiff.of(base, frame, request.system) else null
            var clipped = clippedContent
            val rows = if (diff == null || base == null) visible.asSequence().map { i ->
                val e = frame.elements[i]
                "  ".repeat(minOf(e.depth, 12)) + e.line(frame.ids[i])
            } else {
                if (!diff.pageChanged && diff.removed.any { base.elements[it].truncated }) clipped = true
                diff.pageSummary?.let { appendLine(it) }
                diff.rows(base, frame, request.args.bool("include_unchanged") == true)
            }
            val cap = if (request.read) 12_000 else 6_000
            val start = length
            var count = 0
            for (row in rows) {
                if (count == request.limit || length - start + row.length > cap) {
                    clipped = true
                    break
                }
                appendLine(row)
                count++
            }
            if (count == 0 && !clipped) appendLine(if (visible.isEmpty()) "(no readable elements)" else "(no node changes)")
            if (clipped) appendLine("(truncated; use screen_read)")
            ocr.error?.let { appendLine(it) }
            ocr.timing?.let { appendLine("OCR ($it)") }
            labels.forEach { (id, l) -> appendLine("[$id] \"${l.text}\" @${l.x},${l.y}") }
        }.trimEnd()
        // ActionGuard appends notices to the last text block. Keep the first tree block parseable.
        if (request.mode == "tree" && unchanged) return ToolResult(true,
            listOf(Content.Text(text), Content.Text("Screen unchanged.")), outcome = outcome, screen = frame.fingerprint)
        if (unconfirmed) {
            return ToolResult.error("expect_unconfirmed", text).withOutcome(null, frame.fingerprint)
        }
        return ToolResult.text(text).withOutcome(outcome, frame.fingerprint)
    }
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
