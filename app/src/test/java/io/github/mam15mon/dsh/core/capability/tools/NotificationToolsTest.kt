package io.github.mam15mon.dsh.core.capability.tools

import android.app.Application
import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import io.github.mam15mon.dsh.core.capability.CallContext
import io.github.mam15mon.dsh.core.capability.Content
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.service.DshNotificationListener
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class NotificationToolsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val settings = SettingsRepository(app)
    private val tool = NotificationTools(app, settings).tools.single { it.name == "notification_list" }
    private val listener = DshNotificationListener()

    @Before fun connect() = listener.onListenerConnected()
    @After fun disconnect() = listener.onListenerDisconnected()

    @Suppress("DEPRECATION")
    private fun post(id: Int, pkg: String = "chat") {
        val n = Notification().apply { extras.putString(Notification.EXTRA_TITLE, "message$id") }
        shadowOf(listener).addActiveNotification(StatusBarNotification(pkg, pkg, id, null, 1, 1, 0, n, Process.myUserHandle(), id.toLong()))
    }

    private fun list(offset: Int? = null, limit: Int? = null, pkg: String? = null) = runBlocking {
        val args = buildJsonObject {
            if (offset != null) put("offset", offset)
            if (limit != null) put("limit", limit)
            if (pkg != null) put("package", pkg)
        }
        (tool.invoke(args, CallContext("test", "page", false)).content.single() as Content.Text).text
    }

    @Test fun filterAndSortBeforeCountingAndPaging() {
        runBlocking { settings.setNotificationBlocked(setOf("blocked")) }
        post(2); post(5, "blocked"); post(1); post(4, "other"); post(3)
        val all = list(limit = 1)
        assertTrue(all.contains("[other] message4"))
        assertTrue(all.endsWith("(next offset=1, 3 remaining)"))
        val page = list(1, 1, "chat")
        assertTrue(page.contains("[chat] message2"))
        assertTrue(page.endsWith("(next offset=2, 1 remaining)"))
        val last = list(2, 1, "chat")
        assertTrue(last.contains("[chat] message1"))
        assertFalse(last.contains("offset="))
        assertTrue(list(pkg = "blocked").contains("user blocked"))
        assertEquals("No notifications.", list(pkg = "missing"))
    }

    @Test fun defaultsAndBounds() {
        repeat(101) { post(it) }
        assertTrue(list().endsWith("(next offset=10, 91 remaining)"))
        assertTrue(list(-1, 0).endsWith("(next offset=1, 100 remaining)"))
        assertTrue(list(0, Int.MAX_VALUE).endsWith("(next offset=100, 1 remaining)"))
        assertEquals("No notifications.", list(Int.MAX_VALUE))
    }
}
