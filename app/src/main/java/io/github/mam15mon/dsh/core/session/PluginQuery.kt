package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.extensions.PluginCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.ConcurrentHashMap

/** Only the engine knows recordInput. Arguments and attachments belong only on the wire. */
internal class PluginQuery(private val line: String) {
    val name = requireNotNull(PluginCommand.nameOf(line))
    val label = "/$name"
    val started = CompletableDeferred<String?>()

    companion object {
        fun stillListed(picked: String, line: String, commands: List<PluginCommand>): Boolean =
            picked == PluginCommand.nameOf(line) && commands.any { it.name == picked }
    }

    fun failure() = buildJsonObject { put("line", label) }

    fun params(sessionId: String, images: List<Pair<String, String>>) = buildJsonObject {
        put("sessionId", sessionId)
        // Registrations can disappear between listing and execution. Never forward this draft to a model.
        put("commandOnly", true)
        putJsonArray("contentBlocks") {
            addJsonObject { put("type", "text"); put("text", line) }
            images.forEach { (mime, data) -> addJsonObject { put("type", "image"); put("mimeType", mime); put("data", data) } }
        }
    }
}

/**
 * An RPC error carries no command id. Allow one unacknowledged start per session and name.
 * As soon as command/run assigns its id, another invocation may start, even while the first runs.
 */
internal class PluginQueries {
    private val starting = ConcurrentHashMap<Pair<String, String>, PluginQuery>()

    suspend fun send(sessionId: String, query: PluginQuery, dispatch: suspend () -> Unit) {
        val key = sessionId to query.name
        while (true) {
            val previous = starting.putIfAbsent(key, query) ?: break
            previous.started.await()
        }
        try {
            dispatch()
        } finally {
            starting.remove(key, query)
            query.started.complete(null)
        }
    }

    fun started(sessionId: String, name: String, id: String) {
        starting.remove(sessionId to name)?.started?.complete(id)
    }
}
