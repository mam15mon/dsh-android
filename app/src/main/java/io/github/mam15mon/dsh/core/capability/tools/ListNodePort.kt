package io.github.mam15mon.dsh.core.capability.tools

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** AccessibilityNodeInfo stays in the process that owns the screen connection. */
internal class ListNodePort(private val container: AccessibilityNodeInfo) : ListValueSetter.Port {
    private var nodes = emptyList<Pair<ListValueSetter.Item, AccessibilityNodeInfo>>()

    override fun read(): ListValueSetter.Snapshot? {
        if (!container.refresh()) return null
        val bounds = Rect().also(container::getBoundsInScreen)
        val found = mutableListOf<Pair<ListValueSetter.Item, AccessibilityNodeInfo>>()
        fun walk(node: AccessibilityNodeInfo, marked: Boolean) {
            if (!node.isVisibleToUser) return
            val checked = if (Build.VERSION.SDK_INT >= 36) node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE else @Suppress("DEPRECATION") node.isChecked
            val selected = marked || node.isSelected || checked
            val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val rect = Rect().also(node::getBoundsInScreen)
            if (text != null && !rect.isEmpty && Rect.intersects(bounds, rect) && node != container)
                found += ListValueSetter.Item(text, rect.top, rect.bottom, selected) to node
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, selected) }
        }
        walk(container, false)
        nodes = found
        return ListValueSetter.Snapshot(found.map { it.first }, bounds.centerY())
    }

    override fun click(item: ListValueSetter.Item): Boolean {
        var node = nodes.firstOrNull { it.first == item }?.second
        while (node != null && node != container) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            node = node.parent
        }
        return false
    }
    override fun scroll(forward: Boolean) = container.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    override fun waitForPoll() = Thread.sleep(200)

    companion object {
        fun container(seed: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            var node = seed
            while (node != null) {
                if (node.isScrollable) return node
                node = node.parent
            }
            return null
        }
    }
}
