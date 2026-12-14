package io.github.mam15mon.dsh.service

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class DshAccessibilityServiceTest {
    private fun node() = AccessibilityNodeInfo().apply {
        packageName = "shop"
        text = "Visible"
        isVisibleToUser = true
    }

    private fun window(type: Int, root: AccessibilityNodeInfo) = AccessibilityWindowInfo.obtain().also {
        shadowOf(it).setType(type)
        shadowOf(it).setRoot(root)
    }

    @Test fun onlyOmittedVisibleNodesMarkTheirOwnWindowTypeIncomplete() {
        val service = Robolectric.buildService(DshAccessibilityService::class.java).get()
        val root = node()
        var child = root
        repeat(39) { child = node().also { shadowOf(child).addChild(it) } }
        val last = node().apply { isVisibleToUser = false }
        shadowOf(child).addChild(last)
        shadowOf(service).setRootInActiveWindow(root)
        assertFalse(service.snapshot().appTruncated)
        last.isVisibleToUser = true
        val partial = service.snapshot()
        assertEquals(40, partial.elements.size)
        assertTrue(partial.appTruncated)
        assertFalse(partial.systemTruncated)
        shadowOf(service).setWindowsOnDisplay(0, listOf(
            window(AccessibilityWindowInfo.TYPE_APPLICATION, node()),
            window(AccessibilityWindowInfo.TYPE_SYSTEM, root),
        ))
        val system = service.snapshot()
        assertFalse(system.appTruncated)
        assertTrue(system.systemTruncated)
        assertEquals(40, system.elements.count { it.system })
    }
}
