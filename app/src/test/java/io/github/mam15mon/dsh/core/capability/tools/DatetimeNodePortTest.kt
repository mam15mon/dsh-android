package io.github.mam15mon.dsh.core.capability.tools

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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
            val window = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(10) }
            shadowOf(this).setAccessibilityWindowInfo(window)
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
        assertFalse(port.read().picker)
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
        val sure = node("caleandar_widget_sure", "确定", true)
        add(pager, month); add(root, date, time, pager, sure)
        var nodes = listOf(root, date, time, pager, month, sure)
        val port = DatetimeNodePort({ nodes })
        assertTrue(port.read().picker)
        nodes = emptyList()
        assertFalse(port.read().treeReadable)
        nodes = listOf(node("tv_text", "表单"))
        val closed = port.read()
        assertTrue(closed.treeReadable)
        assertFalse(closed.pickerFragmentsPresent)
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
    @Test fun `never clicks picker root even if root is clickable`() {
        val root = node("content", clickable = true)
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定")
        add(pager, month); add(root, date, time, pager, sure)
        val port = DatetimeNodePort({ listOf(root, date, time, pager, month, sure) })
        assertTrue(port.read().picker)
        assertFalse(port.dateView())
        assertFalse(port.confirm())
        assertTrue(shadowOf(root).performedActions.isEmpty())
    }
    @Test fun `rejects confirmation text other than exact expected text`() {
        for (label in listOf("提交", " 确定", "确定 ")) {
            val root = node("content")
            val date = node("tv_text", "2026年12月10日")
            val time = node("tv_text", "08:35")
            val pager = node("caleandar_widget_view_pager")
            val month = node("calendar_widget_month_pager")
            val sure = node("caleandar_widget_sure", label, true)
            add(pager, month); add(root, date, time, pager, sure)
            val port = DatetimeNodePort({ listOf(root, date, time, pager, month, sure) })
            assertFalse(port.read().picker)
            assertFalse(port.confirm())
            assertTrue(shadowOf(sure).performedActions.isEmpty())
        }
    }
    @Test fun `ignores descendants attributed to another window`() {
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定", true)
        val first = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(10) }
        val second = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(20) }
        listOf(root, date, time, pager, month).forEach { shadowOf(it).setAccessibilityWindowInfo(first) }
        shadowOf(sure).setAccessibilityWindowInfo(second)
        add(pager, month); add(root, date, time, pager, sure)
        val port = DatetimeNodePort({ listOf(root, date, time, pager, month, sure) })
        assertFalse(port.read().picker)
        assertFalse(port.confirm())
        assertTrue(shadowOf(sure).performedActions.isEmpty())
    }
    @Test fun `remaining picker fragments and unreadable partial trees do not show closure`() {
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定", true)
        add(pager, month); add(root, date, time, pager, sure)
        var nodes = listOf(root, date, time, pager, month, sure)
        val port = DatetimeNodePort({ nodes })
        assertTrue(port.read().picker)
        for (id in listOf("caleandar_widget_sure", "calendar_widget_month_pager", "sw_wheel_view_hour", "sw_wheel_view_minute", "tv_day")) {
            nodes = listOf(node("normal", "表单"), node(id))
            val state = port.read()
            assertTrue(state.pickerFragmentsPresent)
        }
        val leftover = node("tv_text", "加载中")
        add(root, leftover)
        nodes = listOf(node("normal", "表单"), leftover)
        assertTrue(port.read().pickerFragmentsPresent)
        nodes = listOf(node("normal"))
        assertFalse(port.read().treeReadable)
        nodes = listOf(date, time)
        assertTrue(port.read().pickerFragmentsPresent)
        nodes = emptyList()
        assertFalse(port.read().treeReadable)
    }
    @Test fun `known and unknown window ids cannot be mixed`() {
        val root = node("content")
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定", true)
        val unknown = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(-1) }
        shadowOf(sure).setAccessibilityWindowInfo(unknown)
        add(pager, month); add(root, date, time, pager, sure)
        val port = DatetimeNodePort({ listOf(root, date, time, pager, month, sure) })
        assertFalse(port.read().picker)
        assertFalse(port.confirm())
        assertTrue(shadowOf(sure).performedActions.isEmpty())
    }
    @Test fun `click cannot cross a different window ancestor`() {
        val root = node("content")
        val parent = node("parent", clickable = true)
        val date = node("tv_text", "2026年12月10日")
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定", true)
        val other = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(20) }
        shadowOf(parent).setAccessibilityWindowInfo(other)
        add(parent, date); add(pager, month); add(root, parent, time, pager, sure)
        val port = DatetimeNodePort({ listOf(root, parent, date, time, pager, month, sure) })
        assertFalse(port.read().picker)
        assertFalse(port.dateView())
        assertTrue(shadowOf(parent).performedActions.isEmpty())
    }
    @Test fun `clickable date behind another window is not recognized or clicked`() {
        val root = node("content")
        val parent = node("parent")
        val date = node("tv_text", "2026年12月10日", true)
        val time = node("tv_text", "08:35")
        val pager = node("caleandar_widget_view_pager")
        val month = node("calendar_widget_month_pager")
        val sure = node("caleandar_widget_sure", "确定", true)
        val other = AccessibilityWindowInfo.obtain().also { shadowOf(it).setId(20) }
        shadowOf(parent).setAccessibilityWindowInfo(other)
        add(parent, date); add(pager, month); add(root, parent, time, pager, sure)
        val port = DatetimeNodePort({ listOf(root, parent, date, time, pager, month, sure) })
        assertFalse(port.read().picker)
        assertFalse(port.dateView())
        assertTrue(shadowOf(date).performedActions.isEmpty())
    }
}
