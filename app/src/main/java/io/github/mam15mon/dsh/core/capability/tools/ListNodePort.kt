package io.github.mam15mon.dsh.core.capability.tools

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** Each direct child is one item; descendants provide a label but do not inherit selection. */
internal class ListNodePort(private val container: AccessibilityNodeInfo, private val lock: Any = Any()) : ListValueSetter.Port {
    private var nodes = emptyList<Pair<ListValueSetter.Item, AccessibilityNodeInfo>>()
    override fun read(): ListValueSetter.Snapshot? = synchronized(lock) {
        if (!container.refresh()) return@synchronized null
        val bounds = Rect().also(container::getBoundsInScreen)
        val found = mutableListOf<Pair<ListValueSetter.Item, AccessibilityNodeInfo>>()
        fun marked(node: AccessibilityNodeInfo): Boolean {
            val checked = if (Build.VERSION.SDK_INT >= 36) node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE else @Suppress("DEPRECATION") node.isChecked
            return node.isSelected || checked
        }
        fun labels(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val text = node.text?.toString()?.trim().orEmpty().ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (text.isNotEmpty()) return listOf(node)
            return (0 until node.childCount).flatMap { node.getChild(it)?.let(::labels).orEmpty() }
        }
        for (i in 0 until container.childCount) {
            val child = container.getChild(i) ?: continue
            if (!child.isVisibleToUser) continue
            val label = labels(child).singleOrNull() ?: continue
            val text = label.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: label.contentDescription?.toString()?.trim().orEmpty()
            val rect = Rect().also(child::getBoundsInScreen)
            if (!rect.isEmpty && Rect.intersects(bounds, rect))
                found += ListValueSetter.Item(text, rect.top, rect.bottom, marked(child) || (label != child && marked(label))) to child
        }
        nodes = found
        ListValueSetter.Snapshot(found.map { it.first }, bounds.centerY())
    }
    override fun click(item: ListValueSetter.Item): Boolean = synchronized(lock) {
        val node = nodes.firstOrNull { it.first == item }?.second ?: return@synchronized false
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
    override fun scroll(forward: Boolean): Boolean = synchronized(lock) {
        container.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }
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
