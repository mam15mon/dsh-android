package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.data.SessionEntity
import kotlinx.serialization.json.JsonObject

enum class ForkKind(val id: String) {
    Edit("edit"), Retry("retry"), Fork("fork");

    val replacesSource: Boolean get() = this != Fork

    companion object {
        fun of(id: String?): ForkKind? = entries.firstOrNull { it.id == id }
    }
}

object Forks {
    private val CONTENT = setOf("assistant/message", "assistant/attempt", "tool/call", "tool/result", "turn/end", "app/error", "app/stopped")

    private fun LoggedEvent.isHumanPrompt() = type == "user/message" && data.o("source")?.s("kind") == "user" && !isReplacement()

    fun cut(events: List<LoggedEvent>, beforeMessageId: String?): Int? {
        if (beforeMessageId == null) return events.size
        val at = events.indexOfFirst { it.isHumanPrompt() && it.data.s("id") == beforeMessageId }
        if (at < 0) return null
        var cut = at
        for (i in at - 1 downTo 0) {
            val e = events[i]
            if (e.type == "turn/start") { cut = i; continue }
            if (e.type == "agent/inbox/spliced" && e.data.a("inserted")?.any { (it as? JsonObject)?.s("id") == beforeMessageId } == true) return i
            if (e.type in CONTENT || e.isHumanPrompt()) break
        }
        return cut
    }

    fun nextMessageId(turns: List<Turn>, turn: Turn): String? {
        val i = turns.indexOfFirst { it.key == turn.key }
        if (i < 0) return null
        return turns.drop(i + 1).firstNotNullOfOrNull { it.user?.messageId }
    }

    fun listed(rows: List<SessionEntity>): List<SessionEntity> {
        val replaced = rows.filter { !it.archived && ForkKind.of(it.forkKind)?.replacesSource == true }.mapNotNullTo(HashSet()) { it.forkOf }
        return if (replaced.isEmpty()) rows else rows.filter { it.id !in replaced }
    }
}

data class Lineage(
    val kind: ForkKind? = null,
    val source: SessionEntity? = null,
    val newer: SessionEntity? = null,
) {
    val isEmpty: Boolean get() = (kind == null || source == null) && newer == null
}
