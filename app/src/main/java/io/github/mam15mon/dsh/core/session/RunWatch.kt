package io.github.mam15mon.dsh.core.session

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    val unverified: Boolean = false,
) {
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
        if (unverified) put("unverified", true)
        batch?.let { progress ->
            progress.completed?.let { put("completed", it) }
            progress.total?.let { put("total", it) }
            progress.stop?.let { put("stop", it.name) }
            progress.displayId?.let { put("display_id", it) }
            if (progress.focusChanged) put("focus_changed", true)
            progress.lastSuccessAt?.let { put("last_success_at", it) }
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
                    completed = d.i("completed"), total = d.i("total"), stop = BatchStop.entries.find { it.name == d.s("stop") },
                    displayId = d.i("display_id"), focusChanged = d.b("focus_changed") == true,
                    lastSuccessAt = d.l("last_success_at")))
                hold == RunHold.Disconnected -> RunWatch(hold = hold, blockedOn = kind)
                kind != null || hold != null -> RunWatch(hold = RunHold.Expired, blockedOn = kind)
                else -> RunWatch()
            }.copy(unverified = d.b("unverified") == true)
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
    val focusChanged: Boolean = false,
    val lastSuccessAt: Long? = null,
) {
    val remaining: Int?
    val percent: Int?

    init {
        if (total != null && total > 0 && completed != null && completed in 0..total) {
            remaining = total - completed
            percent = (completed * 100L / total).toInt()
        } else {
            remaining = null
            percent = null
        }
    }

    companion object {
        internal val actions = setOf("screen_tap", "screen_type", "screen_set_wheel", "screen_swipe", "screen_scroll", "screen_key")
        internal val batches = setOf("screen_batch", "screen_repeat", "screen_wait_until", "screen_find_and_tap", "screen_set_quantity")
        private val component = Regex("[a-zA-Z0-9_.$]+")
        fun parse(name: String, result: String?, error: Boolean = false, resultTime: Long? = null): ScreenProgress? {
            if (!name.startsWith("screen_") || result == null) return null
            // plugin-device prefixes a failed bridge call with "[code] message" before the Text detail.
            val payload = result.lineSequence().take(if (error) 2 else 1).map { line ->
                if (name == "screen_read" && line.startsWith("App: ") && " · read #" in line) line.substringAfter(" · read #").substringAfter(" · ")
                else if (error && line.startsWith('[')) line.substringAfter("] ").trim() else line.trim()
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
            val steps = if (name in batches) d?.a("steps") else null
            val last = if (name in batches) steps?.lastOrNull() as? JsonObject else d
            val display = d?.i("display_id")?.takeIf { id ->
                id >= 0 && d.s("screen") == (if (id == 0) "main" else "agent")
            }
            val app = d?.s("package")?.takeIf(component::matches)
            val page = if (display != null && app != null) d.s("activity")?.takeIf(component::matches) else null
            // A failed batch may contain a verified write. Its failure time is never that write's time.
            val success = when {
                name in actions && !error && d?.get("action_sent") == JsonPrimitive(true) &&
                    d["expected_result"] == JsonPrimitive(true) -> resultTime
                done != null && total != null && steps != null && steps.take(done).any {
                    it is JsonObject && it.s("status") in listOf("verified", "verified_after_read") &&
                        it["expected_result"] == JsonPrimitive(true)
                } -> d.l("last_success_at")
                else -> null
            }
            return ScreenProgress(done?.takeUnless { invalidCounts }, total, stop,
                last?.b("action_sent"), last?.b("expected_result"),
                app, page, display, d?.get("focus_changed") == JsonPrimitive(true), success?.takeIf { it > 0 })
        }
    }
}

/** Bridge checks never wait or restart a call. A dismissed interruption still belongs to the old turn. */
internal val SessionLive.localRunAllowed: Boolean
    get() = hostId == null && !blocked && !waitingForNetwork && !startingEngine && !interruptedTurn

internal fun SessionLive.blockedByBatch(failure: ScreenProgress): SessionLive {
    if (hostId != null || failure.stop == null || (blocked && watch.hold?.resumable != true)) return this
    return copy(watch = watch.copy(hold = RunHold.Batch, batch = failure))
}

internal suspend fun StateFlow<SessionLive>.awaitRun(started: Long? = value.runStartedAt): Boolean {
    val live = first { it.watch.hold?.resumable != true || it.runStartedAt != started }
    return !live.blocked && live.runStartedAt == started
}

/** The SDK cannot certify what took effect across a disconnect. Never restart a turn with tool activity. */
internal val SessionLive.needsReview: Boolean
    get() = blocked || hasPendingRequest || watch.unverified || events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any { it.type == "tool/call" }

val SessionLive.reviewOnly: Boolean get() = watch.unverified || interruptedTurn

private val SessionLive.interruptedTurn: Boolean
    get() = watch.hold?.resumable == false || events.asReversed().asSequence().takeWhile { it.type != "turn/start" }.any {
        it.type == RunWatch.EVENT && it.data.s("hold") in listOf("Batch", "Disconnected", "Expired", "Cancelling")
    }

val SessionLive.reconnecting: Boolean
    get() = startingEngine && events.lastOrNull { it.type != RunWatch.EVENT && it.type !in Surface.COMMAND_RECORDS }?.data?.s("kind") == ENGINE_RECOVERING

/** A single unverified write prevents generic retries, but must not prevent screen_read.
 * The bridge checks the exact action, arguments and display before allowing a repeat. */
internal fun LoggedEvent.screenFailure(events: List<LoggedEvent>): ScreenProgress? {
    if (type != "tool/result" || isReplacement()) return null
    val msg = data.o("message") ?: return null
    val id = msg.s("toolCallId") ?: return null
    val call = events.asReversed().asSequence().takeWhile { it.type != "turn/start" }
        .firstOrNull { e ->
            (e.type == "tool/call" && e.data.s("callId") == id) ||
                (e.type == "tool/result" && e.seq != seq && !e.isReplacement() && e.data.o("message")?.s("toolCallId") == id)
        }?.takeIf { it.type == "tool/call" } ?: return null
    val name = call.data.s("name") ?: return null
    if (name !in ScreenProgress.actions && name !in ScreenProgress.batches) return null
    val failed = msg.b("isError") == true || data.o("error") != null
    return ScreenProgress.parse(name, textOf(msg["content"]).ifBlank { data.o("error")?.s("reason").orEmpty() }, failed)
        ?.takeIf { it.stop != null || name in ScreenProgress.actions && it.sent != false && (failed || it.achieved != true) }
}
