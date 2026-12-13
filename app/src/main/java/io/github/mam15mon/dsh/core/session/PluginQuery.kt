package io.github.mam15mon.dsh.core.session

import io.github.mam15mon.dsh.core.extensions.PluginCommand
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Only the engine knows recordInput. Arguments and attachments belong only on the wire. */
internal class PluginQuery(private val line: String) {
    val name = requireNotNull(PluginCommand.nameOf(line))
    val label = "/$name"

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
