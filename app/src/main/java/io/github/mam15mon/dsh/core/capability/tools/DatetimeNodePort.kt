package io.github.mam15mon.dsh.core.capability.tools

import android.view.accessibility.AccessibilityNodeInfo

/** Accesses only nodes belonging to a recognized picker. Each read obtains fresh nodes. */
internal class DatetimeNodePort(private val nodes: () -> List<AccessibilityNodeInfo>, private val lock: Any = Any()) : DatetimeSetter.Port {
    private var date: AccessibilityNodeInfo? = null
    private var time: AccessibilityNodeInfo? = null
    private var pager: AccessibilityNodeInfo? = null
    private var monthPager: AccessibilityNodeInfo? = null
    private var hour: AccessibilityNodeInfo? = null
    private var minute: AccessibilityNodeInfo? = null
    private var sure: AccessibilityNodeInfo? = null
    private var dayNodes = emptyList<AccessibilityNodeInfo>()
    private fun id(n: AccessibilityNodeInfo) = n.viewIdResourceName?.substringAfterLast(":id/")
    private fun text(n: AccessibilityNodeInfo) = n.text?.toString()?.trim().orEmpty()
    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var node = n
        repeat(5) {
            val current = node ?: return false
            if (current.isClickable) return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node = current.parent
        }
        return false
    }
    private fun descendants(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            result += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(::walk)
        }
        walk(root)
        return result
    }
    override fun read(): DatetimeSetter.State = synchronized(lock) {
        val all = nodes().filter { it.isVisibleToUser }
        pager = all.filter { id(it) == "caleandar_widget_view_pager" }.singleOrNull()
        val labels = all.filter { id(it) == "tv_text" }
        date = labels.filter { text(it).matches(Regex("[0-9]{4}年[0-9]{1,2}月[0-9]{1,2}日")) }.singleOrNull()
        time = labels.filter { text(it).matches(Regex("[0-9]{2}:[0-9]{2}")) }.singleOrNull()
        monthPager = all.filter { id(it) == "calendar_widget_month_pager" }.singleOrNull()
        hour = all.filter { id(it) == "sw_wheel_view_hour" }.singleOrNull()
        minute = all.filter { id(it) == "sw_wheel_view_minute" }.singleOrNull()
        sure = all.filter { id(it) == "caleandar_widget_sure" && text(it) == "确定" }.singleOrNull()
        val calendar = monthPager?.let(::descendants).orEmpty().filter { id(it) == "tv_day" }
        val month = calendar.mapNotNull { Regex("^([0-9]{1,2})月$").matchEntire(text(it))?.groupValues?.get(1)?.toIntOrNull() }.distinct().singleOrNull()
        dayNodes = calendar.filter { text(it).matches(Regex("[0-9]{1,2}")) }
        val dateText = date?.let { Regex("^(\\d{4})年(\\d{1,2})月(\\d{1,2})日$").matchEntire(text(it)) }?.let {
            "%04d-%02d-%02d".format(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())
        }
        DatetimeSetter.State(dateText, time?.let(::text), pager != null && date != null && time != null && (monthPager != null || (hour != null && minute != null)), month, dayNodes.size, hour != null && minute != null)
    }
    override fun dateView() = synchronized(lock) { click(date) }
    override fun timeView() = synchronized(lock) { click(time) }
    override fun page(forward: Boolean) = synchronized(lock) { monthPager?.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == true }
    override fun clickDay(day: String, index: Int) = synchronized(lock) { click(dayNodes.filter { text(it) == day }.getOrNull(index)) }
    override fun wheel(hour: Boolean): ListValueSetter.Port? = synchronized(lock) {
        val container = if (hour) this.hour else minute
        container ?: return@synchronized null
        val base = ListNodePort(container, lock)
        object : ListValueSetter.Port {
            override fun read(): ListValueSetter.Snapshot? {
                val snapshot = base.read() ?: return null
                val shown = this@DatetimeNodePort.read().time?.let { if (hour) it.substringBefore(':') else it.substringAfter(':', "") }
                return snapshot.copy(items = snapshot.items.map { it.copy(selected = it.text == shown) })
            }
            override fun click(item: ListValueSetter.Item): Boolean {
                // The synthetic selection flag is not part of the underlying node identity.
                val raw = base.read()?.items?.singleOrNull { it.text == item.text && it.top == item.top && it.bottom == item.bottom } ?: return false
                return base.click(raw)
            }
            override fun scroll(forward: Boolean) = base.scroll(forward)
        }
    }
    override fun confirm() = synchronized(lock) { click(sure) }
}
