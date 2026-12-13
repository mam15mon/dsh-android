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

data class RunWatch(
    val waits: Map<String, UserWait> = emptyMap(),
    val hold: RunHold? = null,
    val blockedOn: WaitKind? = null,
    val batch: ScreenProgress? = null,
) {
    fun paused(key: String, since: Long, now: Long): RunWatch {
        val wait = waits[key] ?: return this
        if (hold != null || wait.since != since || wait.elapsed(now) < UserWait.TIMEOUT) return this
        return copy(hold = RunHold.Timeout, blockedOn = wait.kind)
    }

    fun resumed(now: Long): RunWatch = if (hold?.resumable != true) this else
        RunWatch(waits.mapValues { (_, wait) -> wait.copy(since = now) })

    /** Persist no answer, prompt, arguments, page text or raw error. The log already has the tool events. */
    fun checkpoint(): JsonObject = buildJsonObject {
        hold?.let { put("hold", it.name) }
        (blockedOn ?: waits.values.firstOrNull()?.kind)?.let { put("waiting", it.name) }
        waits.keys.firstOrNull()?.let { put("request", it) }
        batch?.let { progress ->
            progress.completed?.let { put("completed", it) }
            progress.total?.let { put("total", it) }
            progress.stop?.let { put("stop", it.name) }
        }
    }

    companion object {
        const val EVENT = "app/run-watch"

        /** A logged request can never recreate an engine callback. Only the history is available. */
        fun restore(events: List<LoggedEvent>): RunWatch {
            // The DAO orders equal timestamps by ascending seq. Local sequences decrease.
            val d = events.asSequence().filter { it.type == EVENT }.minByOrNull { it.seq }?.data ?: return RunWatch()
            val kind = WaitKind.entries.find { it.name == d.s("waiting") }
            val hold = RunHold.entries.find { it.name == d.s("hold") }
            return when {
                hold == RunHold.Cancelling -> RunWatch()
                hold == RunHold.Batch -> RunWatch(hold = hold, batch = ScreenProgress(
                    completed = d.i("completed"), total = d.i("total"), stop = BatchStop.entries.find { it.name == d.s("stop") }))
                hold == RunHold.Disconnected -> RunWatch(hold = hold, blockedOn = kind)
                kind != null || hold != null -> RunWatch(hold = RunHold.Expired, blockedOn = kind)
                else -> RunWatch()
            }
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
) {
    companion object {
        private val batches = setOf("screen_batch", "screen_repeat", "screen_wait_until", "screen_find_and_tap", "screen_set_quantity")
        private val component = Regex("[a-zA-Z0-9_.$]+")
        fun parse(name: String, result: String?, error: Boolean = false): ScreenProgress? {
            if (!name.startsWith("screen_") || result == null) return null
            // plugin-device prefixes a failed bridge call with "[code] message" before the Text detail.
            val payload = result.lineSequence().take(if (error) 2 else 1).map { it.trim() }.firstOrNull { it.startsWith('{') }
            val d = parseArgs(payload)
            val done = d?.i("completed")?.takeIf { it >= 0 }
            val total = d?.i("total")?.takeIf { it > 0 && done != null && done <= it }
            val reason = d?.s("stopReason")?.lowercase()
            val invalidCounts = d?.i("total") != null && total == null && done != null
            val stop = if (name !in batches) null else when (reason) {
                "timeout", "timed_out", "wait_timeout" -> BatchStop.Timeout
                "denied", "not_authorized", "permission_missing", "rejected" -> BatchStop.Denied
                "not_found", "target_not_found", "ambiguous" -> BatchStop.NotFound
                "cancelled", "canceled", "takeover" -> BatchStop.Cancelled
                "unverified", "unknown", "result_unknown", "expect_failed", "verification_failed" -> BatchStop.Unverified
                null, "", "completed", "success", "ok", "already_satisfied", "satisfied", "matched", "done" ->
                    when {
                        error -> BatchStop.Failed
                        d == null || invalidCounts || d.b("expected_result") == false -> BatchStop.Unverified
                        reason.isNullOrEmpty() && (total == null || done != total) -> BatchStop.Unverified
                        else -> null
                    }
                else -> BatchStop.Failed
            }
            if (d == null && stop == null) return null
            return ScreenProgress(done?.takeUnless { invalidCounts }, total, stop,
                d?.b("action_sent"), d?.b("expected_result"),
                d?.s("package")?.takeIf(component::matches), d?.s("activity")?.takeIf(component::matches))
        }
    }
}

internal suspend fun StateFlow<SessionLive>.awaitRun(): Boolean {
    val started = value.runStartedAt
    val live = first { it.watch.hold?.resumable != true || it.runStartedAt != started }
    return !live.blocked && live.runStartedAt == started
}

/** The SDK cannot certify what took effect across a disconnect. Never restart a turn with tool activity. */
internal val SessionLive.needsReview: Boolean
    get() = blocked || hasPendingRequest || events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any { it.type == "tool/call" }

val SessionLive.reviewOnly: Boolean
    get() = events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any {
        it.type == RunWatch.EVENT && it.data.s("hold") in listOf("Batch", "Disconnected", "Expired", "Cancelling")
    }

val SessionLive.reconnecting: Boolean
    get() = startingEngine && events.lastOrNull { it.type != RunWatch.EVENT }?.data?.s("kind") == ENGINE_RECOVERING

internal fun LoggedEvent.batchFailure(events: List<LoggedEvent>): ScreenProgress? {
    if (type != "tool/result" || isReplacement()) return null
    val msg = data.o("message") ?: return null
    val id = msg.s("toolCallId") ?: return null
    val call = events.lastOrNull { it.type == "tool/call" && it.data.s("callId") == id } ?: return null
    val name = call.data.s("name") ?: return null
    if (!name.startsWith("screen_")) return null
    return ScreenProgress.parse(name, textOf(msg["content"]).ifBlank { data.o("error")?.s("reason").orEmpty() },
        msg.b("isError") == true || data.o("error") != null)
        ?.takeIf { it.stop != null }
}
