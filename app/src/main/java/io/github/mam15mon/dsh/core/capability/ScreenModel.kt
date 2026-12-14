package io.github.mam15mon.dsh.core.capability

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.hypot

/** One element of a screen read, detached from AccessibilityNodeInfo so ids, diffs and effects stay pure. */
@Serializable
data class UiElement(
    val cls: String,
    val text: String?,
    val desc: String?,
    val resId: String?,
    val x: Int,
    val y: Int,
    val depth: Int = 0,
    val flags: List<String> = emptyList(),
    val editable: Boolean = false,
    /** Status bar / notification shade (listed under its own header, ignored by diffs and fingerprints). */
    val system: Boolean = false,
    val bounds: List<Int>? = null,
    val sensitive: Boolean = false,
    val windowId: Int? = null,
    val truncated: Boolean = false,
) {
    /** What makes two reads' elements "the same": an edit field keeps its identity while its text changes. */
    @kotlinx.serialization.Transient
    val identity: String = listOf(windowId, system, cls, editable, if (editable) null else text, desc, resId, sensitive)
        .joinToString("\u0000") { if (it == null) "-" else "+$it" }
    val label: String? get() = if (sensitive) null else text?.takeIf { it.isNotBlank() } ?: desc?.takeIf { it.isNotBlank() }
    val readable: Boolean get() = !text.isNullOrBlank() || !desc.isNullOrBlank()

    fun containsText(value: String) = !sensitive && !truncated && (text?.contains(value, true) == true || desc?.contains(value, true) == true)

    /** `[e3] Button "OK" desc="…" #res {flags} @x,y`, without indentation. */
    fun line(id: String): String = buildString {
        append('[').append(id).append("] ").append(cls)
        if (!sensitive && !text.isNullOrBlank()) append(" \"").append(text.replace('\n', ' ')).append('"')
        if (!sensitive && !desc.isNullOrBlank() && desc != text) append(" desc=\"").append(desc.replace('\n', ' ')).append('"')
        resId?.let { append(" #").append(it) }
        if (flags.isNotEmpty()) append(" {").append(flags.joinToString(",")).append('}')
        append(" @").append(x).append(',').append(y)
    }

    /** The line without the position: an element that only drifted a few pixels is not "changed". */
    fun content(): String = line("").substringBeforeLast(" @")
}

/** A screen read with stable ids ([ids] parallel to [elements]). */
@Serializable
class Frame(
    val seq: Int, val packageName: String?, val elements: List<UiElement>, val ids: List<String>, val pageVersion: Long = 1,
    val appTruncated: Boolean = false, val systemTruncated: Boolean = false,
) {
    val focused: String? get() = elements.indices.singleOrNull { !elements[it].system && "focused" in elements[it].flags }?.let(ids::get)
    val safeForOcr: Boolean get() = !appTruncated && !systemTruncated && elements.none { it.sensitive }

    fun truncated(includeSystem: Boolean) = appTruncated || includeSystem && systemTruncated

    fun sameLayout(other: Frame): Boolean = appTruncated == other.appTruncated && pageVersion == other.pageVersion && packageName == other.packageName &&
        (elements == other.elements || !systemUiChanged(other) &&
            elements.filterNot { it.system } == other.elements.filterNot { it.system })

    fun textIndex(text: String): Int? {
        val exact = elements.indices.filter { !elements[it].sensitive && !elements[it].truncated && (elements[it].text == text || elements[it].desc == text) }
        if (exact.size > 1) throw InvalidArgsException("Ambiguous text; use a current node id")
        return exact.singleOrNull()
    }

    private val index by lazy { ids.withIndex().associate { it.value to it.index } }
    fun indexOf(id: String): Int? = index[id]

    /** Hash of what the app shows (texts and flags, system UI excluded): equal before and after = nothing happened. */
    val fingerprint: Int by lazy { elements.filterNot { it.system }.map { it.content() }.hashCode() * 31 + (packageName?.hashCode() ?: 0) }

    /** Elements that carry readable text (few of them = custom-drawn UI, try text recognition). */
    val readableCount: Int get() = elements.asSequence().filterNot { it.system || it.sensitive }
        .mapNotNull { it.label?.trim() }.distinct().count()

    private val systemCount: Int get() = elements.count { it.system }

    /** The system UI changed shape (the shade opened or closed), not just the clock or an icon. */
    fun systemUiChanged(other: Frame): Boolean = abs(systemCount - other.systemCount) > SHADE_DELTA

    fun render(): String = buildString {
        var systemHeader = false
        elements.forEachIndexed { i, e ->
            if (e.system && !systemHeader) { append("-- system UI (status bar / notification shade) --\n"); systemHeader = true }
            append("  ".repeat(minOf(e.depth, 12))).append(e.line(ids[i])).append('\n')
        }
        if (appTruncated || systemTruncated) appendLine("(truncated)")
    }

    companion object {
        private const val SHADE_DELTA = 3
    }
}

/**
 * Ids that survive re-reads: an element that is still there in the next read (same class, text,
 * description and resource id, centre moved at most [maxShift] px, same foreground app) keeps its
 * `e` number, so the ids the model holds are not all invalidated by one refresh. Numbers only go
 * up within one tracker; retired ids remember their element (in the same app) for [resolve].
 */
class StableIds(
    private val maxShift: Int = 48, private val maxRelocate: Int = 500, private val prefix: String = "e",
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var next = 1
    private var seq = 0
    var latest: Frame? = null
        private set
    // A recreated tracker (process restart, backend switch or eviction) must not reuse page 1.
    private var version = kotlin.random.Random.nextLong(1L shl 52)
    private var lastRead = 0L
    private class Retired(val element: UiElement, val version: Long, val seen: Long)
    private val retired = object : LinkedHashMap<String, Retired>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Retired>) = size > 600
    }

    private fun samePage(old: Frame, elements: List<UiElement>): Boolean {
        val a = old.elements.filterNot { it.system }
        val b = elements.filterNot { it.system }
        if (a.firstOrNull()?.windowId != b.firstOrNull()?.windowId) return false
        val present = b.mapTo(hashSetOf()) { it.identity }
        return a.count { it.identity !in present } * 2 <= a.size
    }

    /** An empty read during a transition (no app, no elements) does not become the base of the next one. */
    @Synchronized
    fun assign(packageName: String?, elements: List<UiElement>, appTruncated: Boolean = false, systemTruncated: Boolean = false): Frame {
        val time = now()
        if (packageName == null && elements.isEmpty()) return Frame(++seq, null, elements, emptyList(), version, appTruncated, systemTruncated)
        val prev = latest?.takeIf { it.packageName == packageName && time - lastRead <= TTL && samePage(it, elements) }
        if (prev == null) { version++; retired.clear() }
        val groups = prev?.elements?.indices?.groupBy { prev.elements[it].identity }.orEmpty()
        val current = elements.groupBy { it.identity }
        val ids = elements.map { e ->
            val old = groups[e.identity].orEmpty()
            // Never hand an old id to one of several new or equally plausible rows.
            val match = old.takeIf { it.size == current[e.identity]?.size }?.singleOrNull { i ->
                dist(prev!!.elements[i], e) <= maxShift
            }?.takeIf { i ->
                old.size == 1 || current.getValue(e.identity).count { dist(prev!!.elements[i], it) <= maxShift } == 1
            }
            if (match == null) "$prefix${next++}" else prev!!.ids[match]
        }
        retired.entries.removeAll { (_, record) ->
            time - record.seen > TTL || current[record.element.identity]?.size != 1
        }
        prev?.let { old ->
            val kept = ids.toSet()
            old.ids.forEachIndexed { i, id ->
                val e = old.elements[i]
                if (id !in kept && groups[e.identity]?.size == 1 && current[e.identity]?.size == 1 &&
                    !e.sensitive && (!e.resId.isNullOrBlank() || !e.desc.isNullOrBlank() || (!e.editable && e.readable)))
                    retired[id] = Retired(e, version, lastRead)
            }
        }
        lastRead = time
        return Frame(++seq, packageName, elements, ids, version, appTruncated, systemTruncated).also { latest = it }
    }

    sealed interface Lookup {
        data class Found(val index: Int) : Lookup
        /** [id] is gone from [frame], but an element with its features is there now (at [index]). */
        data class Relocated(val index: Int, val newId: String) : Lookup
        data object Gone : Lookup
        data object Unknown : Lookup
    }

    /**
     * Finds [id] in [frame] (normally [latest]); a retired id is looked up again by its features, but
     * only when exactly one element of the same app has them, within [maxRelocate] px: with two
     * "关注" buttons, or a button that moved across the page, the model has to read again.
     */
    @Synchronized
    fun resolve(id: String, frame: Frame? = latest): Lookup {
        frame ?: return Lookup.Unknown
        if (frame !== latest || frame.seq != seq || now() - lastRead > TTL) return Lookup.Gone
        frame.indexOf(id)?.let { return Lookup.Found(it) }
        val record = retired[id] ?: return if (issued(id)) Lookup.Gone else Lookup.Unknown
        if (frame.packageName == null || frame.pageVersion != record.version || now() - record.seen > TTL) return Lookup.Gone
        val was = record.element
        val i = frame.elements.indices.singleOrNull { frame.elements[it].identity == was.identity }
            ?.takeIf { dist(frame.elements[it], was) <= maxRelocate } ?: return Lookup.Gone
        return Lookup.Relocated(i, frame.ids[i])
    }

    private fun issued(id: String) = id.startsWith(prefix) && (id.removePrefix(prefix).toIntOrNull()?.let { it in 1 until next } == true)

    private fun dist(a: UiElement, b: UiElement) = hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())

    companion object {
        const val TTL = 30_000L
        /** "e12", "12" or 12 → "e12"; OCR ids ("t3") stay as they are. */
        fun normalize(raw: String): String = raw.trim().removePrefix("[").removeSuffix("]").let { if (it.toIntOrNull() != null) "e$it" else it.lowercase() }
    }
}

/** What changed between the read the model saw and the read after an action. */
class ScreenDiff(
    val added: List<Int>, val removed: List<Int>, val changed: List<Int>, val pageChanged: Boolean,
    private val visible: List<Int>,
) {
    val pageSummary: String? get() = if (pageChanged) "(page changed; removed ${removed.size})" else null
    val empty: Boolean get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()

    /** A page change invalidates the old listing, including any surviving rows. */
    fun rows(old: Frame, new: Frame, unchanged: Boolean): Sequence<String> = sequence {
        if (pageChanged) {
            for (i in visible) yield("+ " + new.elements[i].line(new.ids[i]))
            return@sequence
        }
        for (i in added) yield("+ " + new.elements[i].line(new.ids[i]))
        for (i in changed) yield("~ " + new.elements[i].line(new.ids[i]))
        for (i in removed) yield("- " + old.elements[i].line(old.ids[i]))
        if (unchanged) {
            val edits = (added + changed).toSet()
            for (i in visible) if (i !in edits) yield(new.elements[i].line(new.ids[i]))
        }
    }

    fun render(old: Frame, new: Frame): String = buildString {
        pageSummary?.let { appendLine(it) }
        rows(old, new, false).forEach { appendLine(it) }
    }

    companion object {
        /** More than this share of the elements came or went: a new page, sent in full. */
        const val PAGE_SHARE = 0.5

        fun of(old: Frame, new: Frame, includeSystem: Boolean = false): ScreenDiff {
            val oldApp = old.elements.indices.filterNot { !includeSystem && old.elements[it].system }
            val newApp = new.elements.indices.filterNot { !includeSystem && new.elements[it].system }
            val oldIds = oldApp.associateBy { old.ids[it] }
            val newIds = newApp.map { new.ids[it] }.toSet()
            val added = newApp.filter { new.ids[it] !in oldIds }
            val removed = oldApp.filter { old.ids[it] !in newIds }
            val changed = newApp.filter { i -> oldIds[new.ids[i]]?.let { old.elements[it] != new.elements[i] } == true }
            val total = maxOf(oldApp.size, newApp.size, 1)
            val page = old.pageVersion != new.pageVersion || old.packageName != new.packageName || (added.size + removed.size).toDouble() / (2 * total) > PAGE_SHARE ||
                (oldApp.isNotEmpty() && removed.size.toDouble() / oldApp.size > PAGE_SHARE)
            return ScreenDiff(added, removed, changed, page, newApp)
        }
    }
}

/**
 * "Too frequent / limit reached" messages that appeared after an action (toasts, dialogs). Only
 * short texts that were not on screen before count: help pages that mention limits do not.
 */
object LimitNotice {
    private val WORDS = listOf(
        // Chinese: "too often / too fast", "quota used up", "come back later", throttling.
        "过于频繁", "太频繁", "频繁了", "操作太快", "手速太快", "请求过多", "访问量过大", "限流",
        "次数已用完", "次数不足", "额度已用完", "今日已用完", "今日上限", "今天的次数",
        "稍后再试", "稍后重试", "请稍后再", "休息一下", "明天再来", "明日再试", "暂时无法操作", "暂时被限制",
        // English (compacted: no spaces, lower case).
        "toomanyrequests", "toomanyattempts", "toomany", "ratelimit", "slowdown", "limitreached", "reachedthelimit",
        "reachedyourlimit", "dailylimit", "limitexceeded", "tryagainlater", "tryagaintomorrow", "temporarilyblocked",
        "temporarilyrestricted", "doingthattoooften",
    )
    private val REACHED = Regex("(已达|达到|超过|超出)[^，,。.!！?？]{0,6}上限")
    private const val MAX_CHARS = 120

    fun find(before: Frame?, after: Frame): String? {
        val earlier = before?.elements.orEmpty().mapNotNull { it.label }.map(::compact).toSet()
        return after.elements.filter { !it.editable && !it.system }.mapNotNull { it.label }.firstOrNull { t ->
            val c = compact(t)
            c.length <= MAX_CHARS && c !in earlier && (WORDS.any { it in c } || REACHED.containsMatchIn(c))
        }?.trim()
    }

    private fun compact(t: String) = t.filterNot(Char::isWhitespace).lowercase()
}

/**
 * Taps that reach other people (send, post, follow, apply…): these are paced, see [OutwardPacing].
 * States and views are not (已关注, 取消关注, 查看3条回复), nor asking for a verification code.
 */
object OutwardAction {
    private val WORDS = listOf("发送", "提交", "发布", "发表", "评论", "打招呼", "投递", "关注", "回复", "立即沟通", "send", "submit", "post", "reply", "comment", "follow")
    private val NOT = Regex("^(已|取消|查看)|验证码")
    private const val MAX_CHARS = 10

    fun matches(label: String?): Boolean {
        val l = label?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it.length <= MAX_CHARS } ?: return false
        if (NOT.containsMatchIn(l)) return false
        return WORDS.any { w -> if (w[0].code < 0x80) l == w || l.startsWith("$w ") || l.endsWith(" $w") else w in l }
    }
}
