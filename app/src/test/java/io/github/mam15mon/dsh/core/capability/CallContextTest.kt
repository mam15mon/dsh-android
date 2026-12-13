package io.github.mam15mon.dsh.core.capability

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CallContextTest {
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
