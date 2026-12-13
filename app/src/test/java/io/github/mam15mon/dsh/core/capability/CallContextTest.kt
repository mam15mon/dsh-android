package io.github.mam15mon.dsh.core.capability

import io.github.mam15mon.dsh.core.capability.tools.confirmRule
import io.github.mam15mon.dsh.core.model.RuleAction
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Trigger
import io.github.mam15mon.dsh.nativeextra.dispatchPrivileged
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CallContextTest {
    @Test fun pauseDuringOcrOrServiceBindingStopsOnlyThatRootsPrivilegedWrite() = runBlocking {
        val frame = StableIds().assign("shop", emptyList())
        val state = ScreenState()
        val writes = mutableListOf<String>()
        for (duringOcr in listOf(true, false)) {
            val ocr = CompletableDeferred<List<OcrLine>>()
            val service = CompletableDeferred<Unit>()
            var paused: String? = null
            suspend fun tap(sid: String) {
                val call = CallContext(sid, "tap", false)
                call.runAllowed = { it.substringBefore('/') != paused }
                call.checkBatchFrame(frame)
                val line = state.freshLine(frame, null, "加入", ocr.await())
                service.await()
                dispatchPrivileged(call, { true }) {
                    writes += sid
                    "${line.x},${line.y}"
                }
            }
            val lines = listOf(OcrLine("加入", 20, 40))
            if (!duringOcr) ocr.complete(lines)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { tap("a/child") }
            paused = "a"
            if (duringOcr) ocr.complete(lines)
            service.complete(Unit)
            try {
                pending.await()
                fail("Paused before dispatch")
            } catch (_: RunBlocked) {
                assertTrue(isActive)
            }
            tap("b")
        }
        assertEquals(listOf("b", "b"), writes)
    }

    @Test fun createAndUpdateWaitForApprovalOutsideTheExecutionBudget() = runBlocking {
        val spec = RuleSpec("提醒", Trigger.Manual, action = RuleAction.Agent("提醒我"))
        for (tool in listOf("rule_create", "rule_update")) {
            val call = CallContext("root/child", "one", false, viaEngine = true)
            val result = call.executeWithin(200) {
                val allowed = confirmRule(call, tool, spec) { sid, id, name, rule ->
                    assertEquals(listOf(call.sessionId, call.callId, tool), listOf(sid, id, name))
                    assertSame(spec, rule)
                    assertEquals("approve $tool", call.waitingFor)
                    delay(300)
                    true
                }
                assertTrue(allowed)
                ToolResult.text("saved")
            }
            assertTrue(result?.ok == true)
            assertNull(call.waitingFor)
        }
    }

    @Test fun pausedOrCancelledRuleApprovalCannotSave() = runBlocking {
        val spec = RuleSpec("提醒", Trigger.Manual, action = RuleAction.Agent("提醒我"))
        var saves = 0
        for (tool in listOf("rule_create", "rule_update")) {
            for (cancel in listOf(false, true)) {
                val call = CallContext("root", "one", false, viaEngine = true)
                var allowed = true
                call.runAllowed = { allowed }
                val answer = CompletableDeferred<Boolean>()
                val task = async(start = CoroutineStart.UNDISPATCHED) {
                    if (confirmRule(call, tool, spec) { _, _, _, _ -> answer.await() }) saves++
                }
                if (cancel) task.cancel() else allowed = false
                answer.complete(true)
                task.join()
                assertTrue(task.isCancelled)
                assertNull(call.waitingFor)
            }
        }
        assertEquals(0, saves)
    }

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
