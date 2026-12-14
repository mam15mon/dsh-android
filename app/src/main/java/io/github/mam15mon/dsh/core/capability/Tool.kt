package io.github.mam15mon.dsh.core.capability

import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add

@Serializable
data class ToolDescriptor(
    val name: String,
    val group: String,
    val description: String,
    val inputSchema: JsonObject,
    val risk: Risk,
    val needsUnlock: Boolean,
    /** Execution budget. The bridge also allows time for attended user decisions. */
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 5 * 60_000L
        const val UNLOCK_TIMEOUT_MS = 15 * 60_000L
        const val USER_WAIT_MS = 15 * 60_000L
    }
}

sealed interface Content {
    data class Text(val text: String) : Content
    data class Image(val mimeType: String, val base64: String) : Content
}

class ToolResult(
    val ok: Boolean,
    val content: List<Content>,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    /** Measured effect of a screen/app action, for the loop guard (not sent to the engine). */
    val outcome: ActionOutcome? = null,
    /** Fingerprint of the screen the call left behind ([Frame.fingerprint]), for the loop guard. */
    val screen: Int? = null,
    /** In-process batch tree or receipt. Never exposed by the bridge. */
    internal val batchData: JsonObject? = null,
) {
    fun withOutcome(o: ActionOutcome?, screen: Int? = this.screen) = ToolResult(ok, content, errorCode, errorMessage, o, screen, batchData)

    /** Adds a paragraph to the model-facing text (the error message too, for failed calls). */
    fun appendText(text: String): ToolResult {
        val i = content.indexOfLast { it is Content.Text }
        val next = if (i < 0) listOf(Content.Text(text)) + content
            else content.toMutableList().also { it[i] = Content.Text((it[i] as Content.Text).text + "\n\n" + text) }
        return ToolResult(ok, next, errorCode, errorMessage?.let { "$it\n\n$text" }, outcome, screen, batchData)
    }

    /** Puts a line before the model-facing text (e.g. which screen the call used). */
    fun prependText(text: String): ToolResult {
        val i = content.indexOfFirst { it is Content.Text }
        val next = if (i < 0) listOf(Content.Text(text)) + content
            else content.toMutableList().also { it[i] = Content.Text(text + "\n" + (it[i] as Content.Text).text) }
        return ToolResult(ok, next, errorCode, errorMessage?.let { "$text\n$it" }, outcome, screen, batchData)
    }

    companion object {
        fun text(text: String) = ToolResult(true, listOf(Content.Text(text)))
        fun image(mime: String, b64: String, caption: String? = null) =
            ToolResult(true, listOfNotNull(caption?.let { Content.Text(it) }, Content.Image(mime, b64)))
        fun error(code: String, message: String) = ToolResult(false, listOf(Content.Text(message)), code, message)
    }
}

/** Thrown by tools when an Android permission or service is missing. */
open class PermissionMissingException(val what: String) : Exception(what)
class InvalidArgsException(message: String) : Exception(message)
internal class RunBlocked : CancellationException("Session is no longer allowed to act")

/** A single screen action with no confirmed outcome needs a fresh read before the same write. */
internal class ScreenWriteGuard {
    private data class Key(val root: String, val display: Int, val action: String)
    private class Attempt { @Volatile var needsRead = false }
    private val pending = java.util.concurrent.ConcurrentHashMap<Key, Attempt>()
    private val options = setOf("screen", "expect", "return_mode", "max_nodes", "include_system_ui", "include_unchanged", "ocr", "ocr_region")

    suspend fun invoke(sid: String, display: Int, name: String, args: JsonObject, dispatch: suspend () -> ToolResult): ToolResult {
        val root = sid.substringBefore('/')
        if (name == "screen_read") {
            // A read started before the write finished cannot clear it.
            val prior = pending.filter { (k, v) -> k.root == root && k.display == display && v.needsRead }
            return dispatch().also { result ->
                if (result.ok && result.outcome in listOf(ActionOutcome.ReadChanged, ActionOutcome.ReadUnchanged))
                    prior.forEach { (k, v) -> pending.remove(k, v) }
            }
        }
        val key = Key(root, display, name + digest(JsonObject(args - options)))
        val attempt = Attempt()
        if (pending.putIfAbsent(key, attempt) != null)
            return ToolResult.error("unresolved_write", "Do not repeat this action. Use screen_read on the same display to verify its effect first.")
        try {
            val result = dispatch()
            val line = (result.content.firstOrNull() as? Content.Text)?.text?.substringBefore('\n')
            val receipt = line?.takeIf { it.startsWith('{') }?.let { Json.parseToJsonElement(it) as? JsonObject }
            attempt.needsRead = receipt?.get("action_sent") != JsonPrimitive(false) && receipt?.get("expected_result") != JsonPrimitive(true)
            return result
        } catch (e: CancellationException) {
            attempt.needsRead = e !is RunBlocked
            throw e
        } finally {
            if (!attempt.needsRead) pending.remove(key, attempt)
        }
    }
}

/** One cancellable timer across retries and batch steps. Only explicit user waits stop the clock. */
internal class ExecutionBudget(private val scope: CoroutineScope, private var remainingMs: Long) {
    class Expired : Exception()
    private var started = 0L
    private lateinit var timer: Job

    fun resume() {
        started = System.nanoTime()
        timer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(remainingMs)
            throw Expired()
        }
    }

    fun pause() {
        timer.cancel()
        remainingMs -= (System.nanoTime() - started) / 1_000_000
    }
}

/**
 * One capability call. [deadlineMs] is the hard elapsedRealtime deadline, including user waits.
 */
class CallContext(
    val sessionId: String,
    val callId: String,
    val unattended: Boolean,
    val deadlineMs: Long = Long.MAX_VALUE,
    /** From the engine (its hardline and approvals ran); false for rule "steps", which call tools directly. */
    val viaEngine: Boolean = false,
    /** Set only by the local batch executor, never by tool arguments. */
    val boundDisplayId: Int? = null,
) {
    @Volatile var waitingFor: String? = null
    internal var batchProgress: BatchProgress? = null
    internal var batchFrame: Frame? = null
    internal var runAllowed: (suspend (String) -> Boolean)? = null
    internal var executionMs = Long.MAX_VALUE
    internal var execution: ExecutionBudget? = null
    internal var batchLock: Mutex? = null

    internal suspend fun executeWithin(ms: Long, block: suspend () -> ToolResult): ToolResult? = try {
        coroutineScope {
            val budget = ExecutionBudget(this, ms)
            execution = budget
            budget.resume()
            try { block() } finally { budget.pause(); execution = null }
        }
    } catch (_: ExecutionBudget.Expired) {
        null
    }

    internal suspend fun checkRun() {
        currentCoroutineContext().ensureActive()
        if (sessionId.isNotEmpty() && runAllowed?.invoke(sessionId) == false) throw RunBlocked()
        currentCoroutineContext().ensureActive()
    }

    internal suspend fun checkBatchFrame(frame: Frame) {
        checkRun()
        if (boundDisplayId == null) return
        val previous = batchFrame
        if (previous == null || frame.appTruncated || !previous.sameLayout(frame) || previous.ids != frame.ids)
            throw InvalidArgsException("Screen changed before dispatch; read again")
    }

    /** Runs a user-facing wait, recording what it waits for (cleared when it ends or is cancelled). */
    suspend fun <T> waitFor(what: String, block: suspend () -> T): T {
        checkRun()
        execution?.pause()
        batchLock?.unlock(batchProgress)
        waitingFor = what
        val result = try { block() } finally { waitingFor = null }
        execution?.resume()
        batchLock?.lock(batchProgress)
        checkRun()
        return result
    }
}

abstract class Tool(
    val name: String,
    val group: ToolGroup,
    val risk: Risk,
    val needsUnlock: Boolean,
    val description: String,
    schema: SchemaBuilder.() -> Unit,
    /** Shizuku dependency; CapabilityHub appends the live availability to the description. */
    val shell: ShellUse = ShellUse.None,
    /** What happens without Shizuku (model-facing, e.g. "open the Wi-Fi panel for the user to tap"). */
    val shellFallback: String? = null,
    /** See [ToolDescriptor.timeoutMs]. */
    timeoutMs: Long = if (needsUnlock) ToolDescriptor.UNLOCK_TIMEOUT_MS else ToolDescriptor.DEFAULT_TIMEOUT_MS,
) {
    val descriptor = ToolDescriptor(name, group.id, description, SchemaBuilder().apply(schema).build(), risk, needsUnlock, timeoutMs)
    abstract suspend fun invoke(args: JsonObject, call: CallContext): ToolResult
}

/** Small JSON-Schema DSL for tool inputs. */
class SchemaBuilder {
    private val props = LinkedHashMap<String, JsonObject>()
    private val required = mutableListOf<String>()

    private fun add(name: String, required: Boolean, o: JsonObject) { props[name] = o; if (required) this.required += name }
    // Every byte here is input on every request that has the tool loaded (issue #36): empty
    // descriptions and an empty `required` are left out.
    private fun JsonObjectBuilder.describe(desc: String) { if (desc.isNotBlank()) put("description", desc) }
    fun string(name: String, desc: String, required: Boolean = false, enum: List<String>? = null) = add(name, required, buildJsonObject {
        put("type", "string"); describe(desc)
        if (enum != null) putJsonArray("enum") { enum.forEach { add(it) } }
    })
    fun int(name: String, desc: String, required: Boolean = false) = add(name, required, buildJsonObject { put("type", "integer"); describe(desc) })
    fun number(name: String, desc: String, required: Boolean = false) = add(name, required, buildJsonObject { put("type", "number"); describe(desc) })
    fun bool(name: String, desc: String, required: Boolean = false) = add(name, required, buildJsonObject { put("type", "boolean"); describe(desc) })
    fun strings(name: String, desc: String, required: Boolean = false) = add(name, required, buildJsonObject {
        put("type", "array"); describe(desc); putJsonObject("items") { put("type", "string") }
    })
    fun obj(name: String, desc: String, required: Boolean = false) = add(name, required, buildJsonObject { put("type", "object"); describe(desc) })
    fun raw(name: String, schema: JsonObject, required: Boolean = false) = add(name, required, schema)
    /** The `screen` parameter of tools that act on or open a screen (the phone section explains the background screen). */
    fun screen() = string("screen", SCREEN_DESC, enum = listOf("agent", "main"))

    fun build() = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { props.forEach { (k, v) -> put(k, v) } }
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(it) } }
        put("additionalProperties", false)
    }

    companion object {
        const val SCREEN_DESC = "agent=background (default), main=user"
    }
}

// ---- argument helpers ---------------------------------------------------------------------------

fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
fun JsonObject.optStr(k: String): String? = str(k)?.trim()?.takeIf { it.isNotEmpty() }
fun JsonObject.reqStr(k: String): String = str(k)?.takeIf { it.isNotEmpty() } ?: throw InvalidArgsException("missing '$k'")
fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.let { p ->
    p.intOrNull ?: p.doubleOrNull?.takeIf { it.isFinite() && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.let { Math.round(it).toInt() }
}
fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.let { p -> p.longOrNull ?: p.doubleOrNull?.takeIf { it.isFinite() }?.let { Math.round(it) } }
fun JsonObject.double(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.let { p -> p.booleanOrNull ?: p.contentOrNull?.lowercase()?.toBooleanStrictOrNull() }
/** A string array; a single string is accepted as a one-element list (models often send that). */
fun JsonObject.strs(k: String): List<String> = when (val v = this[k]) {
    is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> listOfNotNull(v.contentOrNull?.takeIf { it.isNotEmpty() })
    else -> emptyList()
}
fun JsonElement?.asList(): List<JsonElement> = (this as? JsonArray)?.jsonArray ?: emptyList()
