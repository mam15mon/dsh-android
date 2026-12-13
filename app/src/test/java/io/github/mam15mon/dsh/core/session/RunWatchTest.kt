package io.github.mam15mon.dsh.core.session

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunWatchTest {
    private val first = UserWait(WaitKind.Question, 1_000)
    private val second = UserWait(WaitKind.Permission, 6_000)
    private val watch = RunWatch(mapOf("a" to first, "b" to second))
    private fun checkpoint(seq: Long, w: RunWatch) = LoggedEvent(seq, RunWatch.EVENT, 100, w.checkpoint())

    @Test fun remindersAndPauseUseTheOriginalRequestClock() {
        assertEquals(60_000L, first.nextTick(1_000))
        assertEquals(1L, first.nextTick(60_999))
        assertEquals(60_000L, first.nextTick(61_000))
        assertEquals(1L, first.nextTick(900_999))
        assertEquals(0L, first.nextTick(901_000))
        assertEquals(watch, watch.paused("a", first.since, 900_999))
        assertEquals(watch, watch.paused("b", second.since, 901_000))
        val paused = watch.paused("a", first.since, 901_000)
        assertEquals(RunHold.Timeout, paused.hold)
        assertEquals(WaitKind.Question, paused.blockedOn)
        assertEquals(watch.waits, paused.waits)
        val resumed = paused.resumed(950_000)
        assertNull(resumed.hold)
        assertEquals(2, resumed.waits.size)
        assertEquals(resumed, resumed.paused("a", first.since, 2_000_000))
        assertEquals(watch, watch.paused("gone", first.since, 2_000_000))
    }

    @Test fun pausedDecisionCannotEscapeOrResumeAnotherSession() = runBlocking {
        val a = MutableStateFlow(SessionLive("a", running = true, watch = watch.copy(hold = RunHold.Manual)))
        val b = MutableStateFlow(SessionLive("b", running = true))
        val answer = async(start = CoroutineStart.UNDISPATCHED) { a.awaitRun() }
        assertTrue(b.awaitRun())
        assertFalse(answer.isCompleted)
        a.value = a.value.copy(watch = a.value.watch.resumed(123))
        assertTrue(answer.await())
        assertTrue(b.value.active)
        for (hold in RunHold.entries.filterNot { it.resumable }) {
            val stopped = watch.copy(hold = hold)
            a.value = a.value.copy(watch = stopped.resumed(456))
            assertFalse(a.awaitRun())
            assertTrue(b.awaitRun())
        }
    }

    @Test fun restoreNeverRebuildsCardsAndHonoursLaterClearAtSameTimestamp() {
        val paused = checkpoint(-1, watch.paused("a", first.since, 901_000))
        val restored = RunWatch.restore(listOf(paused))
        assertEquals(RunHold.Expired, restored.hold)
        assertEquals(WaitKind.Question, restored.blockedOn)
        assertTrue(restored.waits.isEmpty())
        assertEquals(restored, restored.resumed(5_000))
        assertEquals(RunHold.Expired, RunWatch.restore(listOf(checkpoint(-3, watch))).hold)
        assertEquals(RunWatch(), RunWatch.restore(listOf(checkpoint(-2, RunWatch()), paused)))
    }

    @Test fun restoredRequestsRemainReviewOnlyAfterDismissalAndReload() {
        for (original in listOf(watch, RunWatch(hold = RunHold.Manual), watch.copy(hold = RunHold.Timeout))) {
            val pending = checkpoint(-1, original)
            val restored = RunWatch.restore(listOf(pending))
            assertEquals(RunHold.Expired, restored.hold)
            assertTrue(SessionLive("a", watch = restored).reviewOnly)
            val history = listOf(checkpoint(-3, RunWatch()), checkpoint(-2, restored), pending)
            val after = SessionLive("a", events = history, watch = RunWatch.restore(history))
            assertFalse(after.blocked)
            assertTrue(after.reviewOnly)
            assertFalse(after.localRunAllowed)
            val next = after.copy(events = history + LoggedEvent(5, "turn/start", 120, JsonObject(emptyMap())))
            assertFalse(next.reviewOnly)
            assertTrue(next.localRunAllowed)
        }
        assertFalse(SessionLive("a", events = listOf(checkpoint(-1, watch), checkpoint(-2, RunWatch()))).reviewOnly)
    }

    @Test fun bridgeRejectsHeldWorkWithoutWaitingForTheSdkLog() {
        val a = SessionLive("a", running = true)
        val b = SessionLive("b", running = true)
        assertTrue(a.localRunAllowed)
        for (hold in RunHold.entries) assertFalse(a.copy(watch = RunWatch(hold = hold)).localRunAllowed)
        assertFalse(a.copy(hostId = "remote").localRunAllowed)
        val receipt = ScreenProgress.parse("screen_batch", """{"completed":1,"total":4,"stopReason":"timeout"}""", true)!!
        val blocked = a.blockedByBatch(receipt)
        assertTrue(blocked.events.isEmpty())
        assertFalse(blocked.localRunAllowed)
        assertEquals(RunHold.Batch, blocked.watch.hold)
        assertEquals(receipt, blocked.watch.batch)
        assertEquals(blocked, blocked.blockedByBatch(ScreenProgress(stop = BatchStop.Failed)))
        assertEquals(a, a.blockedByBatch(ScreenProgress(4, 4)))
        assertTrue(b.localRunAllowed)
        for (hold in listOf(RunHold.Expired, RunHold.Cancelling, RunHold.Disconnected)) {
            val stopped = a.copy(watch = RunWatch(hold = hold))
            assertEquals(stopped, stopped.blockedByBatch(receipt))
        }
    }

    @Test fun capturedProgressDoesNotIncludePageTextOrErrorPayload() {
        val p = ScreenProgress.parse("screen_batch",
            """{"completed":2,"total":5,"stopReason":"secret 1234","package":"org.example","activity":"Main","steps":["secret"]}""")!!
        assertEquals(BatchStop.Failed, p.stop)
        val saved = checkpoint(-1, RunWatch(hold = RunHold.Batch, batch = p))
        assertFalse(saved.data.toString().contains("secret"))
        assertFalse(saved.data.toString().contains("org.example"))
        val restored = RunWatch.restore(listOf(saved))
        assertEquals(RunHold.Batch, restored.hold)
        assertEquals(ScreenProgress(2, 5, BatchStop.Failed), restored.batch)
    }

    @Test fun failedBridgePrefixPreservesVerifiedCountsWithoutRenderingRawError() {
        val progress = ScreenProgress.parse("screen_batch",
            "[failed] unavailable\n" + """{"completed":2,"total":4,"stopReason":"timeout"}""", error = true)
        assertEquals(ScreenProgress(2, 4, BatchStop.Timeout), progress)
    }

    @Test fun batchUsesLastStepReceiptAndRejectsInconsistentSuccess() {
        val progress = ScreenProgress.parse("screen_batch",
            """[unresolved_write] {"completed":2,"total":4,"stopReason":"unresolved_write","steps":[{"action_sent":true,"expected_result":null}]}""", true)!!
        assertEquals(BatchStop.Unverified, progress.stop)
        assertEquals(true, progress.sent)
        assertNull(progress.achieved)
        assertEquals(BatchStop.Unverified, ScreenProgress.parse("screen_batch",
            """{"completed":2,"total":4,"stopReason":"completed"}""")!!.stop)
    }

    @Test fun aNewRunCannotReleaseAnOldCallback() = runBlocking {
        val flow = MutableStateFlow(SessionLive("a", running = true, runStartedAt = 1, watch = watch.copy(hold = RunHold.Manual)))
        val answer = async(start = CoroutineStart.UNDISPATCHED) { flow.awaitRun() }
        flow.value = SessionLive("a", running = true, runStartedAt = 2)
        assertFalse(answer.await())
    }

    @Test fun preparedRetryWaitsForExplicitResumeAndRejectsReplacedOrCancelledRuns() = runBlocking {
        val retry = SessionLive("a", running = true, startingEngine = true, runStartedAt = 42)
        val flow = MutableStateFlow(retry.copy(watch = RunWatch(hold = RunHold.Manual)))
        val pending = async(start = CoroutineStart.UNDISPATCHED) { flow.awaitRun(42) }
        assertFalse(pending.isCompleted)
        flow.value = retry
        assertTrue(pending.await())
        flow.value = retry.copy(watch = RunWatch(hold = RunHold.Cancelling))
        assertFalse(flow.awaitRun(42))
        flow.value = retry.idle()
        assertFalse(flow.awaitRun(42))
        flow.value = retry.copy(runStartedAt = 43)
        assertFalse(flow.awaitRun(42))
    }

    @Test fun quantitiesAndScreenOutcomesRequireEvidence() {
        val p = ScreenProgress.parse("screen_tap", """{"action_sent":true,"expected_result":null,"package":null}""" + "\nextra")!!
        assertEquals(true, p.sent)
        assertNull(p.achieved)
        assertNull(p.total)
        assertNull(p.app)
        assertNull(ScreenProgress.parse("screen_batch", """{"completed":4,"total":2}""")!!.total)
        assertNull(ScreenProgress.parse("shell", """{"stopReason":"timeout"}"""))
        assertNull(ScreenProgress.parse("screen_set_quantity", """{"stopReason":"already_satisfied"}""")!!.stop)
        assertEquals(BatchStop.Timeout, ScreenProgress.parse("screen_wait_until", """{"stopReason":"timeout"}""")!!.stop)
        assertEquals(BatchStop.Unverified, ScreenProgress.parse("screen_batch", "bad result")!!.stop)
    }

    private val call = LoggedEvent(1, "tool/call", 500, buildJsonObject { put("callId", "c"); put("name", "screen_repeat") })
    private fun result(replace: Boolean = false) = LoggedEvent(2, "tool/result", 850, buildJsonObject {
        if (replace) put(SURFACE_OP_KEY, "replace")
        putJsonObject("message") {
            put("toolCallId", "c")
            put("content", """{"completed":1,"total":3,"stopReason":"timeout","package":"org.example","activity":".Main"}""")
        }
    })

    private fun screenCall(name: String) = call.copy(data = buildJsonObject { put("callId", "c"); put("name", name) })
    private fun screenResult(text: String) = result().copy(data = buildJsonObject {
        putJsonObject("message") { put("toolCallId", "c"); put("content", text) }
    })

    @Test fun sentIsNotSuccessForTheConversationOrEitherTrajectory() {
        for ((expected, tool, status) in listOf(
            Triple("null", ToolState.Unverified, RecordStatus.Unverified),
            Triple("false", ToolState.Error, RecordStatus.Failed),
            Triple("true", ToolState.Done, RecordStatus.Ok),
        )) {
            val events = listOf(screenCall("screen_tap"), screenResult("""{"action_sent":true,"ui_changed":true,"expected_result":$expected}"""))
            val projected = Projector.conversation(events, true).tool("c")!!
            assertEquals(tool, projected.state)
            assertEquals(true, projected.screen?.sent)
            val records = Projector.trajectory(events, listOf(events), true).records
            assertEquals(listOf(status, status), records.map { it.status })
            assertTrue(records.all { it.duration == 350L })
        }
        val read = listOf(screenCall("screen_read"), screenResult("""{"nodes":[]}"""))
        assertEquals(ToolState.Done, Projector.conversation(read, false).tool("c")!!.state)
    }

    @Test fun screenSummaryUsesConfirmedCountsAndBoundDisplayOnly() {
        val text = """{"completed":1,"total":3,"stopReason":"timeout","screen":"agent","display_id":7,"focus_changed":true,"last_success_at":650,"steps":[{"status":"verified","expected_result":true},{"expected_result":false}]}"""
        val p = ScreenProgress.parse("screen_batch", text, true, 850)!!
        assertEquals(33, p.percent)
        assertEquals(2, p.remaining)
        assertEquals(7, p.displayId)
        assertTrue(p.focusChanged)
        assertEquals(650L, p.lastSuccessAt)
        val saved = RunWatch.restore(listOf(checkpoint(-1, RunWatch(hold = RunHold.Batch, batch = p))))
        assertEquals(p.copy(achieved = null), saved.batch)
        assertNull(ScreenProgress.parse("screen_batch", text.replace("verified", "observed"), true, 850)!!.lastSuccessAt)
        assertNull(ScreenProgress.parse("screen_batch", text.replace("agent", "main"))!!.displayId)
        val read = """{"screen":"main","display_id":0,"package":"app","activity":"app.Cart"}"""
        assertEquals("app.Cart", ScreenProgress.parse("screen_read", read)!!.page)
        assertNull(ScreenProgress.parse("screen_read", read.replace("main", "agent"))!!.page)
        assertNull(ScreenProgress(1).percent)
        assertNull(ScreenProgress(3, 2).remaining)
        assertEquals(100, ScreenProgress(3, 3).percent)
    }

    @Test fun runningProgressDoesNotCarrySuccessAcrossDisplaysOrPendingReads() {
        val action = """{"screen":"agent","display_id":7,"action_sent":true,"expected_result":true,"focus_changed":true}"""
        val events = listOf(screenCall("screen_tap"), screenResult(action))
        val turn = Projector.conversation(events, true).turns.single()
        assertEquals(850L, turn.screenProgress?.lastSuccessAt)
        assertTrue(turn.screenProgress!!.focusChanged)
        val read = screenCall("screen_read").copy(seq = 3, time = 900, data = buildJsonObject {
            put("callId", "read"); put("name", "screen_read")
        })
        assertNull(Projector.conversation(events + read, true).turns.single().screenProgress)
        fun afterRead(screen: String, id: Int): ScreenProgress? {
            val result = LoggedEvent(4, "tool/result", 950, buildJsonObject {
                putJsonObject("message") {
                    put("toolCallId", "read")
                    put("content", """App: app · read #2 · {"screen":"$screen","display_id":$id,"package":"app"}""")
                }
            })
            return Projector.conversation(events + read + result, true).turns.single().screenProgress
        }
        assertEquals(850L, afterRead("agent", 7)?.lastSuccessAt)
        assertNull(afterRead("main", 0)!!.lastSuccessAt)
        assertNull(ScreenProgress.parse("screen_tap", action, true, 850)!!.lastSuccessAt)
        assertNull(ScreenProgress.parse("screen_tap", action.replace("true", "null"), false, 850)!!.lastSuccessAt)
    }

    @Test fun unknownWritesPreventGenericRetryWithoutBlockingReadsOrOtherTools() {
        val calls = listOf(screenCall("screen_type"))
        for (expected in listOf("false", "null")) {
            val receipt = screenResult("""{"action_sent":true,"expected_result":$expected}""")
            val failure = receipt.screenFailure(calls)!!
            assertNull(failure.stop)
            val saved = checkpoint(-1, RunWatch(unverified = true))
            val live = SessionLive("a", watch = RunWatch.restore(listOf(saved)))
            assertTrue(live.reviewOnly)
            assertTrue(live.localRunAllowed)
            assertFalse(live.blocked)
        }
        assertNull(screenResult("""{"action_sent":true,"expected_result":true}""").screenFailure(calls))
        assertNull(screenResult("""{"action_sent":false,"expected_result":null}""").screenFailure(calls))
        assertNull(screenResult("""{"nodes":[]}""").screenFailure(listOf(screenCall("screen_read"))))
    }

    @Test fun failedBatchStopsOnlyOnMatchingNonReplacementResult() {
        assertNull(result(true).screenFailure(listOf(call)))
        assertNull(result().screenFailure(emptyList()))
        val failed = result().screenFailure(listOf(call))!!
        assertEquals(BatchStop.Timeout, failed.stop)
        val events = listOf(call, result())
        val tool = Projector.conversation(events, true).tool("c")!!
        assertEquals(ToolState.Error, tool.state)
        assertEquals(350L, tool.endTime!! - tool.startTime)
        assertEquals(failed, tool.screen)
        val record = Projector.trajectory(events, emptyList(), true).records.single { it.callId == "c" }
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals(350L, record.duration)
    }

    @Test fun lateCompletionDoesNotTurnCancellationIntoSuccess() {
        val completed = LoggedEvent(4, "turn/end", 1_000, buildJsonObject { putJsonObject("reason") { put("kind", "completed") } })
        val events = listOf(call, result(), checkpoint(-3, RunWatch(hold = RunHold.Cancelling)), completed)
        assertEquals(TurnStatus.Stopped, Projector.conversation(events, false).turns.single().status)
        assertNull(result().copy(seq = 5).screenFailure(events))
        assertEquals(TurnStatus.Stopped, Projector.conversation(listOf(call, completed), false).turns.single().status)
    }

    @Test fun trajectoryOnlyAnimatesLiveCallsAndDoesNotInventEndTimes() {
        val live = SessionLive("a", running = true)
        for ((state, expected) in listOf(
            live to RecordStatus.Pending,
            live.copy(waitingForUnlock = true) to RecordStatus.Waiting,
            live.copy(waitingForNetwork = true) to RecordStatus.Waiting,
            live.copy(watch = RunWatch(hold = RunHold.Manual)) to RecordStatus.Paused,
            live.copy(watch = RunWatch(hold = RunHold.Timeout)) to RecordStatus.Paused,
            live.copy(watch = RunWatch(hold = RunHold.Disconnected)) to RecordStatus.Interrupted,
            live.copy(watch = RunWatch(hold = RunHold.Cancelling)) to RecordStatus.Interrupted,
            live.idle() to RecordStatus.Interrupted,
        )) {
            val records = Projector.trajectory(listOf(call), listOf(listOf(call)), state.running, state.pendingStatus).records
            assertEquals(listOf(expected, expected), records.map { it.status })
            assertTrue(records.all { it.end == null && it.duration == null })
        }
        val stop = LoggedEvent(3, "app/stopped", 900, JsonObject(emptyMap()))
        val next = LoggedEvent(4, "turn/start", 950, buildJsonObject { put("turn", 2) })
        assertEquals(RecordStatus.Interrupted, Projector.trajectory(listOf(call, stop), emptyList(), true).records.single().status)
        assertEquals(RecordStatus.Interrupted, Projector.trajectory(listOf(call, stop, next), emptyList(), true).records.single().status)
        assertEquals(RecordStatus.Interrupted, Projector.trajectory(emptyList(), listOf(listOf(call, stop)), true).records.single().status)
    }

    @Test fun interruptedToolHasNoInventedEndAndCannotAutoContinue() {
        val events = listOf(call, LoggedEvent(3, "app/stopped", 990, JsonObject(emptyMap())))
        val tool = Projector.conversation(events, false).tool("c")!!
        assertNull(tool.endTime)
        assertEquals(ToolState.Stopped, tool.state)
        assertTrue(SessionLive("a", events = events).needsReview)
        assertFalse(SessionLive("b", events = events + LoggedEvent(4, "turn/start", 999, JsonObject(emptyMap()))).needsReview)
    }
}
