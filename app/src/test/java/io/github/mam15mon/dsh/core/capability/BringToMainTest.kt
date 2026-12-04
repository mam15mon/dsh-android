package io.github.mam15mon.dsh.core.capability

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BringToMainTest {
    private val main = TaskRow(1, Display.DEFAULT_DISPLAY, "app", "", true, true)
    private val other = main.copy(taskId = 2, displayId = 5)
    private val session = main.copy(taskId = 3, displayId = 8)

    @Test fun prefersSessionDisplay() {
        assertEquals(session, findTaskOnAgentDisplay(listOf(main, other, session), session.displayId, "app"))
    }

    @Test fun findsAnotherDisplayWithoutSessionMatch() {
        val rows = listOf(main, session.copy(packageName = "other"), other)
        assertEquals(other, findTaskOnAgentDisplay(rows, session.displayId, "app"))
        assertEquals(other, findTaskOnAgentDisplay(rows, null, "app"))
    }

    @Test fun ignoresMainDisplayAndOtherPackages() {
        val rows = listOf(main, other.copy(packageName = "other"))
        assertNull(findTaskOnAgentDisplay(rows, other.displayId, "app"))
    }
}
