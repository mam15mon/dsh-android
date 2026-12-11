package io.github.mam15mon.dsh.core.capability.tools

import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DatetimeNodePortTest {
    private fun node(id: String, value: String = "", clickable: Boolean = false): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain().apply {
            packageName = "example"
            viewIdResourceName = "example:id/$id"
            text = value
            isVisibleToUser = true
            isClickable = clickable
        }
    private fun add(parent: AccessibilityNodeInfo, vararg children: AccessibilityNodeInfo) {
        children.forEach { shadowOf(parent).addChild(it) }
    }
    @Test fun `binds picker to smallest ancestor and ignores other windows and submit`() {
        val outer = node("window", clickable = true)
        val root = node("content")
        val date = node("tv_text", "2026年12月10日", true)
        val time = node("tv_text", "08:35", true)
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val label = node("tv_day", "12月")
        val sure = node("caleandar_widget_sure", "确定", true)
        val submit = node("caleandar_widget_sure", "确定", true)
        add(month, label); add(pager, month); add(root, date, time, pager, sure); add(outer, root, submit)
        val elsewhere = node("window")
        add(elsewhere, node("tv_text", "2025年01月01日"), node("tv_text", "01:01"), node("caleandar_widget_sure", "确定", true))
        var clicked = 0
        shadowOf(sure).setOnPerformActionListener { _, _ -> clicked++; true }
        val port = DatetimeNodePort({ listOf(outer, root, date, time, pager, month, label, sure, submit, elsewhere) })
        val state = port.read()
        assertTrue(state.picker)
        assertEquals("2026-12-10", state.date)
        assertTrue(port.confirm())
        assertEquals(1, clicked)
        assertTrue(shadowOf(submit).performedActions.isEmpty())
    }
    @Test fun `cannot click ancestors outside picker and cannot use external confirmation`() {
        val outer = node("window", clickable = true)
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val submit = node("caleandar_widget_sure", "确定", true)
        add(pager, month); add(root, date, time, pager); add(outer, root, submit)
        val port = DatetimeNodePort({ listOf(outer, root, date, time, pager, month, submit) })
        assertTrue(port.read().picker)
        assertFalse(port.dateView())
        assertFalse(port.confirm())
        assertTrue(shadowOf(outer).performedActions.isEmpty())
        assertTrue(shadowOf(submit).performedActions.isEmpty())
    }
    @Test fun `does not combine controls from separate windows`() {
        val first = node("window")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        add(pager, month); add(first, pager)
        val second = node("window")
        val date = node("tv_text", "2026年12月10日", true)
        val time = node("tv_text", "08:35", true)
        add(second, date, time)
        val port = DatetimeNodePort({ listOf(first, pager, month, second, date, time) })
        assertFalse(port.read().picker)
        assertFalse(port.dateView())
    }
    @Test fun `closure requires same app tree and pager disappearance`() {
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        add(pager, month); add(root, date, time, pager)
        var nodes = listOf(root, date, time, pager, month)
        val port = DatetimeNodePort({ nodes })
        assertTrue(port.read().picker)
        nodes = emptyList()
        assertFalse(port.read().treeReadable)
        nodes = listOf(node("normal"))
        val closed = port.read()
        assertTrue(closed.treeReadable)
        assertFalse(closed.pagerPresent)
    }
    @Test fun `prefers current month cell over edge cell`() {
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val edge = node("tv_day", "2", true).apply { setBoundsInScreen(Rect(0, 500, 50, 550)) }
        val current = node("tv_day", "2", true).apply { setBoundsInScreen(Rect(0, 100, 50, 150)) }
        val middle = node("tv_day", "15").apply { setBoundsInScreen(Rect(0, 300, 50, 350)) }
        var clicked = ""
        shadowOf(edge).setOnPerformActionListener { _, _ -> clicked = "edge"; true }
        shadowOf(current).setOnPerformActionListener { _, _ -> clicked = "current"; true }
        add(month, edge, middle, current); add(pager, month); add(root, date, time, pager)
        val port = DatetimeNodePort({ listOf(root, date, time, pager, month, edge, current, middle) })
        port.read()
        assertTrue(port.clickDay("2", 0))
        assertEquals("current", clicked)
    }
}
