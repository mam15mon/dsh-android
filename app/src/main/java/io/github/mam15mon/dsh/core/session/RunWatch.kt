package io.github.mam15mon.dsh.core.session

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class WaitKind { Approval, Question, Permission, Takeover }

enum class RunHold {
    Manual, Timeout, Expired, Disconnected, Batch, Cancelling;

    val resumable get() = this == Manual || this == Timeout
}

/** Monotonic time, local to this process. Each card has its own deadline, even behind another card. */
data class UserWait(val kind: WaitKind, val since: Long) {
    fun elapsed(now: Long) = (now - since).coerceAtLeast(0)
    fun nextTick(now: Long) = minOf(REMINDER - elapsed(now) % REMINDER, (TIMEOUT - elapsed(now)).coerceAtLeast(0))

    companion object {
        const val REMINDER = 60_000L
        const val TIMEOUT = 900_000L
    }
}

/** An approved write is in flight until its own receipt. Only a fresh read can clear an unknown result. */
data class WriteCheck(val callId: String? = null, val batch: Boolean = false, val displayId: Int? = null, val resultTime: Long = 0)

data class RunWatch(
    val waits: Map<String, UserWait> = emptyMap(),
    val hold: RunHold? = null,
    val blockedOn: WaitKind? = null,
    val batch: ScreenProgress? = null,
    val write: WriteCheck? = null,
) {
    fun permitsWrite(callId: String?): Boolean =
        write == null || (write.batch && callId != null && callId == write.callId)

    fun paused(key: String, since: Long, now: Long): RunWatch {
        val wait = waits[key] ?: return this
        if (hold != null || wait.since != since || wait.elapsed(now) < UserWait.TIMEOUT) return this
        return copy(hold = RunHold.Timeout, blockedOn = wait.kind)
    }

    fun resumed(now: Long): RunWatch = if (hold?.resumable != true) this else
        copy(waits = waits.mapValues { (_, wait) -> wait.copy(since = now) }, hold = null, blockedOn = null)

    /** Persist no answer, prompt, arguments, page text or raw error. The log already has the tool events. */
    fun checkpoint(): JsonObject = buildJsonObject {
        hold?.let { put("hold", it.name) }
        (blockedOn ?: waits.values.firstOrNull()?.kind)?.let { put("waiting", it.name) }
        waits.keys.firstOrNull()?.let { put("request", it) }
        write?.let {
            put("verifyWrite", true)
            it.displayId?.let { id -> put("display", id) }
        }
        batch?.let { progress ->
            progress.completed?.let { put("completed", it) }
            progress.total?.let { put("total", it) }
            progress.stop?.let { put("stop", it.name) }
        }
    }

    companion object {
        const val EVENT = "app/run-watch"

        // The DAO orders equal timestamps by ascending seq. Local sequences decrease.
        internal fun latest(events: List<LoggedEvent>) = events.asSequence().filter { it.type == EVENT }.minByOrNull { it.seq }

        /** A logged request can never recreate an engine callback. Only the history is available. */
        fun restore(events: List<LoggedEvent>): RunWatch {
            val d = latest(events)?.data ?: return RunWatch()
            val kind = WaitKind.entries.find { it.name == d.s("waiting") }
            val hold = RunHold.entries.find { it.name == d.s("hold") }
            return when {
                hold == RunHold.Cancelling -> RunWatch()
                hold == RunHold.Batch -> RunWatch(hold = hold, batch = ScreenProgress(
                    completed = d.i("completed"), total = d.i("total"), stop = BatchStop.entries.find { it.name == d.s("stop") }))
                hold == RunHold.Disconnected -> RunWatch(hold = hold, blockedOn = kind)
                kind != null || hold != null -> RunWatch(hold = RunHold.Expired, blockedOn = kind)
                else -> RunWatch()
            }.copy(write = if (d.b("verifyWrite") == true) WriteCheck(displayId = d.i("display")) else null)
        }
    }
}

enum class BatchStop { Timeout, Denied, NotFound, Unverified, Cancelled, Failed }

/** Only structured screen results supply counts, page identity and action outcomes. */
data class ScreenProgress(
    val completed: Int? = null,
    val total: Int? = null,
    val stop: BatchStop? = null,
    val sent: Boolean? = null,
    val achieved: Boolean? = null,
    val app: String? = null,
    val page: String? = null,
    val displayId: Int? = null,
) {
    companion object {
        internal val actions = setOf("screen_tap", "screen_type", "screen_set_wheel", "screen_swipe", "screen_scroll", "screen_key")
        internal val batches = setOf("screen_batch", "screen_repeat", "screen_wait_until", "screen_find_and_tap", "screen_set_quantity")
        private val component = Regex("[a-zA-Z0-9_.$]+")
        fun parse(name: String, result: String?, error: Boolean = false): ScreenProgress? {
            if (!name.startsWith("screen_") || result == null) return null
            // plugin-device prefixes a failed bridge call with "[code] message" before the Text detail.
            val payload = result.lineSequence().take(if (error) 2 else 1).map { line ->
                if (error && line.startsWith('[')) line.substringAfter("] ").trim() else line.trim()
            }.firstOrNull { it.startsWith('{') }
            val d = parseArgs(payload)
            val done = d?.i("completed")?.takeIf { it >= 0 }
            val total = d?.i("total")?.takeIf { it > 0 && done != null && done <= it }
            val reason = d?.s("stopReason")?.lowercase()
            val invalidCounts = d?.i("total") != null && total == null && done != null
            val stop = if (name !in batches) null else when (reason) {
                "timeout", "timed_out", "wait_timeout" -> BatchStop.Timeout
                "denied", "not_authorized", "permission_missing", "rejected" -> BatchStop.Denied
                "target_missing", "invalid_target", "ambiguous_target", "not_found" -> BatchStop.NotFound
                "cancelled", "user_took_over" -> BatchStop.Cancelled
                "unresolved_write", "expect_unconfirmed", "action_unconfirmed", "verification_failed", "duplicate_tap",
                "condition_not_met", "screen_changed", "package_changed", "state_changed" -> BatchStop.Unverified
                null, "", "completed", "already_satisfied" ->
                    when {
                        error -> BatchStop.Failed
                        d == null || invalidCounts || d.b("expected_result") == false -> BatchStop.Unverified
                        reason != "already_satisfied" && (total == null || done != total) -> BatchStop.Unverified
                        else -> null
                    }
                else -> BatchStop.Failed
            }
            if (d == null && stop == null) return null
            // A batch reports the action and verification separately on each step.
            val last = if (name in batches) d?.a("steps")?.lastOrNull() as? JsonObject else d
            return ScreenProgress(done?.takeUnless { invalidCounts }, total, stop,
                last?.b("action_sent"), last?.b("expected_result"),
                d?.s("package")?.takeIf(component::matches), d?.s("activity")?.takeIf(component::matches), d?.i("display_id"))
        }
    }
}

/** Bridge checks never wait or restart a call. A dismissed interruption still belongs to the old turn. */
internal val SessionLive.localRunAllowed: Boolean
    get() = hostId == null && !blocked && !waitingForNetwork && !startingEngine && !interruptedTurn

internal fun SessionLive.blockedByBatch(failure: ScreenProgress): SessionLive {
    if (hostId != null || failure.stop == null || (blocked && watch.hold?.resumable != true)) return this
    return copy(watch = watch.copy(hold = RunHold.Batch, batch = failure, write = null))
}

internal suspend fun StateFlow<SessionLive>.awaitRun(started: Long? = value.runStartedAt): Boolean {
    val live = first { it.watch.hold?.resumable != true || it.runStartedAt != started }
    return !live.blocked && live.runStartedAt == started
}

/** The SDK cannot certify what took effect across a disconnect. Never restart a turn with tool activity. */
internal val SessionLive.needsReview: Boolean
    get() = blocked || hasPendingRequest || watch.write != null || events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any { it.type == "tool/call" }

val SessionLive.reviewOnly: Boolean get() = watch.write != null || interruptedTurn

private val SessionLive.interruptedTurn: Boolean
    get() = watch.hold?.resumable == false || events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any {
        it.type == RunWatch.EVENT && it.data.s("hold") in listOf("Batch", "Disconnected", "Expired", "Cancelling")
    }

val SessionLive.reconnecting: Boolean
    get() = startingEngine && events.lastOrNull { it.type != RunWatch.EVENT && it.type !in Surface.COMMAND_RECORDS }?.data?.s("kind") == ENGINE_RECOVERING

internal data class ScreenReceipt(val name: String, val id: String, val start: Long, val end: Long,
                                  val progress: ScreenProgress?, val failed: Boolean) {
    fun update(watch: RunWatch): RunWatch {
        val write = watch.write
        if (name == "screen_read") {
            if (write == null || write.callId != null || failed || start < write.resultTime || progress?.displayId == null ||
                (write.displayId != null && write.displayId != progress.displayId)) return watch
            return watch.copy(write = null)
        }
        if (write != null && write.callId != id) return watch
        if (write == null && failed && progress == null) return watch
        if (name in ScreenProgress.batches) return watch.copy(write = null)
        if (name !in ScreenProgress.actions) return watch
        val certain = progress?.sent == false || (!failed && progress?.achieved == true)
        return watch.copy(write = if (certain) null else WriteCheck(displayId = progress?.displayId, resultTime = end))
    }
}

internal fun LoggedEvent.screenReceipt(events: List<LoggedEvent>): ScreenReceipt? {
    if (type != "tool/result" || isReplacement()) return null
    val msg = data.o("message") ?: return null
    val id = msg.s("toolCallId") ?: return null
    val call = events.asReversed().asSequence().takeWhile { it.type != "turn/start" }
        .firstOrNull { e ->
            (e.type == "tool/call" && e.data.s("callId") == id) ||
                (e.type == "tool/result" && e.seq != seq && !e.isReplacement() && e.data.o("message")?.s("toolCallId") == id)
        }?.takeIf { it.type == "tool/call" } ?: return null
    val name = call.data.s("name") ?: return null
    if (name !in ScreenProgress.actions && name !in ScreenProgress.batches && name != "screen_read") return null
    val text = textOf(msg["content"]).ifBlank { data.o("error")?.s("reason").orEmpty() }
    val failed = msg.b("isError") == true || data.o("error") != null
    val progress = if (name == "screen_read") {
        // Full reads prefix their metadata with the app and read number. Tree reads start with JSON.
        val line = text.substringBefore('\n')
        val meta = parseArgs(if (line.startsWith('{')) line else line.substringAfterLast(" · ")) ?: return null
        val visible = if (line.startsWith('{')) !meta.a("nodes").isNullOrEmpty() || !meta.a("ocr").isNullOrEmpty()
            else meta.s("package") != null && text.lineSequence().drop(1).any { it.startsWith("  ") || it.startsWith("[t") }
        if (!visible) return null
        ScreenProgress(displayId = meta.i("display_id"))
    } else ScreenProgress.parse(name, text, failed)
    return ScreenReceipt(name, id, call.time, time, progress, failed)
}
