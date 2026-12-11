package io.github.mam15mon.dsh.core.capability

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.mam15mon.dsh.core.capability.tools.AppTools
import io.github.mam15mon.dsh.core.capability.tools.BrowserTools
import io.github.mam15mon.dsh.core.capability.tools.ClipboardTools
import io.github.mam15mon.dsh.core.capability.tools.CommsTools
import io.github.mam15mon.dsh.core.capability.tools.FileTools
import io.github.mam15mon.dsh.core.capability.tools.KnowledgeTools
import io.github.mam15mon.dsh.core.capability.tools.MediaTools
import io.github.mam15mon.dsh.core.capability.tools.NotificationTools
import io.github.mam15mon.dsh.core.capability.tools.RuleTools
import io.github.mam15mon.dsh.core.capability.tools.ScreenTools
import io.github.mam15mon.dsh.core.capability.tools.SystemTools
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.data.RuleDao
import io.github.mam15mon.dsh.core.data.RuleEntity
import io.github.mam15mon.dsh.core.model.ToolGroup
import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.platform.ShellAccess
import io.github.mam15mon.dsh.core.trigger.TriggerHub
import io.github.mam15mon.dsh.core.platform.ShizukuShell
import io.github.mam15mon.dsh.nativeextra.NativeRoot
import io.github.mam15mon.dsh.nativeextra.PhoneShell
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import javax.inject.Provider

/**
 * The model-facing `capability/list` (every tool the app can offer). Every byte here is input
 * tokens on every request of a conversation that has the tool loaded, so the descriptors are kept
 * within a budget. With `DSH_CAPABILITY_DUMP=<file>` the list is also written out (the engine's
 * token measurements replay it through a fake bridge).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class CapabilityListTest {
    /** Allocate unused collaborators; PhoneShell needs a real context for its descriptor label. */
    private fun <T : ToolSet> build(type: Class<T>, overrides: Map<Class<*>, Any> = emptyMap()): T {
        val ctor = type.constructors.single()
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        val args = ctor.parameterTypes.map { p ->
            overrides[p] ?: when {
                p == Context::class.java -> ApplicationProvider.getApplicationContext<Context>()
                p == PhoneShell::class.java -> PhoneShell(
                    ApplicationProvider.getApplicationContext<Context>(),
                    allocate.invoke(unsafe, ShizukuShell::class.java) as ShizukuShell,
                )
                p.isInterface -> java.lang.reflect.Proxy.newProxyInstance(p.classLoader, arrayOf(p)) { _, _, _ -> error("not used") }
                else -> allocate.invoke(unsafe, p)
            }
        }
        @Suppress("UNCHECKED_CAST")
        return ctor.newInstance(*args.toTypedArray()) as T
    }

    private fun listed(): List<ToolDescriptor> = listOf(
        FileTools::class.java, AppTools::class.java, ScreenTools::class.java, SystemTools::class.java, NotificationTools::class.java,
        CommsTools::class.java, MediaTools::class.java, ClipboardTools::class.java, BrowserTools::class.java, RuleTools::class.java,
        KnowledgeTools::class.java,
    ).flatMap { build(it).tools }.map { CapabilityHub.listed(it) }

    @Test fun `descriptors stay within the token budget`() {
        checkBudget(root = false)
    }

    @Test fun `root descriptors stay within the token budget`() {
        checkBudget(root = true)
    }

    @Test fun `list setter is registered with required arguments`() {
        val tool = build(ScreenTools::class.java).tools.single { it.name == "screen_set_list_value" }
        assertEquals(ToolGroup.Screen, tool.group)
        assertEquals(Risk.write, tool.risk)
        assertTrue(tool.needsUnlock)
        val schema = tool.descriptor.inputSchema
        val props = schema.getValue("properties").jsonObject
        for (name in listOf("node", "value", "screen")) assertEquals("string", props.getValue(name).jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(setOf("node", "value"), schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
    }

    @Test fun `datetime setter is registered with required arguments`() {
        val tool = build(ScreenTools::class.java).tools.single { it.name == "screen_set_datetime" }
        assertEquals(ToolGroup.Screen, tool.group)
        assertEquals(Risk.write, tool.risk)
        assertTrue(tool.needsUnlock)
        val schema = tool.descriptor.inputSchema
        val props = schema.getValue("properties").jsonObject
        assertEquals("string", props.getValue("datetime").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("boolean", props.getValue("confirm").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("string", props.getValue("screen").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(setOf("datetime"), schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
    }

    @Test fun `screen read exposes and validates optional OCR region arguments`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NativeRoot.setEnabled(context, false)
        val shell = PhoneShell(context, ShizukuShell(context, ShellAccess(context)))
        val tool = build(ScreenTools::class.java, mapOf(PhoneShell::class.java to shell))
            .tools.single { it.name == "screen_read" }
        val schema = CapabilityHub.listed(tool).inputSchema
        val fields = listOf("ocrX", "ocrY", "ocrWidth", "ocrHeight")
        for (field in fields) {
            assertEquals("integer", schema.getValue("properties").jsonObject.getValue(field).jsonObject.getValue("type").jsonPrimitive.content)
            assertTrue(schema["required"]?.jsonArray.orEmpty().none { it.jsonPrimitive.content == field })
        }
        val call = CallContext("session", "call", false)
        val partial = buildJsonObject { put("screen", "main"); put("ocrX", 10) }
        val malformed = buildJsonObject {
            put("screen", "main")
            put("ocrX", 10)
            put("ocrY", 20)
            put("ocrWidth", 0.5)
            put("ocrHeight", 40)
        }
        for ((args, message) in listOf(partial to "together", malformed to "ocrWidth must be an integer")) {
            val error = assertThrows(InvalidArgsException::class.java) { runBlocking { tool.invoke(args, call) } }
            assertTrue(error.message.orEmpty().contains(message))
        }
    }

    @Test fun `rule list exposes only the summary fields`() = runBlocking {
        val rule = RuleEntity(id = 7, specJson = """
            {"name":"Arrival","trigger":{"type":"geofence","lat":30.125,"lng":120.125},
             "conditions":[{"type":"wifi","connected":true,"ssid":"Private network"}],
             "action":{"type":"agent","prompt":"Private prompt"}}
        """.trimIndent())
        val dao = java.lang.reflect.Proxy.newProxyInstance(RuleDao::class.java.classLoader, arrayOf(RuleDao::class.java)) { _, method, _ ->
            check(method.name == "all")
            listOf(rule)
        } as RuleDao
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val hub = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, TriggerHub::class.java) as TriggerHub
        val tools = build(RuleTools::class.java, mapOf(RuleDao::class.java to dao, Provider::class.java to Provider { hub })).tools
        val result = tools.single { it.name == "rule_list" }.invoke(JsonObject(emptyMap()), CallContext("session", "call", false))
        assertEquals("""[{"id":7,"enabled":true,"name":"Arrival"}]""", (result.content.single() as Content.Text).text)
        assertEquals(Risk.dangerous, tools.single { it.name == "rule_get" }.risk)
    }

    private fun checkBudget(root: Boolean) {
        NativeRoot.setEnabled(ApplicationProvider.getApplicationContext<Context>(), root)
        val tools = listed()
        val json = JsonArray(tools.map { RpcJson.encodeToJsonElement(ToolDescriptor.serializer(), it) }).toString()
        if (!root) System.getenv("DSH_CAPABILITY_DUMP")?.takeIf { it.isNotBlank() }?.let { File(it).writeText(json) }
        assertTrue("no tools", tools.isNotEmpty())
        tools.forEach { t ->
            val size = RpcJson.encodeToJsonElement(ToolDescriptor.serializer(), t).toString().length
            assertTrue("${t.name}: descriptor is $size chars (budget $PER_TOOL)", size <= PER_TOOL)
        }
        assertTrue("capability/list is ${json.length} chars (budget $TOTAL)", json.length <= TOTAL)
    }

    companion object {
        /** rule_create (the RuleSpec reference) is the largest at ~2.1k characters. */
        const val PER_TOOL = 2_200
        /** All ~67 tools, as JSON (descriptions are most of it): ~40k characters ≈ 11k tokens. */
        const val TOTAL = 43_500
    }
}
