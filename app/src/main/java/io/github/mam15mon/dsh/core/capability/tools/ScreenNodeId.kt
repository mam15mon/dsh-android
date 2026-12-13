package io.github.mam15mon.dsh.core.capability.tools

/** Shared resource-id matching for both screen backends. */
internal object ScreenNodeId {
    fun isElement(raw: String) = Regex("e[0-9]+", RegexOption.IGNORE_CASE).matches(raw) || raw.toIntOrNull() != null
    fun isText(raw: String) = Regex("t[0-9]+", RegexOption.IGNORE_CASE).matches(raw)
    fun matches(raw: String, fullId: String?): Boolean {
        val key = raw.trim().removePrefix("#")
        require(key.isNotEmpty()) { "Resource id is empty" }
        return if (key.contains(":id/")) fullId == key else fullId == key || fullId?.endsWith(":id/$key") == true
    }
}
