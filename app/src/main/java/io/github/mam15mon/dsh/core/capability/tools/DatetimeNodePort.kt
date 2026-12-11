package io.github.mam15mon.dsh.core.capability.tools

import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect

/** Accesses only nodes belonging to a recognized picker. Each read obtains fresh nodes. */
internal class DatetimeNodePort(private val nodes: () -> List<AccessibilityNodeInfo>, private val lock: Any = Any()) : DatetimeSetter.Port {
    private var root: AccessibilityNodeInfo? = null
    private var boundRoot: AccessibilityNodeInfo? = null
    private var boundPackage: String? = null
    private var date: AccessibilityNodeInfo? = null
    private var time: AccessibilityNodeInfo? = null
    private var pager: AccessibilityNodeInfo? = null
    private var monthPager: AccessibilityNodeInfo? = null
    private var hour: AccessibilityNodeInfo? = null
    private var minute: AccessibilityNodeInfo? = null
    private var sure: AccessibilityNodeInfo? = null
    private var dayNodes = emptyList<AccessibilityNodeInfo>()
    private fun id(n: AccessibilityNodeInfo) = n.viewIdResourceName?.substringAfterLast(":id/")
    private fun sameWindow(a: AccessibilityNodeInfo, b: AccessibilityNodeInfo): Boolean {
        val x = a.windowId
        val y = b.windowId
        return x >= 0 && y >= 0 && x != Int.MAX_VALUE && y != Int.MAX_VALUE && x == y
    }
    private fun text(n: AccessibilityNodeInfo) = n.text?.toString()?.trim().orEmpty()
    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var node = n
        repeat(5) {
            val current = node ?: return false
            if (current == root || pager?.let { !sameWindow(it, current) } != false) return false
            if (current.isClickable) return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node = current.parent
        }
        return false
    }
    private fun descendants(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser || !sameWindow(root, n)) return
            result += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(::walk)
        }
        walk(root)
        return result
    }
    override fun read(): DatetimeSetter.State = synchronized(lock) {
        val all = nodes().filter { it.isVisibleToUser }
        val pagers = all.filter { id(it) == "caleandar_widget_view_pager" }
        pager = pagers.singleOrNull()
        val datePattern = Regex("[0-9]{4}年[0-9]{1,2}月[0-9]{1,2}日")
        val timePattern = Regex("[0-9]{2}:[0-9]{2}")
        root = null
        var ancestor = pager
        while (ancestor != null && pager?.let { sameWindow(it, ancestor!!) } == true) {
            val children = descendants(ancestor).filter { sameWindow(pager!!, it) }
            val labels = children.filter { id(it) == "tv_text" }
            if (labels.count { datePattern.matches(text(it)) } == 1 && labels.count { timePattern.matches(text(it)) } == 1) {
                root = ancestor
                break
            }
            ancestor = ancestor.parent
        }
        root?.let { boundRoot = it }
        root?.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { boundPackage = it }
        val scoped = root?.let(::descendants).orEmpty().filter { pager?.let { p -> sameWindow(p, it) } == true }
        val labels = scoped.filter { id(it) == "tv_text" }
        date = labels.filter { datePattern.matches(text(it)) }.singleOrNull()
        time = labels.filter { timePattern.matches(text(it)) }.singleOrNull()
        monthPager = scoped.filter { id(it) == "calendar_widget_month_pager" }.singleOrNull()
        hour = scoped.filter { id(it) == "sw_wheel_view_hour" }.singleOrNull()
        minute = scoped.filter { id(it) == "sw_wheel_view_minute" }.singleOrNull()
        sure = scoped.filter { id(it) == "caleandar_widget_sure" && it.text?.toString() == "确定" }.singleOrNull()
        val calendar = monthPager?.let(::descendants).orEmpty().filter { id(it) == "tv_day" && pager?.let { p -> sameWindow(p, it) } == true }
        val month = calendar.mapNotNull { Regex("^([0-9]{1,2})月$").matchEntire(text(it))?.groupValues?.get(1)?.toIntOrNull() }.distinct().singleOrNull()
        dayNodes = calendar.filter { text(it).matches(Regex("[0-9]{1,2}")) }
        val dateText = date?.let { Regex("^(\\d{4})年(\\d{1,2})月(\\d{1,2})日$").matchEntire(text(it)) }?.let {
            "%04d-%02d-%02d".format(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())
        }
        val pickerIds = setOf("caleandar_widget_view_pager", "calendar_widget_month_pager", "sw_wheel_view_hour", "sw_wheel_view_minute", "caleandar_widget_sure", "tv_day")
        fun withinBoundRoot(node: AccessibilityNodeInfo): Boolean {
            val original = boundRoot ?: return false
            var current: AccessibilityNodeInfo? = node
            while (current != null && sameWindow(original, current)) {
                if (current == original) return true
                current = current.parent
            }
            return false
        }
        val remaining = all.any {
            id(it) in pickerIds || (id(it) == "tv_text" &&
                (withinBoundRoot(it) || datePattern.matches(text(it)) || timePattern.matches(text(it))))
        }
        val readable = boundPackage != null && all.any {
            it.packageName?.toString() == boundPackage && (it.text?.isNotBlank() == true || it.contentDescription?.isNotBlank() == true)
        }
        DatetimeSetter.State(dateText, time?.let(::text), pager != null && date != null && time != null && sure != null && (monthPager != null || (hour != null && minute != null)), month, dayNodes.size, hour != null && minute != null, readable, remaining)
    }
    override fun dateView() = synchronized(lock) { click(date) }
    override fun timeView() = synchronized(lock) { click(time) }
    override fun page(forward: Boolean) = synchronized(lock) { monthPager?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == true }
    override fun clickDay(day: String, index: Int) = synchronized(lock) {
        val rows = dayNodes.map { Rect().also(it::getBoundsInScreen).centerY() }.distinct().sorted()
        val number = day.toIntOrNull()
        val candidates = dayNodes.filter { text(it) == day }.sortedBy { node ->
            val y = Rect().also(node::getBoundsInScreen).centerY()
            if ((number != null && number <= 7 && rows.size > 1 && y == rows.last()) ||
                (number != null && number >= 23 && rows.size > 1 && y == rows.first())) 1 else 0
        }
        click(candidates.getOrNull(index))
    }
    override fun wheel(hour: Boolean): ListValueSetter.Port? = synchronized(lock) {
        val container = if (hour) this.hour else minute
        container ?: return@synchronized null
        val base = ListNodePort(container, lock)
        object : ListValueSetter.Port {
            private var raw: ListValueSetter.Snapshot? = null
            override fun read(): ListValueSetter.Snapshot? {
                val snapshot = base.read()?.also { raw = it } ?: return null
                val shown = this@DatetimeNodePort.read().time?.let { if (hour) it.substringBefore(':') else it.substringAfter(':', "") }
                return snapshot.copy(items = snapshot.items.map { it.copy(selected = it.text == shown) })
            }
            override fun click(item: ListValueSetter.Item): Boolean {
                // The synthetic selection flag is not part of the underlying node identity.
                val original = raw?.items?.singleOrNull { it.text == item.text && it.top == item.top && it.bottom == item.bottom } ?: return false
                return base.click(original)
            }
            override fun scroll(forward: Boolean) = base.scroll(forward)
        }
    }
    override fun confirm() = synchronized(lock) { click(sure) }
}
