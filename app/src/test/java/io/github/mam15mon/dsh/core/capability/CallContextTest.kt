package io.github.mam15mon.dsh.core.capability

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CallContextTest {
    @Test fun unconfirmedWriteNeedsNewReadOnSameRootAndDisplay() = runBlocking {
        val guard = ScreenWriteGuard()
        val args = buildJsonObject { put("node", "e1") }
        var writes = 0
        suspend fun write(sid: String, input: JsonObject = args) = guard.invoke(sid, 7, "screen_tap", input) {
            writes++
            ToolResult.text("""{"action_sent":true,"expected_result":null}""")
        }
        suspend fun read(sid: String, display: Int) = guard.invoke(sid, display, "screen_read", JsonObject(emptyMap())) {
            ToolResult.text("tree").withOutcome(ActionOutcome.ReadUnchanged)
        }
        assertTrue(write("a/child").ok)
        assertTrue(write("b").ok)
        read("b", 7)
        read("a", 0)
        assertEquals("unresolved_write", write("a", JsonObject(args + ("expect" to args))).errorCode)
        assertEquals(2, writes)
        read("a", 7)
        assertTrue(write("a/child").ok)
        assertEquals(3, writes)
    }

    @Test fun failedExpectationIsNotEquivalentToAnUnsentAction() = runBlocking {
        val guard = ScreenWriteGuard()
        suspend fun send(sent: Boolean) = guard.invoke("a", 0, "screen_key", JsonObject(emptyMap())) {
            ToolResult.error("expect_unconfirmed", """{"action_sent":$sent,"expected_result":false}""")
        }
        assertEquals("expect_unconfirmed", send(false).errorCode)
        assertEquals("expect_unconfirmed", send(true).errorCode)
        assertEquals("unresolved_write", send(true).errorCode)
    }

    @Test fun blockedAfterWaitCannotDispatch() = runBlocking {
        val call = CallContext("root/child", "one", false)
        var allowed = true
        call.runAllowed = { assertEquals("root/child", it); allowed }
        try {
            call.waitFor("permission") { allowed = false; true }
            fail("A late grant must not resume a blocked call")
        } catch (_: RunBlocked) {
            assertNull(call.waitingFor)
        }
        assertTrue(isActive)
    }

    @Test fun userWaitCanOutlastExecutionButExecutionStillTimesOut() = runBlocking {
        val call = CallContext("root", "one", false)
        assertTrue(ToolDescriptor.USER_WAIT_MS >= 900_000L)
        val result = call.executeWithin(200) {
            call.waitFor("approval") { delay(300) }
            ToolResult.text("done")
        }
        assertTrue(result?.ok == true)
        withTimeout(5_000) {
            assertNull(call.executeWithin(100) {
                call.waitFor("permission") { delay(10) }
                awaitCancellation()
            })
        }
    }

    @Test fun cancellationDuringUserWaitIsNotAnExecutionTimeout() = runBlocking {
        val call = CallContext("root", "one", false)
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            call.executeWithin(500) {
                call.waitFor("unlock") { awaitCancellation() }
            }
        }
        assertEquals("unlock", call.waitingFor)
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        assertNull(call.waitingFor)
    }
}
