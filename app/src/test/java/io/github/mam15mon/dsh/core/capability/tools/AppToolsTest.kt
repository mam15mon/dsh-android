package io.github.mam15mon.dsh.core.capability.tools

import io.github.mam15mon.dsh.core.capability.tools.AppTools.Companion.optStr
import io.github.mam15mon.dsh.core.capability.tools.AppTools.Companion.resolveActivityClass
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppToolsTest {
    @Test
    fun optStrTreatsBlankValuesAsMissing() {
        val args = JsonObject(mapOf(
            "null" to JsonNull,
            "empty" to JsonPrimitive(""),
            "blank" to JsonPrimitive("   "),
            "value" to JsonPrimitive(" com.example.App "),
        ))
        for (key in listOf("missing", "null", "empty", "blank")) assertNull(args.optStr(key))
        assertEquals("com.example.App", args.optStr("value"))
    }

    @Test
    fun resolveActivityClassHandlesBlankAndRelativeNames() {
        for (activity in listOf(null, "", "   ")) assertNull(resolveActivityClass("com.foo", activity))
        assertEquals("com.foo.MainActivity", resolveActivityClass("com.foo", ".MainActivity"))
        assertEquals("com.foo.OtherActivity", resolveActivityClass("com.foo", "com.foo.OtherActivity"))
        assertEquals("com.foo.MainActivity", resolveActivityClass("com.foo", " .MainActivity "))
    }
}
