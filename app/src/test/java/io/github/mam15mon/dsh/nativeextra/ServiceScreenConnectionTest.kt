package io.github.mam15mon.dsh.nativeextra

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.os.DeadObjectException
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mam15mon.dsh.core.capability.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class ServiceScreenConnectionTest {
    @Test fun collectionReportsOnlyActualOverflowAndKeepsVisitingShallowerSiblings() {
        val service = ServiceScreen { _, _ -> error("Unexpected command") }
        fun node() = AccessibilityNodeInfo().apply { text = "Visible"; isVisibleToUser = true }
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val elements = mutableListOf<UiElement>()
        try {
            val root = node()
            var child = root
            repeat(40) { child = node().also { shadowOf(child).addChild(it) } }
            shadowOf(root).addChild(node().apply { text = "Sibling" })
            assertEquals(true, service.walk(root, 0, false, nodes, elements))
            assertEquals(41, elements.size)
            assertEquals("Sibling", elements.last().text)
            val list = node()
            repeat(1500 - elements.size - 1) { shadowOf(list).addChild(node()) }
            assertEquals(false, service.walk(list, 0, false, nodes, elements))
            assertEquals(1500, elements.size)
            assertEquals(false, service.walk(node().apply { isVisibleToUser = false }, 0, false, nodes, elements))
            assertEquals(true, service.walk(node(), 0, false, nodes, elements))
            assertEquals(1500, nodes.size)
        } finally {
            service.close()
        }
    }

    private class FakeUi(val info: AccessibilityServiceInfo?)

    private class Fixture {
        var info: AccessibilityServiceInfo? = AccessibilityServiceInfo()
        var configureError: RuntimeException? = null
        var idleError: Exception? = null
        var disconnectError: Exception? = null
        val opened = mutableListOf<FakeUi>()
        val configured = mutableListOf<AccessibilityServiceInfo>()
        val idleWaits = mutableListOf<Pair<Long, Long>>()
        val disconnected = mutableListOf<FakeUi>()
        val connection = ServiceScreen.AutomationConnection(
            connect = { FakeUi(info).also { opened += it } },
            serviceInfo = { it.info },
            setServiceInfo = { _, info ->
                configureError?.let { throw it }
                configured += info
            },
            waitForIdle = { _, idle, timeout ->
                idleWaits += idle to timeout
                idleError?.let { throw it }
            },
            disconnect = {
                disconnected += it
                disconnectError?.let { throw it }
            },
        )
    }

    @Test fun idleTimeoutKeepsConnectionAndConfiguredFlags() {
        val fixture = Fixture().apply {
            info!!.flags = AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            idleError = TimeoutException("Window is still updating")
        }
        val first = fixture.connection.use { it }

        assertSame(first, fixture.connection.use { it })
        assertEquals(listOf(first), fixture.opened)
        assertEquals(listOf(100L to 1_500L), fixture.idleWaits)
        assertEquals(emptyList<FakeUi>(), fixture.disconnected)
        assertEquals(
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS,
            fixture.configured.single().flags,
        )
    }

    @Test fun missingServiceInfoStillAllowsConnectionReuse() {
        val fixture = Fixture().apply { info = null }
        val first = fixture.connection.use { it }

        assertSame(first, fixture.connection.use { it })
        assertEquals(listOf(first), fixture.opened)
        assertEquals(emptyList<AccessibilityServiceInfo>(), fixture.configured)
        assertEquals(listOf(100L to 1_500L), fixture.idleWaits)
    }

    @Test fun configurationFailureDisconnectsAndAllowsNextCallToConnect() {
        val failure = IllegalArgumentException("Service info rejected")
        val fixture = Fixture().apply { configureError = failure }

        assertSame(failure, assertThrows(IllegalArgumentException::class.java) {
            fixture.connection.use { throw AssertionError("Operation ran after configuration failed") }
        })
        assertEquals(fixture.opened, fixture.disconnected)
        assertEquals(1, fixture.disconnected.size)

        fixture.configureError = null
        val recovered = fixture.connection.use { it }
        assertNotSame(fixture.disconnected.single(), recovered)
        assertEquals(2, fixture.opened.size)
    }

    @Test fun unexpectedIdleFailureDisconnectsAndPreservesTheOriginalError() {
        val failure = IllegalStateException("Could not check idle")
        val cleanupFailure = IllegalStateException("Could not disconnect")
        val fixture = Fixture().apply {
            idleError = failure
            disconnectError = cleanupFailure
        }

        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            fixture.connection.use { throw AssertionError("Operation ran after the idle check failed") }
        })
        assertEquals(listOf(cleanupFailure), failure.suppressed.toList())
        assertEquals(fixture.opened, fixture.disconnected)
    }

    @Test fun disconnectedOperationResetsAndReusesTheNewConnection() {
        val fixture = Fixture()
        val first = fixture.connection.use { it }

        val recovered = fixture.connection.use {
            if (it === first) throw IllegalStateException("UiAutomation not connected, state: DISCONNECTED")
            it
        }

        assertNotSame(first, recovered)
        assertEquals(listOf(first), fixture.disconnected)
        assertEquals(listOf(first, recovered), fixture.opened)
        assertSame(recovered, fixture.connection.use { it })
    }

    @Test fun secondDisconnectionClearsTheConnectionWithoutAnExtraRetry() {
        val failure = InvocationTargetException(DeadObjectException())
        val fixture = Fixture()

        assertSame(failure, assertThrows(InvocationTargetException::class.java) {
            fixture.connection.use { throw failure }
        })
        assertEquals(2, fixture.opened.size)
        assertEquals(fixture.opened, fixture.disconnected)
        assertNotSame(fixture.disconnected.last(), fixture.connection.use { it })
        assertEquals(3, fixture.opened.size)
    }

    @Test fun unrelatedIllegalStateKeepsTheConnection() {
        val failure = IllegalStateException("Screenshot unavailable or protected")
        val fixture = Fixture()
        val first = fixture.connection.use { it }

        assertSame(failure, assertThrows(IllegalStateException::class.java) { fixture.connection.use { throw failure } })
        assertSame(first, fixture.connection.use { it })
        assertEquals(listOf(first), fixture.opened)
        assertEquals(emptyList<FakeUi>(), fixture.disconnected)
    }
}
