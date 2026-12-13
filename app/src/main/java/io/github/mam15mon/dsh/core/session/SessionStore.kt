package io.github.mam15mon.dsh.core.session

import android.content.Context
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.capability.CapabilityHub
import io.github.mam15mon.dsh.core.capability.ShotStore
import io.github.mam15mon.dsh.core.data.EventEntity
import io.github.mam15mon.dsh.core.data.RuleDao
import io.github.mam15mon.dsh.core.data.SessionDao
import io.github.mam15mon.dsh.core.data.SessionEntity
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.core.data.UsageDao
import io.github.mam15mon.dsh.core.data.UsageEntity
import io.github.mam15mon.dsh.core.engine.EngineBackgroundStartException
import io.github.mam15mon.dsh.core.engine.EngineManager
import io.github.mam15mon.dsh.core.engine.EngineState
import io.github.mam15mon.dsh.core.engine.JsonRpcPeer
import io.github.mam15mon.dsh.core.engine.TurnWakeLock
import io.github.mam15mon.dsh.core.engine.EngineStartException
import io.github.mam15mon.dsh.core.engine.JsonRpcException
import io.github.mam15mon.dsh.core.engine.NoCredentialsException
import io.github.mam15mon.dsh.core.trigger.AgentStepCache
import io.github.mam15mon.dsh.core.extensions.PluginCommand
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.engine.SdkEngine
import io.github.mam15mon.dsh.core.remote.RemoteEngine
import io.github.mam15mon.dsh.core.remote.RemoteEngines
import io.github.mam15mon.dsh.core.remote.RemoteErrors
import io.github.mam15mon.dsh.core.remote.RemoteException
import io.github.mam15mon.dsh.core.model.PermissionPreset
import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.ruleIdOfSession
import io.github.mam15mon.dsh.core.capability.tools.hasAllFilesAccess
import io.github.mam15mon.dsh.core.platform.AppVisibility
import io.github.mam15mon.dsh.core.platform.Connectivity
import io.github.mam15mon.dsh.core.platform.DeferredRuns
import io.github.mam15mon.dsh.core.platform.Notifications
import io.github.mam15mon.dsh.core.platform.Workspace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

enum class ApprovalOutcome { AllowOnce, AllowSession, Reject }

/** The engine refused a conversation's model route (`android/session/model`, #53). */
class SessionModelRefused(val label: String, message: String, cause: Throwable) : Exception(message, cause)

/**
 * Sessions: sends prompts, persists every `session.event` (plus app-local error/stop records) as
 * the single log both the conversation and trajectory views project from, keeps the app-side
 * message queue, and answers dsh's server requests (approvals, user questions) and the
 * capability layer's just-in-time permission requests.
 */
@Singleton
class SessionStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: EngineManager,
    private val dao: SessionDao,
    private val rules: RuleDao,
    private val agentStepCache: AgentStepCache,
    private val usage: UsageDao,
    private val settings: SettingsRepository,
    private val capabilities: CapabilityHub,
    private val wakeLock: TurnWakeLock,
    /** `android.ext.*` notifications (plugin progress / changes / notices) go to 设置 → 扩展. */
    private val extensions: dagger.Lazy<io.github.mam15mon.dsh.core.extensions.ExtensionsRepository>,
    /** Remote mode (#51): conversations of a host run on that computer's dsh, everything else on [engine]. */
    private val remotes: RemoteEngines,
    private val autoUnlock: io.github.mam15mon.dsh.nativeextra.AutoUnlock,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> android.util.Log.e(TAG, "session task crashed", e) })
    private val states = ConcurrentHashMap<String, MutableStateFlow<SessionLive>>()
    private val loadLock = Mutex()
    private val watchLocks = ConcurrentHashMap<String, Mutex>()
    private val announced = ConcurrentHashMap<Pair<String, Int>, String>()
    private val approvals = ConcurrentHashMap<String, CompletableDeferred<ApprovalOutcome>>()
    private val questions = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    private val permissions = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val takeovers = ConcurrentHashMap<String, CompletableDeferred<TakeoverAnswer>>()
    /**
     * Sessions whose task was already continued automatically once (after an engine loss or an
     * offline failure). Kept across the continuation turn and after it, so a continuation that
     * fails again can never arm another one; cleared only when the user starts a new task (a
     * non-app prompt on an idle or network-waiting session, 重试) or stops the run.
     */
    private val autoContinued = ConcurrentHashMap.newKeySet<String>()
    private val sessionGrants = ConcurrentHashMap<String, MutableSet<String>>()
    /** sessionId -> engine generation it was last resumed/created in. */
    private val resumedIn = ConcurrentHashMap<String, Int>()
    /** 工作目录 chosen for conversations that have not reached the engine yet (#76); sent before their first prompt. */
    private val _pendingWorkingDirectories = MutableStateFlow<Map<String, String>>(emptyMap())
    val pendingWorkingDirectories: StateFlow<Map<String, String>> = _pendingWorkingDirectories
    private val logSeqs = LogSeqs()
    private val localSeq = AtomicLong(-System.currentTimeMillis())
    /** Prompt attempts per session; an `app/error` is reported once per attempt (see [appendLocal]). */
    private val attempts = ConcurrentHashMap<String, Int>()
    private val errorReported = ConcurrentHashMap<String, Int>()
    /** viewer (a conversation screen) -> the session it shows. */
    private val viewers = ConcurrentHashMap<Any, String>()
    /**
     * Root sessions the app owns (a row it wrote, see [SessionVisibility]); only these and their
     * subagents (`root/child`) get a [status] entry. Plugins' background sessions run in the same
     * engine but must not drive the sidebar, the floating ball or the "running" notification's tap.
     */
    private val ownedRoots = ConcurrentHashMap.newKeySet<String>()

    /** Conversations deleted in this process: their ids are never prompted again (see [deleted]). */
    private val deletedIds = ConcurrentHashMap.newKeySet<String>()
    private val _deleted = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /**
     * A conversation was deleted. A screen showing it moves to a new one: the engine keeps the deleted
     * session's log, so a message under the same id would continue it, or fail after an engine restart (#57).
     */
    val deleted: SharedFlow<String> = _deleted.asSharedFlow()

    private val _status = MutableStateFlow<Map<String, RowStatus>>(emptyMap())
    /** Live sidebar status per session (approval / question / running). */
    val status: StateFlow<Map<String, RowStatus>> = _status.asStateFlow()

    /** The session list (drawer, quick panel): [SessionVisibility.listed], the rule notifications share. */
    val conversations: Flow<List<SessionEntity>> = dao.observeTopLevel().map { rows -> Forks.listed(rows.filter(SessionVisibility::listed)) }

    /** Where [sessionId] stands among its forks (#2): its source, and its latest edit / retry if it was replaced. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun lineage(sessionId: String): Flow<Lineage> = dao.observe(sessionId).flatMapLatest { row ->
        val source = row?.forkOf?.let { dao.observe(it) } ?: flowOf(null)
        combine(source, dao.observeForks(sessionId)) { src, forks ->
            Lineage(ForkKind.of(row?.forkKind), src, forks.firstOrNull { !it.archived && ForkKind.of(it.forkKind)?.replacesSource == true })
        }
    }

    init {
        // A previous process cannot supply a live engine callback for an interrupted turn.
        scope.launch {
            dao.running().forEach { row ->
                dao.setRunning(row.id, false)
                if (row.parentId == null) {
                    val live = flowOf(row.id).value
                    if (live.needsReview && !live.blocked) changeWatch(row.id) { it.copy(watch = it.watch.copy(hold = RunHold.Disconnected)) }
                    appendLocal(row.id, "app/error", buildJsonObject {
                        put("kind", "engine_lost"); put("message", context.getString(R.string.err_interrupted_previous))
                    })
                }
            }
        }
    }
    fun observeSession(id: String): Flow<SessionEntity?> = dao.observe(id)

    suspend fun state(sessionId: String): StateFlow<SessionLive> = flowOf(sessionId)

    private suspend fun flowOf(sessionId: String): MutableStateFlow<SessionLive> = states[sessionId] ?: loadLock.withLock {
        states[sessionId]?.let { return it }
        val entity = dao.get(sessionId)
        if (entity != null && entity.parentId == null) ownedRoots += sessionId
        // Parsing a long log (tool results included) is real work: never on the caller's (often Main) thread.
        val events = dao.events(sessionId).let { rows -> withContext(Dispatchers.Default) { rows.mapTo(mutableListOf()) { it.toLogged() } } }
        val watch = RunWatch.restore(events)
        // Persist the loss before publishing the state. Dismissing the dock must not make the turn retryable.
        val latest = RunWatch.latest(events)
        if (latest != null && watch.hold == RunHold.Expired && latest.data.s("hold") != RunHold.Expired.name) {
            val seq = localSeq.updateAndGet { minOf(it, latest.seq) - 1 }
            val expired = LoggedEvent(seq, RunWatch.EVENT, System.currentTimeMillis(), watch.checkpoint())
            dao.insertEvent(EventEntity(sessionId, seq, expired.type, expired.data.toString(), expired.time))
            events += expired
        }
        val preset = entity?.preset?.let { PermissionPreset.of(it) } ?: settings.current().defaultPreset
        android.util.Log.i(TAG, "session $sessionId loaded: preset ${preset.id} (${if (entity?.preset != null) "session row" else "settings default"})")
        MutableStateFlow(SessionLive(sessionId, entity?.title ?: "", events, running = false, preset = preset, modeId = entity?.modeId,
            model = SessionModels.of(entity), workspace = entity?.workspace, exists = entity != null, hostId = entity?.hostId, watch = watch))
            .also { states[sessionId] = it }
    }

    private suspend fun mutate(sessionId: String, f: (SessionLive) -> SessionLive) {
        val flow = flowOf(sessionId)
        flow.update(f)
        val s = flow.value
        val st = when {
            s.approvals.isNotEmpty() || s.permissions.isNotEmpty() || s.takeovers.isNotEmpty() -> RowStatus.Approval
            s.questions.isNotEmpty() -> RowStatus.Question
            s.blocked -> RowStatus.Idle
            s.running -> RowStatus.Running
            else -> RowStatus.Idle
        }
        if (sessionId.substringBefore('/') in ownedRoots) _status.update { if (it[sessionId] == st) it else it + (sessionId to st) }
        // CPU stays awake only while some turn is actively running (not while it waits for the user, an unlock or the network).
        if (states.values.any { it.value.active && states[it.value.sessionId.substringBefore('/')]?.value?.blocked != true }) wakeLock.hold() else wakeLock.release()
        if (hasRunning()) autoUnlock.onBusy() else autoUnlock.scheduleRelock { !hasRunning() }
    }

    private fun EventEntity.toLogged() = LoggedEvent(seq, type, time, RpcJson.parseToJsonElement(json) as JsonObject)

    fun hasRunning() = states.values.any { it.value.running }

    /** Whether a conversation of [hostId] (null = this phone) runs. */
    fun hasRunning(hostId: String?) = states.values.any { it.value.running && it.value.hostId == hostId }

    /** The runtime of [hostId]'s conversations: this phone's engine (null) or that computer's dsh (#51). */
    private fun engineOf(hostId: String?): SdkEngine = hostId?.let(remotes::engine) ?: engine

    private val SdkEngine.hostId: String? get() = (this as? RemoteEngine)?.hostId

    /**
     * Where a new conversation runs (the home screen's workspace, #51): [hostId]'s dsh, or this phone (null).
     * Fixed once its row exists: its history lives in that runtime.
     */
    suspend fun setHost(sessionId: String, hostId: String?) {
        if (dao.get(sessionId) == null) mutate(sessionId) { if (it.exists) it else it.copy(hostId = hostId) }
    }

    /**
     * Runs the engine is executing now. A fresh prompt still waiting for the engine to start is not
     * one, but a running session that is steered (sent to again mid-turn) is: [prompt] leaves its
     * startingEngine unset, so a route change never restarts the engine under it.
     */
    fun hasEngineRuns() = states.values.any { it.value.running && !it.value.startingEngine && it.value.hostId == null }

    fun newSessionId(): String = UUID.randomUUID().toString()

    /**
     * Which session [viewer] (a conversation screen: home, quick panel) shows; null when it goes
     * away. A session counts as seen while any viewer shows it (clears its completed-unread dot); also
     * called again when the screen comes back to the front. Seeing it clears its notification (#43).
     */
    fun setViewing(viewer: Any, sessionId: String?) {
        if (sessionId == null) viewers.remove(viewer) else viewers[viewer] = sessionId
        if (sessionId != null) {
            runCatching { Notifications.cancelSession(context, sessionId) }
            scope.launch { dao.setUnread(sessionId, false) }
        }
    }

    /**
     * A session the engine runs for someone else ([SessionVisibility]): it reported events, but the app never
     * wrote a row for it (a plugin's background session). Links to it open nothing. A new conversation that
     * is still being created (quick panel 在应用中打开, a deferred run) has no engine events yet and is not one.
     */
    suspend fun isForeign(sessionId: String): Boolean =
        dao.get(sessionId) == null && states[sessionId]?.value?.events?.any { it.seq >= 0 } == true

    private fun isViewed(sessionId: String) = sessionId in viewers.values

    /** Subagent logs, from the live per-session state (loaded once, then kept current by the event stream). */
    suspend fun childEvents(sessionId: String): List<List<LoggedEvent>> =
        dao.children(sessionId).map { c -> flowOf(c.id).value.events }

    /** Every subagent's log under [sessionId], theirs included (a subagent may start its own). */
    suspend fun subagentEvents(sessionId: String): List<List<LoggedEvent>> {
        val out = mutableListOf<List<LoggedEvent>>()
        var level = listOf(sessionId)
        repeat(8) {
            level = level.flatMap { dao.children(it) }.map { it.id }.ifEmpty { return out }
            level.forEach { out += flowOf(it).value.events }
        }
        return out
    }

    /** The composer took the [SessionLive.restoredDraft]. */
    fun consumeRestoredDraft(sessionId: String) = scope.launch { mutate(sessionId) { it.copy(restoredDraft = null) } }

    // ---- sending ---------------------------------------------------------------------------------

    /**
     * User send from the composer. While a run is active the message waits in the app-side queue
     * (dsh 排队发送) unless [now] is set (插话发送) or it carries images: then it is steered into the
     * running turn ([steer]).
     */
    suspend fun send(sessionId: String, text: String, images: List<Pair<String, String>> = emptyList(), now: Boolean = false) {
        // The session's preset is the store's (row value, or the settings default for a new id;
        // setPreset changes it): a caller's copy can belong to the previously shown session.
        val session = flowOf(sessionId)
        val initial = session.value
        if (initial.blocked) return restoreDraft(sessionId, text)
        // Resolving an unknown slash word may start the engine. Re-read the session before dispatch.
        val pluginCommand = initial.hostId == null && PluginCommand.nameOf(text)?.let { extensions.get().store.hasCommand(it) } == true
        val live = session.value
        if (live.blocked || live.hostId != initial.hostId) return restoreDraft(sessionId, text)
        if (pluginCommand) return command(sessionId, text.trim(), images)
        if (live.running && !now && images.isEmpty()) {
            mutate(sessionId) { it.copy(queue = it.queue + QueuedMessage(UUID.randomUUID().toString(), text)) }
            return
        }
        if (live.steerable) steer(sessionId, text, images) else prompt(sessionId, text, images = images)
    }

    private suspend fun restoreDraft(sessionId: String, text: String) {
        mutate(sessionId) { it.copy(restoredDraft = listOfNotNull(it.restoredDraft, text).joinToString("\n\n")) }
    }

    /** Third-party plugins' "/" commands (#100), as the engine last reported them. */
    val pluginCommands: StateFlow<List<PluginCommand>> by lazy { extensions.get().store.commands }
    val commandLoad get() = extensions.get().store.commandLoad
    private val pluginQueries = PluginQueries()

    fun clearPluginCommands() {
        extensions.get().store.replaceCommands(emptyList())
        states.values.forEach { flow ->
            flow.update { if (it.hostId == null && it.activeCommandIds.isNotEmpty()) it.copy(activeCommandIds = emptySet()) else it }
        }
    }

    /** The "/" list opened: ask a running engine again (never started just for this). */
    fun refreshPluginCommands() {
        if (engine.state.value == EngineState.Ready) scope.launch { extensions.get().store.refreshCommands() }
    }

    /**
     * Runs a plugin's command [line] through `session/query` (js patch 31, ENGINE-CONTRACT §2.9): dsh's registry
     * runs the handler without a model turn and logs `command/run` / `command/done`, which the conversation shows.
     * What the command does to the conversation arrives as ordinary events (a rewind's replacement marker, a turn
     * it starts). A failure before the engine ran it is logged as an `app/command` record.
     */
    private suspend fun command(sessionId: String, line: String, images: List<Pair<String, String>>) {
        val now = System.currentTimeMillis()
        val live = flowOf(sessionId).value
        if (live.hostId != null) return
        val request = PluginQuery(line)
        val existing = dao.get(sessionId)
        if (existing == null) {
            val model = live.model ?: SessionModels.default(settings.current())
            val workspace = SessionWorkspaces.initial(live.workspace, io.github.mam15mon.dsh.nativeextra.NativeRoot.selected(context), io.github.mam15mon.dsh.nativeextra.NativeRoot.enabled(context))
            dao.upsert(SessionEntity(sessionId, request.label, now, now, preset = live.preset.id, modeId = live.modeId,
                modelProvider = model.provider, modelId = model.model, modelEffort = model.effort, workspace = workspace))
            mutate(sessionId) { it.copy(exists = true, model = model, workspace = workspace) }
        }
        if (existing?.parentId == null) ownedRoots += sessionId
        engine.cancelIdleShutdown()
        try {
            if (!io.github.mam15mon.dsh.nativeextra.NativeRoot.enabled(context)) workingDirectoryProblem(sessionId)?.let { (path, why) ->
                error(context.getString(if (why == Workspace.Unavailable.NeedsAllFilesAccess) R.string.workdir_err_access else R.string.workdir_err_missing, path))
            }
            val model = runModel(sessionId)
            val sdk = engine.sdk(engine.sessionRoute(model))
            engine.markSessionOpened()
            val gen = engine.generation
            if (resumedIn[sessionId] != gen) {
                check(live.events.none { it.seq >= 0 } || resume(sdk, sessionId)) { "session/resume failed" }
                resumedIn[sessionId] = gen
            }
            // A command may start a turn (a plugin's follow-up): the conversation's settings go first, as for a prompt.
            sendPreset(sdk, sessionId, flowOf(sessionId).value.preset)
            sendMode(sdk, sessionId, flowOf(sessionId).value.modeId)
            sendModel(sdk, sessionId, engine.sessionRoute(model))
            applyWorkspace(sdk, sessionId)
            pluginQueries.send(sessionId, request) {
                if (flowOf(sessionId).value.blocked) return@send restoreDraft(sessionId, line)
                sdk.request("session/query", request.params(sessionId, images))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "command in $sessionId failed: ${e.javaClass.simpleName}")
            // A handler that threw is already logged by the engine (its command/done); anything earlier is ours to show.
            if (!request.started.isCompleted || request.started.await() == null) appendLocal(sessionId, "app/command", request.failure())
        } finally {
            // No done record after the ordered RPC reply means an unknown outcome, never a spinning history row.
            if (request.started.isCompleted) request.started.await()?.let { id ->
                flowOf(sessionId).update { if (id in it.activeCommandIds) it.copy(activeCommandIds = it.activeCommandIds - id) else it }
            }
            if (!hasRunning(null)) engine.scheduleIdleShutdown()
        }
    }

    fun removeQueued(sessionId: String, id: String) = scope.launch { mutate(sessionId) { s -> s.copy(queue = s.queue.filterNot { it.id == id }) } }

    /** 立即发送 on a queued message: steered into the running turn, or a new prompt when none runs. */
    suspend fun sendQueuedNow(sessionId: String, id: String) {
        if (flowOf(sessionId).value.blocked) return
        val q = flowOf(sessionId).value.queue.firstOrNull { it.id == id } ?: return
        mutate(sessionId) { s -> s.copy(queue = s.queue.filterNot { it.id == id }) }
        if (flowOf(sessionId).value.steerable) steer(sessionId, q.text) else prompt(sessionId, q.text)
    }

    /** A turn runs in the engine now (not one waiting for the engine to start or for the network). */
    private val SessionLive.steerable get() = running && !startingEngine && !waitingForNetwork &&
        // A computer's stock dsh has no steer mode (js patch 21): there a message waits for the turn (#51).
        hostId == null

    /**
     * Sends [text] into the running turn (`session/prompt` `mode: 'steer'`, ENGINE-CONTRACT §2): dsh
     * claims it at the turn's next step boundary, so the model sees it before its next request. It
     * shows at once as a pending bubble ([SessionLive.steers]) that the logged `user/message`
     * replaces ([SessionLive.withLogged]). A refused steer is not lost: while the run lasts it goes to
     * the queue (sent after the turn); with images, or once the run is over, through [prompt].
     */
    private suspend fun steer(sessionId: String, text: String, images: List<Pair<String, String>> = emptyList()) {
        val id = UUID.randomUUID().toString()
        mutate(sessionId) { it.withSteer(SteerMessage(id, text, images.size)) }
        // The user spoke: the capability guards start again, as for a prompt (steering stays the same task).
        capabilities.onUserPrompt(sessionId, text)
        try {
            val result = engine.sdk().request("session/prompt", buildJsonObject {
                put("sessionId", sessionId)
                putJsonArray("contentBlocks") {
                    addJsonObject { put("type", "text"); put("text", text) }
                    images.forEach { (mime, data) -> addJsonObject { put("type", "image"); put("mimeType", mime); put("data", data) } }
                }
                put("mode", "steer")
            }) as? JsonObject
            mutate(sessionId) { it.steerAccepted(id, result?.s("messageId")) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "steer into $sessionId refused: ${e.message}")
            val live = flowOf(sessionId).value
            // Already handed back (the run stopped or the engine was lost meanwhile).
            if (live.steers.none { it.id == id }) return
            if (images.isEmpty() && live.running) { mutate(sessionId) { it.steersQueued(listOf(id)) }; return }
            mutate(sessionId) { s -> s.copy(steers = s.steers.filterNot { it.id == id }) }
            prompt(sessionId, text, images = images)
        }
    }

    /**
     * Sends a prompt to the engine; creates the session row on first use. Never throws for
     * engine problems: a failure becomes an `app/error` record in the log (shown as a failed
     * turn with a retry affordance) and the session goes back to idle.
     */
    suspend fun prompt(sessionId: String, text: String, ruleId: Long? = null, images: List<Pair<String, String>> = emptyList(),
                       attachments: List<JsonObject> = emptyList(), preparedAt: Long? = null) {
        val now = System.currentTimeMillis()
        val existing = dao.get(sessionId)
        val flow = flowOf(sessionId)
        if (preparedAt != null) {
            if (!awaitPrompt(sessionId, preparedAt)) return
        } else if (flow.value.blocked) return
        val live = flow.value
        val started = if (live.running) live.runStartedAt ?: now else now
        attempts.merge(sessionId, 1, Int::plus)
        val appPrompt = text.startsWith(APP_PROMPT_PREFIX)
        // Steering a running turn (also a queued message sent now) stays part of the same task.
        if (!appPrompt && (!live.running || live.waitingForNetwork)) autoContinued.remove(sessionId)
        if (!appPrompt) capabilities.onUserPrompt(sessionId, text)
        // A prompt the app sent for the user is not re-sent verbatim by 重试 (that asks to continue).
        val retryText = text.takeUnless { appPrompt }
        if (existing?.parentId == null) ownedRoots += sessionId
        // A conversation the user starts keeps its own model from now on (#53): the one picked in the
        // composer, else a copy of the default. Automation runs use their per-rule override if any, else follow default.
        val effectiveRuleId = ruleId ?: ruleIdOfSession(sessionId)
        val ruleSpec = if (existing == null && effectiveRuleId != null) {
            rules.get(effectiveRuleId)?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson) }.getOrNull() }
        } else null
        val ownModel = if (live.hostId == null) {
            live.model
                ?: ruleSpec?.modelId?.let { SessionModel(ruleSpec.modelProvider.orEmpty(), it, ruleSpec.modelEffort) }
                ?: settings.current().takeIf { existing == null && effectiveRuleId == null }?.let(SessionModels::default)
        } else null
        val ownWorkspace = if (live.hostId == null) {
            ruleSpec?.workspace
                ?: SessionWorkspaces.initial(live.workspace, io.github.mam15mon.dsh.nativeextra.NativeRoot.selected(context), io.github.mam15mon.dsh.nativeextra.NativeRoot.enabled(context))
        } else null
        if (existing == null) {
            val title = ruleSpec?.name?.takeIf { it.isNotBlank() } ?: text.lineSequence().first().take(40)
            dao.upsert(SessionEntity(sessionId, title, now, now, ruleId, running = true, muted = ruleSpec?.let { !it.notifyOnSuccess } ?: false,
                preset = live.preset.id, modeId = live.modeId, modelProvider = ownModel?.provider, modelId = ownModel?.model, modelEffort = ownModel?.effort,
                workspace = ownWorkspace, hostId = live.hostId))
        } else {
            dao.setRunning(sessionId, true)
            if (effectiveRuleId != null) runCatching { rules.updateRunOutcome(sessionId, "started") }
        }
        // Steering a running session keeps it an engine run (no startingEngine): see hasEngineRuns.
        mutate(sessionId) { it.copy(running = true, exists = true, runStartedAt = started,
            startingEngine = it.startingEngine || !live.running, waitingForNetwork = false, model = it.model ?: ownModel, workspace = it.workspace ?: ownWorkspace) }
        val target = engineOf(live.hostId)
        target.cancelIdleShutdown()
        if (live.hostId == null && ruleIdOfSession(sessionId) != null && engine.restarts.open && engine.state.value != EngineState.Ready) {
            // Circuit breaker open: automations do not restart a crash-looping engine (Doctor shows why).
            fail(sessionId, "engine", context.getString(R.string.err_engine_crash_loop), null, retryText)
            return
        }
        // Checked before the engine sees the prompt (#92): dsh would move an unreachable working directory back
        // to home for good, and the user's choice would be lost with a missing permission or SD card (non-Root).
        if (live.hostId == null && !io.github.mam15mon.dsh.nativeextra.NativeRoot.enabled(context)) workingDirectoryProblem(sessionId)?.let { (path, why) ->
            val message = context.getString(if (why == Workspace.Unavailable.NeedsAllFilesAccess) R.string.workdir_err_access else R.string.workdir_err_missing, path)
            fail(sessionId, WORKDIR_ERROR, message, why.name, retryText)
            return
        }
        try {
            // A computer's dsh (#51) runs on the host's own model route and has none of the Android extensions.
            val model = if (target.androidExtensions) runModel(sessionId) else null
            val sdk = if (target is RemoteEngine) target.sdk() else engine.sdk(engine.sessionRoute(model!!))
            mutate(sessionId) { it.copy(startingEngine = false) }
            target.markSessionOpened()
            val gen = target.generation
            if (resumedIn[sessionId] != gen && (live.events.none { it.seq >= 0 } || resume(sdk, sessionId))) resumedIn[sessionId] = gen
            // The guard needs the conversation's permission mode (ENGINE-CONTRACT: android/session/permission),
            // plugin-mode its session mode (android/session/mode); both are re-sent before every prompt,
            // also after a resume (a new engine generation knows neither).
            if (model != null) {
                applyWorkspace(sdk, sessionId); sendPreset(sdk, sessionId, flowOf(sessionId).value.preset)
                sendMode(sdk, sessionId, flowOf(sessionId).value.modeId)
                // Its level is checked against what this engine reported (refreshed at start).
                sendModel(sdk, sessionId, engine.sessionRoute(model))
            }
            val request = buildJsonObject {
                put("sessionId", sessionId)
                putJsonArray("contentBlocks") {
                    addJsonObject { put("type", "text"); put("text", text) }
                    // An edited / retried message's own attachments (#2): dsh's durable references, sent as they were stored.
                    attachments.forEach { add(it) }
                    images.forEach { (mime, data) -> addJsonObject { put("type", "image"); put("mimeType", mime); put("data", data) } }
                }
            }
            if (!awaitPrompt(sessionId, started)) return
            try {
                sdk.request("session/prompt", request)
            } catch (e: JsonRpcException) {
                // #57: the engine has this session, but not open in this generation (it was opened in an earlier one
                // before any of its events reached the app, so it was not resumed above): open it, then prompt again.
                if (!SessionOpen.alreadyExists(e.message) || sessionId in deletedIds) throw e
                android.util.Log.w(TAG, "session $sessionId exists in the engine but was not open: resuming it (${e.message})")
                if (!resume(sdk, sessionId)) throw e
                resumedIn[sessionId] = gen
                if (model != null) {
                    applyWorkspace(sdk, sessionId); sendPreset(sdk, sessionId, flowOf(sessionId).value.preset)
                    sendMode(sdk, sessionId, flowOf(sessionId).value.modeId)
                    sendModel(sdk, sessionId, engine.sessionRoute(model))
                }
                if (!awaitPrompt(sessionId, started)) return
                sdk.request("session/prompt", request)
            }
        } catch (e: RemoteException) {
            fail(sessionId, RemoteErrors.KIND, RemoteErrors.message(context, e), e.kind.name, retryText)
        } catch (e: NoCredentialsException) {
            fail(sessionId, "no_credentials", e.message ?: "", null, retryText)
        } catch (e: SessionModelRefused) {
            fail(sessionId, "engine", context.getString(R.string.err_session_model, e.label, e.message ?: ""), null, retryText)
        } catch (e: EngineBackgroundStartException) {
            // Android 12+ refused the engine's foreground service from the background (e.g. battery
            // optimization re-enabled): degrade to a notification that runs the task when tapped.
            val rule = ruleId ?: ruleIdOfSession(sessionId)
            fail(sessionId, "engine", context.getString(R.string.err_bg_start), null, retryText, runOutcome = "deferred")
            val label = rule?.let { rules.get(it) }?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson).name }.getOrNull() }
                ?: dao.get(sessionId)?.title ?: text.take(40)
            DeferredRuns.post(context, sessionId, text, rule, label)
        } catch (e: EngineStartException) {
            fail(sessionId, "engine", e.message ?: "", e.log, retryText)
        } catch (e: JsonRpcException) {
            // A computer's dsh refused the request or its link closed meanwhile: not the phone's engine.
            if (target is RemoteEngine) fail(sessionId, RemoteErrors.KIND, e.message ?: "", e.code.toString(), retryText)
            else fail(sessionId, "engine", e.message ?: "", e.code.toString(), retryText)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(sessionId, "engine", e.message ?: e.javaClass.simpleName, null, retryText)
        }
    }

    /**
     * Re-opens a session logged in an earlier engine generation. dsh's resume can fail transiently
     * (the dead generation's journal lease, a timeout), and a prompt without it would start a
     * context-less session, so it is retried once; an unresumed session tries again on its next
     * prompt in this generation instead of being marked resumed.
     */
    private suspend fun applyWorkspace(sdk: io.github.mam15mon.dsh.core.engine.JsonRpcPeer, sessionId: String) {
        val pending = _pendingWorkingDirectories.value[sessionId]
        if (pending != null) {
            runCatching {
                sdk.request("session/working-directory/set", buildJsonObject {
                    put("sessionId", sessionId)
                    put("path", pending)
                })
            }.onSuccess { _pendingWorkingDirectories.update { it - sessionId } }
                .onFailure { android.util.Log.w(TAG, "session/working-directory/set before the first prompt of $sessionId", it) }
            return
        }
        val home = Workspace.home(context).path
        val current = flowOf(sessionId).value
        val defaultWorkspace = io.github.mam15mon.dsh.nativeextra.NativeRoot.selected(context)
        val target = SessionWorkspaces.resolve(current.workspace, defaultWorkspace, engine.isRootEngine, home)
        val lastLogged = current.events.lastOrNull { it.type == "working-directory/change" }?.data?.s("cwd")
        if (lastLogged != target && (target != home || current.workspace != null || (engine.isRootEngine && defaultWorkspace.isNotEmpty()))) {
            sdk.request("session/working-directory/set", buildJsonObject {
                put("sessionId", sessionId)
                put("path", target)
            })
        }
    }

    /** The conversation's working directory (pending, logged, or persisted) when it cannot be used now, and why (#92). */
    private suspend fun workingDirectoryProblem(sessionId: String): Pair<String, Workspace.Unavailable>? {
        val current = flowOf(sessionId).value
        val path = _pendingWorkingDirectories.value[sessionId]
            ?: current.events.lastOrNull { it.type == "working-directory/change" }?.data?.s("cwd")
            ?: current.workspace?.takeIf { it.isNotEmpty() }
            ?: return null
        return Workspace.unavailable(path, hasAllFilesAccess(context)) { java.io.File(it).isDirectory }?.let { path to it }
    }

    private suspend fun resume(sdk: io.github.mam15mon.dsh.core.engine.JsonRpcPeer, sessionId: String): Boolean {
        repeat(2) { attempt ->
            try {
                sdk.request("session/resume", buildJsonObject { put("sessionId", sessionId) })
                return true
            } catch (e: JsonRpcException) {
                if (e.message?.contains("already open") == true) return true
                android.util.Log.w(TAG, "session/resume $sessionId failed (attempt ${attempt + 1}): ${e.message}")
                if (attempt == 0) delay(RESUME_RETRY_MS)
            }
        }
        return false
    }

    /** Fire-and-forget [prompt] in the store's own scope (callers that are about to go away, e.g. a notification trampoline). */
    fun launchPrompt(sessionId: String, text: String, ruleId: Long? = null) { scope.launch { prompt(sessionId, text, ruleId) } }

    /**
     * Re-sends after a failure (重试): retries the prompt, or asks to continue. The session shows
     * as running right away, so the button cannot fire twice while the engine restarts. The engine
     * is restarted only for an `engine` error on a live engine (it may be wedged) and only when no
     * other session is running; a lost engine (`engine_lost`) is already gone, and the prompt
     * starts a fresh one.
     */
    suspend fun retry(sessionId: String, error: TurnError) {
        if (flowOf(sessionId).value.let { it.running || it.blocked || it.reviewOnly }) return
        // The user asked for a new attempt: it may be continued automatically once again.
        autoContinued.remove(sessionId)
        val started = System.currentTimeMillis()
        mutate(sessionId) { it.copy(running = true, startingEngine = true, runStartedAt = started) }
        val othersRunning = states.values.any { it.value.running && it.value.sessionId != sessionId }
        if (error.kind == "engine" && flowOf(sessionId).value.hostId == null && engine.state.value == EngineState.Ready && !othersRunning) {
            stopping = true
            try { engine.stop() } finally { stopping = false }
        }
        prompt(sessionId, error.retryText ?: context.getString(R.string.retry_continue_prompt), preparedAt = started)
    }

    /** No SDK idle event will arrive for a prompt that was cancelled before submission. */
    private suspend fun awaitPrompt(sessionId: String, started: Long): Boolean {
        val flow = flowOf(sessionId)
        if (flow.awaitRun(started)) return true
        val current = flow.value
        if (current.runStartedAt == started && current.blocked) finishHeld(sessionId)
        return false
    }

    /**
     * 继续 on a turn's end card (work remains: the model stopped with open todos, the continuation
     * cap, a budget, the output cap). Logs a [USER_CONTINUE] notice, so the continuation folds into
     * the ended turn (one task), then sends the app's continuation prompt, which tells the model not
     * to repeat what already took effect.
     */
    suspend fun continueTask(sessionId: String) {
        if (flowOf(sessionId).value.let { it.running || it.blocked || it.reviewOnly }) return
        autoContinued.remove(sessionId)
        appendLocal(sessionId, "app/notice", buildJsonObject { put("kind", USER_CONTINUE); put("text", context.getString(R.string.user_continue_notice)) })
        prompt(sessionId, CONTINUE_TASK, ruleIdOfSession(sessionId))
    }

    private suspend fun fail(sessionId: String, kind: String, message: String, code: String?, retryText: String?, runOutcome: String? = null) {
        if (stopping) return
        if (flowOf(sessionId).value.blocked) { finishHeld(sessionId); return }
        dao.setRunning(sessionId, false)
        if (ruleIdOfSession(sessionId) != null) {
            runCatching { rules.updateRunOutcome(sessionId, runOutcome ?: "failed: ${message.take(200)}") }
        }
        appendLocal(sessionId, "app/error", buildJsonObject {
            put("kind", kind); put("message", message)
            code?.let { put("code", it) }
            retryText?.let { put("retryText", it) }
        })
        mutate(sessionId) { it.idle() }
        val hostId = flowOf(sessionId).value.hostId
        if (!hasRunning(hostId)) engineOf(hostId).scheduleIdleShutdown()
    }

    private suspend fun appendLocal(sessionId: String, type: String, data: JsonObject) {
        flowOf(sessionId)
        if (type == "app/error") {
            // One prompt attempt reports one error: the prompt's own failure and the engine-loss
            // callback can both describe the same crash. A retry is a new attempt and shows again.
            val attempt = attempts[sessionId] ?: 0
            if (errorReported.put(sessionId, attempt) == attempt) return
        }
        val e = LoggedEvent(localSeq.decrementAndGet(), type, System.currentTimeMillis(), data)
        if (dao.get(sessionId) != null) dao.insertEvent(EventEntity(sessionId, e.seq, type, data.toString(), e.time))
        mutate(sessionId) { s -> if (s.events.any { it.seq == e.seq }) s else s.copy(events = s.events + e) }
    }

    /** Set while this store stops the engine itself; the resulting channel close is not a crash. */
    @Volatile private var stopping = false

    /** Stops every run (the SDK has no per-session cancel, so this stops the engine process). */
    suspend fun stop() = stopEngine()

    /** Stop in [sessionId]'s conversation: every run of its runtime (this phone's engine, or its computer's dsh, #51). */
    suspend fun stop(sessionId: String) {
        val hostId = flowOf(sessionId).value.hostId
        if (hostId == null) stopEngine() else stopRuntime(remotes.engine(hostId))
    }

    /**
     * Restarts the engine (Doctor, an API key change). Same as [stop] for the runs it kills: they
     * end as stopped, with their cards and queues cleared; the next prompt starts the new engine.
     * Every caller that kills the engine must come through here (or [stop]), never
     * EngineManager.stop() directly: a deliberate exit sends no `session.status` for the aborted turns.
     */
    suspend fun restartEngine() = stopEngine()

    private suspend fun stopEngine() = stopRuntime(engine)

    private suspend fun stopRuntime(target: SdkEngine) {
        val running = states.values.map { it.value }.filter { it.running && it.hostId == target.hostId }.map { it.sessionId }.toSet()
        if (stopping) return
        stopping = true
        try {
            cancelPending(target.hostId)
            running.forEach { id ->
                dao.setRunning(id, false)
                if (ruleIdOfSession(id) != null) runCatching { rules.updateRunOutcome(id, "stopped") }
                autoContinued.remove(id)
                appendLocal(id, "app/stopped", JsonObject(emptyMap()))
                changeWatch(id) { it.idle().copy(watch = RunWatch(write = it.watch.write?.copy(callId = null, batch = false))) }
            }
            target.stop()
        } finally { stopping = false }
    }

    /**
     * The engine generation ended: answer every pending card (their handler coroutines were
     * cancelled by the teardown already, see EngineCalls) and clear what any session still shows.
     */
    private suspend fun cancelPending(hostId: String?) {
        // Only the cards of that runtime's conversations (#51: another runtime's runs go on).
        val own = states.values.map { it.value }.filter { it.hostId == hostId }
        own.forEach(::cancelCards)
        own.filter { it.hasPendingRequest || it.waitingForUnlock }.forEach { s ->
            mutate(s.sessionId) { it.withoutAnyPending().copy(waitingForUnlock = false) }
        }
    }

    // ---- session management ----------------------------------------------------------------------

    suspend fun rename(sessionId: String, title: String) { dao.setTitle(sessionId, title); mutate(sessionId) { it.copy(title = title) } }
    suspend fun setPinned(sessionId: String, pinned: Boolean) = dao.setPinned(sessionId, pinned)
    suspend fun setArchived(sessionId: String, archived: Boolean) = dao.setArchived(sessionId, archived)
    /** 免打扰: no notification when its turns finish (cards that wait for the user still notify, see SessionNotices). */
    suspend fun setMuted(sessionId: String, muted: Boolean) {
        dao.setMuted(sessionId, muted)
        if (muted) Notifications.cancelSession(context, sessionId)
    }
    suspend fun setPreset(sessionId: String, preset: PermissionPreset) {
        // Preset changes are rare and user-initiated; the stack pins down any other caller.
        android.util.Log.i(TAG, "session $sessionId preset -> ${preset.id}", Throwable("setPreset caller"))
        if (dao.get(sessionId) != null) dao.setPreset(sessionId, preset.id)
        mutate(sessionId) { it.copy(preset = preset) }
        // A remote conversation's mode is applied here, in [approve] (#51).
        if (flowOf(sessionId).value.hostId == null) engine.sdkIfReady()?.let { sendPreset(it, sessionId, preset) }
    }

    private suspend fun sendPreset(sdk: JsonRpcPeer, sessionId: String, preset: PermissionPreset) {
        runCatching { sdk.request("android/session/permission", buildJsonObject { put("sessionId", sessionId); put("preset", preset.id) }) }
            .onFailure { android.util.Log.w(TAG, "android/session/permission failed", it) }
    }

    /**
     * Picks the session mode of a conversation that has not started yet (see [SessionLive.modeChangeable]);
     * also applies the mode's permission preset (the settings default when it has none). The user can
     * still change the permission afterwards. Returns false when the conversation is locked.
     */
    suspend fun setMode(sessionId: String, modeId: String): Boolean {
        val live = flowOf(sessionId).value
        if (!live.modeChangeable) return false
        val st = settings.current()
        val mode = st.mode(modeId)
        android.util.Log.i(TAG, "session $sessionId mode -> ${mode.id}")
        mutate(sessionId) { it.copy(modeId = mode.id.takeUnless { mode.isDefault }) }
        setPreset(sessionId, mode.presetOrNull ?: st.defaultPreset)
        return true
    }

    /**
     * Whether the conversation's mode offers device tools of [group] (CapabilityHub's backstop; the
     * engine already hides them). Rule steps without a session and unknown sessions are not limited.
     */
    suspend fun modeAllowsGroup(sessionId: String, group: io.github.mam15mon.dsh.core.model.ToolGroup): Boolean {
        if (sessionId.isEmpty()) return true
        if (!runAllowed(sessionId)) return false
        val modeId = flowOf(sessionId).value.modeId ?: return true
        return settings.current().mode(modeId).allowsGroup(group)
    }

    private suspend fun sendMode(sdk: JsonRpcPeer, sessionId: String, modeId: String?) {
        val mode = settings.current().mode(modeId)
        val payload = mode.payload(io.github.mam15mon.dsh.core.model.modeDisplayName(context, mode))
        val ruleId = ruleIdOfSession(sessionId)
        if (ruleId != null) {
            val spec = rules.get(ruleId)?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson) }.getOrNull() }
            // Install the exact tool scope before prompting, including for resumed runs and subagents.
            sdk.request("android/session/mode", buildJsonObject {
                put("sessionId", sessionId)
                put("mode", JsonObject(payload + ("allowedTools" to JsonArray(spec?.effectiveAllowedTools().orEmpty().map(::JsonPrimitive)))))
            })
            return
        }
        runCatching {
            sdk.request("android/session/mode", buildJsonObject {
                put("sessionId", sessionId)
                put("mode", payload)
            })
        }.onFailure { android.util.Log.w(TAG, "android/session/mode failed", it) }
    }

    /**
     * The model [sessionId] runs its next prompt on (#53): its own, or the default. A model of its own that
     * is no longer available (provider removed or disabled, model dropped, a plugin's route gone) is replaced
     * by the default, which the composer announced (ResolvedModel.fellBack). The engine's directory decides
     * about routes the app has no provider entry for, and says "unknown" (never "gone") until it answered.
     */
    private suspend fun runModel(sessionId: String): SessionModel {
        val st = settings.current()
        val r = SessionModels.resolve(flowOf(sessionId).value.model, st, engine.catalog(st))
        // A plugin may return on the next refresh. Keep the saved selection until the user changes it.
        if (r.fellBack) android.util.Log.i(TAG, "session $sessionId: using the default ${r.selection}")
        return r.selection
    }

    /**
     * The composer changed the conversation's model (#53). A new conversation keeps it until its row is
     * written; a running one gets it at once: the engine routes the turn's next model request with it.
     */
    suspend fun setWorkspace(sessionId: String, path: String?) {
        if (flowOf(sessionId).value.hostId != null) return
        val normalized = when {
            path == null -> null
            path.isEmpty() -> ""
            else -> path.trimEnd('/').ifEmpty { "/" }
        }
        android.util.Log.i(TAG, "session $sessionId workspace -> ${normalized ?: "<default>"}")
        _pendingWorkingDirectories.update { it - sessionId }
        if (dao.get(sessionId) != null) dao.setWorkspace(sessionId, normalized)
        mutate(sessionId) { it.copy(workspace = normalized) }
        val sdk = engine.sdkIfReady()
        if (sdk != null && resumedIn[sessionId] == engine.generation) {
            runCatching { applyWorkspace(sdk, sessionId) }.onFailure { android.util.Log.w(TAG, "workspace switch of $sessionId failed", it) }
        }
    }

    /**
     * The conversation's working directory (#76/#92, 工作目录): dsh's per-session directory
     * (`session/working-directory/set`), kept in both `sessions.workspace` and the session's log so
     * later turns, engine restarts and app restarts keep it; the agent's `working_directory` tool changes
     * the same one. A conversation the engine does not have yet gets it right before its first prompt.
     */
    suspend fun setWorkingDirectory(sessionId: String, path: String): Result<Unit> = runCatching {
        if (flowOf(sessionId).value.hostId != null) error("remote")
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        if (flowOf(sessionId).value.events.none { it.seq >= 0 }) {
            _pendingWorkingDirectories.update { it + (sessionId to normalized) }
            if (dao.get(sessionId) != null) dao.setWorkspace(sessionId, normalized)
            mutate(sessionId) { it.copy(workspace = normalized) }
            return@runCatching
        }
        val sdk = engine.sdk(engine.sessionRoute(runModel(sessionId)))
        engine.markSessionOpened()
        val gen = engine.generation
        if (resumedIn[sessionId] != gen) {
            check(resume(sdk, sessionId)) { "session/resume failed" }
            resumedIn[sessionId] = gen
        }
        sdk.request("session/working-directory/set", buildJsonObject { put("sessionId", sessionId); put("path", normalized) })
        _pendingWorkingDirectories.update { it - sessionId }
        if (dao.get(sessionId) != null) dao.setWorkspace(sessionId, normalized)
        mutate(sessionId) { it.copy(workspace = normalized) }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; android.util.Log.w(TAG, "working directory of $sessionId", it) }.map { }

    suspend fun setModel(sessionId: String, m: SessionModel) {
        android.util.Log.i(TAG, "session $sessionId model -> $m")
        if (dao.get(sessionId) != null) dao.setModel(sessionId, m.provider, m.model, m.effort)
        mutate(sessionId) { it.copy(model = m) }
        val live = flowOf(sessionId).value
        val sdk = engine.sdkIfReady()
        val st = settings.current()
        if (sdk != null && live.hostId == null && live.running && !live.startingEngine && resumedIn[sessionId] == engine.generation &&
            SessionModels.available(m, st, engine.catalog(st))) {
            runCatching { sendModel(sdk, sessionId, engine.sessionRoute(m)) }.onFailure { android.util.Log.w(TAG, "model switch of running $sessionId refused", it) }
        }
    }

    /**
     * The conversation's model route (`android/session/model`, ENGINE-CONTRACT §2), before each prompt and
     * when it changes during a run. A refused route fails the prompt ([SessionModelRefused]); an engine
     * without the method keeps the default route.
     */
    private suspend fun sendModel(sdk: JsonRpcPeer, sessionId: String, route: io.github.mam15mon.dsh.core.engine.EngineRoute) {
        try {
            sdk.request("android/session/model", buildJsonObject {
                put("sessionId", sessionId)
                put("provider", route.provider)
                put("model", route.model)
                if (route.effort.isNotEmpty()) put("reasoningEffort", route.effort)
            })
        } catch (e: JsonRpcException) {
            if (e.message?.contains("unknown DeepSeek Harness SDK runtime method") == true) {
                android.util.Log.w(TAG, "android/session/model unsupported by this engine: ${e.message}")
                return
            }
            val label = settings.current().providers.firstOrNull { it.id == route.provider }?.name?.let { "$it / ${route.model}" } ?: route.model
            throw SessionModelRefused(label, e.message ?: "", e)
        }
    }

    suspend fun delete(sessionId: String) {
        dao.children(sessionId).forEach { dao.delete(it.id); dao.deleteEvents(it.id) }
        dao.delete(sessionId); dao.deleteEvents(sessionId); states.remove(sessionId)
        watchLocks.remove(sessionId)
        ShotStore.deleteSession(context, sessionId)
        _status.update { it - sessionId }
        // The engine keeps the session's log: its id must not come back as a new conversation (#57).
        deletedIds += sessionId
        resumedIn.remove(sessionId); logSeqs.forget(sessionId)
        PanelSession.forget(context, sessionId)
        _deleted.emit(sessionId)
    }

    /** A remote host entry was deleted (#51): its conversations go from this phone (the computer keeps its own logs). */
    suspend fun deleteHostConversations(hostId: String) {
        dao.idsOfHost(hostId).forEach { id -> if (dao.get(id)?.parentId == null) delete(id) }
    }

    // ---- edit / retry / fork (#2) ----------------------------------------------------------------

    /** Conversations a fork is being made from (one at a time each: a second tap does nothing). */
    private val forking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 编辑 / 重试 (#2): a new conversation that is [sessionId] up to the turn [messageId] opened (dsh's fork,
     * see [ForkKind]), which then sends [text] as its next message, with [kept] (the original message's
     * attachments, by their dsh reference) and [images] (newly attached). [show] gets the conversation
     * to show: the new one at once, the source again when the fork fails (said in a toast; an edited
     * text goes back into the source's composer). Refused while the source runs.
     */
    suspend fun resend(sessionId: String, messageId: String, kind: ForkKind, text: String, images: List<Pair<String, String>>,
                       kept: List<JsonObject>, show: (String) -> Unit): Boolean {
        val child = branch(sessionId, messageId, kind, show)
        if (child == null) {
            if (kind == ForkKind.Edit && text.isNotBlank()) mutate(sessionId) { it.copy(restoredDraft = listOfNotNull(it.restoredDraft, text).joinToString("\n\n")) }
            return false
        }
        prompt(child, text, images = images, attachments = kept)
        return true
    }

    /** 从这里分叉 (#2): a new conversation with [sessionId]'s log up to the end of a turn (before [nextMessageId]; null: all of it). */
    suspend fun fork(sessionId: String, nextMessageId: String?, show: (String) -> Unit): Boolean {
        val child = branch(sessionId, nextMessageId, ForkKind.Fork, show) ?: return false
        mutate(child) { it.idle() }
        if (!hasRunning()) engine.scheduleIdleShutdown()
        return true
    }

    /**
     * Makes the fork: the new conversation's row and its copy of the source's log before the cut ([Forks.cut]),
     * shown at once as waiting for the engine, then the engine's own fork of the session (`android/session/fork`,
     * ENGINE-CONTRACT §2). The source is resumed first when an earlier engine process had it open (dsh migrates
     * and repairs a stored log on resume). The engine's closers of a turn cut in the middle are logged after
     * the copy. Returns the new id, or null (the new conversation is discarded).
     */
    private suspend fun branch(sessionId: String, beforeMessageId: String?, kind: ForkKind, show: (String) -> Unit): String? {
        val source = flowOf(sessionId).value
        if (source.running) { toast(context.getString(R.string.fork_busy)); return null }
        if (source.blocked || source.reviewOnly) { toast(context.getString(R.string.watch_review_hint)); return null }
        val row = dao.get(sessionId)
        if (row?.hostId != null) { toast(context.getString(R.string.remote_fork_unsupported)); return null }
        val cut = Forks.cut(source.events, beforeMessageId)
        if (row == null || cut == null) { toast(context.getString(R.string.fork_failed, "message not found")); return null }
        if (!forking.add(sessionId)) return null
        val child = newSessionId()
        try {
            val now = System.currentTimeMillis()
            val copied = source.events.subList(0, cut).toList()
            dao.upsert(row.copy(id = child, title = if (kind == ForkKind.Fork) context.getString(R.string.fork_title, row.title) else row.title,
                createdAt = now, updatedAt = now, ruleId = null, running = false, parentId = null, archived = false, unread = false,
                pinned = row.pinned && kind.replacesSource, forkOf = sessionId, forkKind = kind.id))
            dao.insertEvents(copied.map { EventEntity(child, it.seq, it.type, it.data.toString(), it.time) })
            withContext(Dispatchers.IO) { ShotStore.copySession(context, sessionId, child) }
            ownedRoots += child
            mutate(child) { it.copy(running = true, startingEngine = true, runStartedAt = now) }
            show(child)
            val closers = try {
                engineFork(sessionId, child, beforeMessageId, inherits = copied.any { it.seq >= 0 })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "fork of $sessionId failed", e)
                discard(child)
                show(sessionId)
                toast(context.getString(R.string.fork_failed, (e as? NoCredentialsException)?.let { context.getString(R.string.err_no_key) } ?: e.message ?: e.javaClass.simpleName))
                return null
            }
            var seq = (copied.maxOfOrNull { it.seq } ?: -1L).coerceAtLeast(-1L)
            closers.forEach { c ->
                val type = c.s("type") ?: return@forEach
                if (type in UNLOGGED) return@forEach
                val e = LoggedEvent(++seq, type, c.l("time") ?: now, c.o("data") ?: JsonObject(emptyMap()))
                dao.insertEvent(EventEntity(child, e.seq, e.type, e.data.toString(), e.time))
                mutate(child) { s -> s.copy(events = s.events + e) }
            }
            android.util.Log.i(TAG, "session $sessionId forked (${kind.id}) into $child: ${copied.size} events, ${closers.size} closers")
            return child
        } finally {
            forking.remove(sessionId)
        }
    }

    /** The engine side of [branch]; nothing to do when the kept part never reached the engine. Returns the closers. */
    private suspend fun engineFork(sessionId: String, child: String, beforeMessageId: String?, inherits: Boolean): List<JsonObject> {
        if (!inherits) return emptyList()
        engine.cancelIdleShutdown()
        val sdk = engine.sdk(engine.sessionRoute(runModel(sessionId)))
        engine.markSessionOpened()
        val gen = engine.generation
        if (resumedIn[sessionId] != gen && resume(sdk, sessionId)) resumedIn[sessionId] = gen
        val result = sdk.request("android/session/fork", buildJsonObject {
            put("sessionId", sessionId)
            put("childSessionId", child)
            beforeMessageId?.let { put("beforeMessageId", it) }
        }) as? JsonObject
        return result?.a("closers")?.mapNotNull { it as? JsonObject }.orEmpty()
    }

    /** A fork that failed: its conversation goes away without a trace (never shown in the list). */
    private suspend fun discard(child: String) {
        deletedIds += child
        dao.delete(child); dao.deleteEvents(child)
        ShotStore.deleteSession(context, child)
        states.remove(child); ownedRoots -= child
        _status.update { it - child }
    }

    private suspend fun toast(text: String) = withContext(Dispatchers.Main) {
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
    }

    // ---- SDK callbacks ---------------------------------------------------------------------------

    /** Maps a dsh event seq to its log seq (see [LogSeqs]); the log's newest seq is read only when a generation starts. */
    private suspend fun logSeq(sessionId: String, gen: Int, seq: Long): Long =
        logSeqs.mapped(sessionId, gen, seq) ?: logSeqs.start(sessionId, gen, seq, flowOf(sessionId).value.events.maxOfOrNull { it.seq } ?: -1L).also { mapped ->
            if (mapped != seq) android.util.Log.i(TAG, "session $sessionId gen $gen: engine seq $seq was already logged; logging from $mapped")
        }

    /** A notification of [source]'s generation [gen] (the embedded engine, or a computer's dsh, #51). */
    suspend fun onNotification(method: String, params: JsonObject, gen: Int, source: SdkEngine = engine) {
        if (method.startsWith("android.ext.")) {
            // Boot notifications can arrive before initialize publishes the new generation.
            if (method == io.github.mam15mon.dsh.core.extensions.ExtMethods.N_COMMANDS && (!source.androidExtensions || gen < engine.generation || gen == engine.generation && gen <= engine.retiredGeneration)) return
            extensions.get().onNotification(method, params)
            return
        }
        if (method == "subagent.started") {
            val parent = params.s("parentSessionId") ?: return
            val child = params.s("childSessionId") ?: return
            if (dao.get(child) == null) {
                val now = System.currentTimeMillis()
                dao.upsert(SessionEntity(child, "", now, now, ruleIdOfSession(parent), parentId = parent, hostId = source.hostId))
            }
            return
        }
        if (method == "user-question.cancelled") {
            val id = params.s("sessionId") ?: return
            val request = params.s("requestId") ?: return
            if (gen > source.retiredGeneration) cancelQuestion(questionKey(rootOf(id), request))
            return
        }
        val sessionId = params.s("sessionId") ?: return
        when (method) {
            "session.event" -> {
                val event = params.o("event") ?: return
                val type = event.s("type") ?: return
                val engineSeq = event.l("seq") ?: return
                val seq = logSeq(sessionId, gen, engineSeq)
                val time = event.l("time") ?: System.currentTimeMillis()
                if (type in UNLOGGED) return
                // A replace names engine seqs: kept in log seqs, like the events it covers (LogSeqs).
                val op = event["surfaceOp"].let { o -> if (o is JsonObject) Surface.mapped(o, flowOf(sessionId).value.events) else o }
                val data = slim(type, event.o("data") ?: JsonObject(emptyMap())).let { raw ->
                    val d = if (seq == engineSeq) raw else JsonObject(raw + (Surface.ENGINE_SEQ to JsonPrimitive(engineSeq)))
                    // Keep a non-append surfaceOp (the pruner's `replace` of an old tool result): it is not a new result.
                    if (op == null || (op is JsonPrimitive && op.contentOrNull == "append")) d else JsonObject(d + (SURFACE_OP_KEY to op))
                }
                if (dao.get(sessionId) != null) dao.insertEvent(EventEntity(sessionId, seq, type, data.toString(), time))
                else if (source.androidExtensions) noteBackgroundSession(sessionId)
                val logged = LoggedEvent(seq, type, time, data)
                mutate(sessionId) { s ->
                    if (s.events.any { it.seq == seq }) s else {
                        val next = s.copy(events = s.events + logged)
                        if (type == "command/run" && (!source.androidExtensions || gen <= source.retiredGeneration)) next else next.withLogged(logged)
                    }
                }
                if (type == "command/run" && source.androidExtensions && gen == engine.generation) {
                    val name = data.s("name")
                    val id = data.s("commandId")
                    if (name != null && id != null) pluginQueries.started(sessionId, name, id)
                }
                if (source.androidExtensions && type == "tool/result" && gen > source.retiredGeneration) {
                    logged.screenReceipt(flowOf(sessionId).value.events)?.let { receipt ->
                        val progress = receipt.progress
                        if (progress?.stop != null) holdBatch(sessionId, progress)
                        else changeWatch(rootOf(sessionId)) { s -> s.copy(watch = receipt.update(s.watch)) }
                    }
                }
                if (type == "session/title") data.s("title")?.let { rename(sessionId, it) }
                if (type == "assistant/message" || type == "assistant/attempt") recordUsage(data)
            }
            "session.status" -> {
                if (stopping) return
                // A torn-down generation's status (its tail drained after the loss) is not this run's.
                if (gen <= source.retiredGeneration) return
                val running = params.s("status") == "running"
                // A repeated idle while the session waits for the network must not end (or re-arm) the wait.
                if (!running && flowOf(sessionId).value.waitingForNetwork) return
                if (!running && flowOf(sessionId).value.let { it.blocked || it.watch.write != null }) {
                    finishHeld(sessionId)
                    return
                }
                dao.setRunning(sessionId, running)
                mutate(sessionId) { it.copy(running = running, startingEngine = false, runStartedAt = if (running) (it.runStartedAt ?: System.currentTimeMillis()) else null) }
                if (!running) onTurnFinished(sessionId)
            }
        }
    }

    @Volatile private var backgroundSeen = false

    /** A plugin's background session ran ([SessionVisibility]): 设置 → 扩展 may suggest 引擎常驻 (#52). Stored once. */
    private suspend fun noteBackgroundSession(sessionId: String) {
        if (backgroundSeen || ruleIdOfSession(sessionId) != null) return
        backgroundSeen = true
        if (!settings.current().pluginBackgroundSeen) runCatching { settings.setPluginBackgroundSeen() }
    }

    /**
     * Drops the bulky model stream from assistant events, keeping its first-token time and (for a
     * failed `assistant/attempt`, whose usage exists only in the stream) its last usage report.
     */
    private fun slim(type: String, data: JsonObject): JsonObject {
        if (type != "assistant/message" && type != "assistant/attempt") return data
        val stream = data["stream"] as? JsonArray ?: return data
        val first = stream.mapNotNull { (it as? JsonObject)?.l("time0") }.minOrNull()
        val usage = if (data["usage"] != null) null else stream.mapNotNull { r ->
            (r as? JsonObject)?.o("chunk")?.takeIf { it.s("type") == "usage" }?.o("usage")
        }.lastOrNull()
        return JsonObject(data.filterKeys { it != "stream" } +
            (if (first != null) mapOf("firstTokenTime" to JsonPrimitive(first)) else emptyMap()) +
            (if (usage != null) mapOf("usage" to usage) else emptyMap()))
    }

    suspend fun onServerRequest(method: String, params: JsonObject): JsonElement = when (method) {
        "approval/request" -> buildJsonObject { put("outcome", approve(params)) }
        "user-question/ask" -> ask(params)
        else -> throw JsonRpcException(-32601, "unsupported $method")
    }

    private suspend fun approve(p: JsonObject): String {
        // Subagent requests carry the child session plus rootSessionId; approvals belong to the root conversation.
        val sessionId = p.s("rootSessionId") ?: rootOf(p.s("sessionId") ?: return "rejected")
        if (!mayProceed(sessionId)) return "cancelled"
        val tool = p.s("toolName") ?: return "rejected"
        val flow = flowOf(sessionId)
        val live = flow.value
        val write = live.hostId == null && (tool in ScreenProgress.actions || tool in ScreenProgress.batches && tool != "screen_wait_until")
        val id = p.s("callId")
        if (write && !live.watch.permitsWrite(id)) return "rejected"
        val outcome = decideApproval(sessionId, tool, p)
        if (outcome != "allowed-once" || !write) return outcome
        // Reserve before replying, including Full and unattended grants. A batch owns its substeps.
        val check = WriteCheck(id, batch = tool in ScreenProgress.batches)
        changeWatch(sessionId) { s ->
            if (s.blocked || s.runStartedAt != live.runStartedAt || s.watch.write != null) s
            else s.copy(watch = s.watch.copy(write = check))
        }
        val current = flow.value
        val reserved = current.watch.write === check || current.watch.write?.batch == true && current.watch.permitsWrite(id)
        return if (reserved && !current.blocked && current.runStartedAt == live.runStartedAt) outcome else "cancelled"
    }

    private suspend fun decideApproval(sessionId: String, tool: String, p: JsonObject): String {
        val ruleId = ruleIdOfSession(sessionId)
        if (ruleId != null) {
            // Unattended: never prompt; allow only what the rule's owner approved.
            val spec = rules.get(ruleId)?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson) }.getOrNull() }
            return if (spec != null && tool in spec.effectiveAllowedTools()) "allowed-once" else "rejected"
        }
        val live = flowOf(sessionId).value
        if (tool == "rule_create" || tool == "rule_update") {
            // RuleTools requests confirmation over the exact validated specification before writing it.
            return if (live.preset == PermissionPreset.ReadOnly) "rejected" else "allowed-once"
        }
        val risk = capabilities.descriptor(tool)?.risk ?: Risk.write
        android.util.Log.i(TAG, "approval $tool (risk $risk) for $sessionId (from ${p.s("sessionId")}), preset ${live.preset.id}")
        when (live.preset) {
            PermissionPreset.ReadOnly -> return "rejected"
            // Reading an automation's full configuration also requires explicit approval.
            PermissionPreset.Full -> if (tool !in OUTWARD_TOOLS && tool != "rule_get") return "allowed-once"
            // Reading the phone's own data (location, notifications, …) never asks.
            PermissionPreset.Ask -> if (risk == Risk.sensitive || risk == Risk.read) return "allowed-once"
        }
        if (sessionGrants[sessionId]?.contains(tool) == true && risk != Risk.dangerous) return "allowed-once"
        val key = UUID.randomUUID().toString()
        val callId = p.s("callId")
        val args = callArguments(sessionId, p.s("sessionId"), callId)
        val deferred = CompletableDeferred<ApprovalOutcome>()
        approvals[key] = deferred
        val outcome = awaitCard(sessionId, PendingApproval(key, sessionId, tool, callId, p.s("reason"), args, risk, risk != Risk.dangerous), key, approvals, deferred, ApprovalOutcome.Reject)
        android.util.Log.i(TAG, "approval $tool answered $outcome; preset now ${flowOf(sessionId).value.preset.id}")
        return when (outcome) {
            ApprovalOutcome.AllowOnce -> "allowed-once"
            ApprovalOutcome.AllowSession -> { sessionGrants.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }.add(tool); "allowed-once" }
            ApprovalOutcome.Reject -> "rejected"
        }
    }

    suspend fun confirmAutomation(sessionId: String, callId: String, tool: String, spec: RuleSpec): Boolean {
        if (sessionId.isBlank()) return false
        val owner = rootOf(sessionId)
        if (!mayProceed(owner) || flowOf(owner).value.preset == PermissionPreset.ReadOnly) return false
        val key = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<ApprovalOutcome>()
        approvals[key] = deferred
        val card = PendingApproval(key, owner, tool, callId, null, null, Risk.write, false, automation = spec)
        return awaitCard(owner, card, key, approvals, deferred, ApprovalOutcome.Reject) == ApprovalOutcome.AllowOnce
    }

    // Serialize checkpoint changes only within a conversation. No lock is held while waiting for a decision.

    private suspend fun changeWatch(owner: String, change: (SessionLive) -> SessionLive) = withContext(NonCancellable) {
        watchLocks.getOrPut(owner) { Mutex() }.withLock {
            val flow = flowOf(owner)
            val before = flow.value.watch
            mutate(owner, change)
            val after = flow.value.watch
            if (after != before) appendLocal(owner, RunWatch.EVENT, after.checkpoint())
        }
    }

    /** A new local call must be rejected immediately while held. No implicit replay on resume. */
    suspend fun runAllowed(sessionId: String): Boolean {
        val owner = rootOf(sessionId)
        return owner !in deletedIds && flowOf(owner).value.localRunAllowed
    }

    /** The device bridge awaits this checkpoint before returning a failed batch to the engine. */
    suspend fun blockBatch(sessionId: String, result: String) {
        ScreenProgress.parse("screen_batch", result, error = true)?.let { holdBatch(sessionId, it) }
    }

    private suspend fun holdBatch(sessionId: String, failure: ScreenProgress) {
        val owner = rootOf(sessionId)
        if (owner in deletedIds) return
        changeWatch(owner) { it.blockedByBatch(failure) }
        val live = flowOf(owner).value
        if (live.watch.hold == RunHold.Batch) cancelCards(live)
    }

    /** A paused call waits in its original coroutine. A lost callback must never be replayed. */
    private suspend fun mayProceed(owner: String): Boolean =
        flowOf(owner).awaitRun()

    fun pauseRun(owner: String) = scope.launch {
        changeWatch(owner) { s ->
            if (s.hostId != null || s.blocked || (!s.running && !s.hasPendingRequest)) s
            else s.copy(watch = s.watch.copy(hold = RunHold.Manual, blockedOn = s.waiting?.kind))
        }
    }

    fun resumeRun(owner: String) = scope.launch {
        changeWatch(owner) { s ->
            if (s.watch.hold?.resumable == true && (s.running || s.hasPendingRequest))
                s.copy(watch = s.watch.resumed(SystemClock.elapsedRealtime()))
            else s
        }
    }

    /** Acknowledge an expired request in history. Never prompt, grant or submit anything here. */
    fun reviewRun(owner: String) = scope.launch {
        changeWatch(owner) { s -> if (s.running || s.hasPendingRequest) s else s.copy(watch = RunWatch(write = s.watch.write)) }
    }

    /** The SDK has no per-session abort. Reject further work while this turn drains. */
    fun cancelRun(owner: String) = scope.launch {
        val flow = flowOf(owner)
        if (flow.value.hostId != null) return@launch
        changeWatch(owner) { s ->
            when {
                s.waitingForNetwork -> s.idle().copy(watch = RunWatch())
                s.running || s.hasPendingRequest -> s.copy(watch = s.watch.copy(hold = RunHold.Cancelling))
                else -> s.copy(watch = RunWatch())
            }
        }
        val live = flow.value
        if (live.watch.hold == RunHold.Cancelling) {
            autoContinued.remove(owner)
            capabilities.cancelSession(owner)
            cancelCards(live)
            if (!live.running || live.reconnecting) finishHeld(owner)
        } else if (!live.running) {
            dao.setRunning(owner, false)
            appendLocal(owner, "app/stopped", JsonObject(emptyMap()))
        }
    }

    private suspend fun finishHeld(owner: String) {
        val live = flowOf(owner).value
        val cancelled = live.watch.hold == RunHold.Cancelling
        cancelCards(live)
        dao.setRunning(owner, false)
        autoContinued.remove(owner)
        changeWatch(owner) { s ->
            val watch = when {
                cancelled -> RunWatch()
                s.watch.hold?.resumable == true -> RunWatch(hold = RunHold.Expired, blockedOn = s.watch.blockedOn)
                else -> s.watch.copy(waits = emptyMap())
            }.copy(write = s.watch.write?.copy(callId = null, batch = false))
            s.idle().withoutAnyPending().copy(watch = watch)
        }
        if (cancelled) appendLocal(owner, "app/stopped", JsonObject(emptyMap()))
        ruleIdOfSession(owner)?.let { rule ->
            rules.updateRunOutcome(owner, when {
                cancelled -> "stopped"
                live.watch.write != null -> "failed: unverified"
                else -> "failed: paused"
            })
            agentStepCache.finish(owner, false, rule, false)
        }
        if (!hasRunning(live.hostId)) engineOf(live.hostId).scheduleIdleShutdown()
    }

    private fun cancelCards(s: SessionLive) {
        s.approvals.forEach { approvals[it.requestKey]?.complete(ApprovalOutcome.Reject) }
        s.questions.forEach { questions[it.requestKey]?.completeExceptionally(JsonRpcException(-32000, "cancelled")) }
        s.permissions.forEach { permissions[it.requestKey]?.complete(false) }
        s.takeovers.forEach { takeovers[it.requestKey]?.complete(TakeoverAnswer.Abort) }
    }

    private suspend fun monitorCard(owner: String, key: String, slot: Int, headline: Int) {
        val flow = flowOf(owner)
        flow.map { it.watch.waits[key]?.takeUnless { _ -> it.blocked } }.distinctUntilChanged().collectLatest { wait ->
            wait ?: return@collectLatest
            while (true) {
                delay(wait.nextTick(SystemClock.elapsedRealtime()))
                val now = SystemClock.elapsedRealtime()
                if (wait.elapsed(now) >= UserWait.TIMEOUT) {
                    changeWatch(owner) { s -> s.copy(watch = s.watch.paused(key, wait.since, now)) }
                    return@collectLatest
                }
                notifyCard(owner, key, slot, headline)
            }
        }
    }

    private suspend fun notifyCard(owner: String, key: String, slot: Int, headline: Int) {
        val row = dao.get(owner)
        watchLocks.getOrPut(owner) { Mutex() }.withLock {
            val s = flowOf(owner).value
            if (s.blocked || key !in s.watch.waits) return
            if (SessionNotices.waiting(context, owner, row, s.title, context.getString(headline), null, slot))
                announced[owner to slot] = key
        }
    }

    private suspend fun <T> awaitCard(owner: String, card: Any, key: String, registry: MutableMap<String, CompletableDeferred<T>>,
                                      deferred: CompletableDeferred<T>, cancelled: T): T {
        val (kind, headline) = when (card) {
            is PendingApproval -> WaitKind.Approval to R.string.notif_approval_title
            is PendingQuestion -> WaitKind.Question to R.string.notif_question_title
            is PendingPermission -> WaitKind.Permission to R.string.perm_card_strip
            is PendingTakeover -> WaitKind.Takeover to R.string.takeover_title
            else -> error("unknown card")
        }
        val slot = if (card is PendingTakeover) Notifications.ID_SESSION_TAKEOVER else Notifications.ID_SESSION
        var answered = false
        try {
            changeWatch(owner) { s ->
                if (s.blocked && s.watch.hold?.resumable != true) s else {
                    val wait = UserWait(kind, SystemClock.elapsedRealtime())
                    s.withPending(card).copy(watch = s.watch.copy(waits = s.watch.waits + (key to wait)))
                }
            }
            if (key !in flowOf(owner).value.watch.waits) return cancelled
            val timer = scope.launch { monitorCard(owner, key, slot, headline) }
            try {
                if (card is PendingTakeover || !AppVisibility.isForeground) notifyCard(owner, key, slot, headline)
                val answer = deferred.await()
                // A permission result may arrive from Android while the session is paused.
                // Android can deliver a result before the timer wakes from deep sleep.
                val flow = flowOf(owner)
                flow.value.watch.waits[key]?.let { wait ->
                    val now = SystemClock.elapsedRealtime()
                    if (wait.elapsed(now) >= UserWait.TIMEOUT)
                        changeWatch(owner) { s -> s.copy(watch = s.watch.paused(key, wait.since, now)) }
                }
                val proceed = flow.awaitRun() && key in flow.value.watch.waits
                answered = true
                return if (proceed) answer else cancelled
            } finally {
                timer.cancel()
            }
        } finally {
            registry.remove(key, deferred)
            changeWatch(owner) { s ->
                val w = s.watch
                val expired = !answered && key in w.waits && !stopping && (w.hold == null || w.hold.resumable) &&
                    !(card is PendingPermission && card.what == io.github.mam15mon.dsh.core.platform.SHIZUKU_WHAT && !s.blocked)
                val next = if (expired) w.copy(hold = RunHold.Expired, blockedOn = kind) else w
                s.withoutPending(key).copy(watch = next.copy(waits = w.waits - key))
            }
            withContext(NonCancellable) {
                watchLocks.getOrPut(owner) { Mutex() }.withLock {
                    if (announced.remove(owner to slot, key)) runCatching { Notifications.cancelSession(context, owner, slot) }
                    val live = flowOf(owner).value
                    if (live.watch.hold == RunHold.Expired) cancelCards(live)
                }
            }
        }
    }

    private suspend fun callArguments(root: String, own: String?, callId: String?): String? {
        callId ?: return null
        for (id in listOfNotNull(own, root).distinct()) {
            flowOf(id).value.events.lastOrNull { it.type == "tool/call" && it.data.s("callId") == callId }?.let { return it.data.s("arguments") }
        }
        return null
    }

    fun answerApproval(requestKey: String, outcome: ApprovalOutcome) { approvals[requestKey]?.complete(outcome) }

    private suspend fun ask(p: JsonObject): JsonElement {
        val sessionId = p.s("sessionId") ?: throw JsonRpcException(-32602, "no session")
        // A subagent's own id has no rule prefix; the conversation it belongs to (its root) decides.
        val owner = rootOf(sessionId)
        if (ruleIdOfSession(owner) != null) throw JsonRpcException(-32000, "PROVIDER_ERROR: unattended session cannot ask the user")
        val key = questionKey(owner, p.s("requestId") ?: UUID.randomUUID().toString())
        val qs = p.a("questions")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            PendingQuestion.Question(
                id = o.s("id") ?: return@mapNotNull null,
                header = o.s("header"),
                text = o.s("question") ?: o.s("text") ?: "",
                detail = o.s("detail"),
                options = o.a("options")?.mapNotNull { opt ->
                    when (opt) {
                        is JsonObject -> opt.s("label")?.let { PendingQuestion.Option(it, opt.s("description")) }
                        is JsonPrimitive -> PendingQuestion.Option(opt.content, null)
                        else -> null
                    }
                } ?: emptyList(),
                multi = o.b("multiSelect") == true,
            )
        } ?: emptyList()
        val deferred = CompletableDeferred<JsonElement>()
        questions[key] = deferred
        return awaitCard(owner, PendingQuestion(key, owner, qs), key, questions, deferred, buildJsonObject { put("cancelled", true) })
    }

    private fun questionKey(owner: String, request: String) = "$owner/$request"

    private suspend fun rootOf(sessionId: String): String {
        // A child can reach the bridge before subagent.started is persisted.
        var id = sessionId.substringBefore('/')
        repeat(8) { id = dao.get(id)?.parentId ?: return id }
        return id
    }

    /** Called when the runtime cancels a pending question (`user-question.cancelled`). */
    fun cancelQuestion(requestKey: String) { questions[requestKey]?.completeExceptionally(JsonRpcException(-32000, "cancelled")) }

    /** answers: questionId -> selected labels plus an optional custom text. */
    fun answerQuestion(requestKey: String, answers: Map<String, Pair<List<String>, String?>>) {
        questions[requestKey]?.complete(buildJsonObject {
            putJsonArray("answers") {
                answers.forEach { (id, a) -> addJsonObject {
                    put("id", id)
                    put("selected", buildJsonArray { a.first.forEach { add(it) } })
                    a.second?.takeIf { it.isNotBlank() }?.let { put("custom", it) }
                } }
            }
        })
    }

    /**
     * A device tool needs an Android permission that is not granted. Shows the permission card in
     * the composer slot and suspends until the user grants (true, the call is retried) or declines.
     */
    suspend fun requestPermission(sessionId: String, toolName: String, what: String): Boolean {
        val owner = rootOf(sessionId)
        val key = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        permissions[key] = deferred
        return awaitCard(owner, PendingPermission(key, owner, toolName, permissionIdFor(what), what), key, permissions, deferred, false)
    }

    fun answerPermission(requestKey: String, granted: Boolean) { permissions[requestKey]?.complete(granted) }

    /**
     * A step only the user can do (hand_to_user, a protected page): the 我来处理 / 跳过 card. On 我来处理
     * [handOver] puts the app on the user's screen (false: it already is there) and the card turns into
     * 处理好了 / 我自己做完了 / 不做了. Returns the final answer; [TakeoverAnswer.Abort] also when the
     * request is cancelled with its engine generation.
     */
    suspend fun requestTakeover(sessionId: String, toolName: String, reason: String, kind: String, handOver: suspend () -> Boolean): TakeoverAnswer {
        val owner = rootOf(sessionId)
        val key = UUID.randomUUID().toString()
        val card = PendingTakeover(key, owner, toolName, reason, kind)
        suspend fun awaitStage(stage: PendingTakeover): TakeoverAnswer {
            val deferred = CompletableDeferred<TakeoverAnswer>()
            takeovers[stage.requestKey] = deferred
            return awaitCard(owner, stage, stage.requestKey, takeovers, deferred, TakeoverAnswer.Abort)
        }
        val first = awaitStage(card)
        if (first != TakeoverAnswer.Start) return first
        if (!mayProceed(owner)) return TakeoverAnswer.Abort
        val moved = handOver()
        // A late tap on the first stage must not answer the confirmation stage.
        return awaitStage(card.copy(requestKey = UUID.randomUUID().toString(), stage = PendingTakeover.Stage.HandedOver, moved = moved))
    }

    fun answerTakeover(requestKey: String, answer: TakeoverAnswer) { takeovers[requestKey]?.complete(answer) }

    /**
     * A card of [sessionId]'s conversation waits for the user: its notification in slot [id] (SessionNotices:
     * only for the user's own sessions, muted or not). Also the unlock wait of a device call (CapabilityHub).
     */
    suspend fun announceWaiting(sessionId: String, headline: String, detail: String?, id: Int = Notifications.ID_SESSION) {
        val owner = rootOf(sessionId)
        SessionNotices.waiting(context, owner, dao.get(owner), flowOf(owner).value.title, headline, detail, id)
    }

    /** The wait announced in slot [id] is over. */
    suspend fun clearWaiting(sessionId: String, id: Int) = Notifications.cancelSession(context, rootOf(sessionId), id)

    /** Engine refused a step because a token/cost budget is exhausted. */
    suspend fun onBudgetExceeded(p: JsonObject) {
        val sessionId = p.s("sessionId") ?: return
        appendLocal(rootOf(sessionId), "app/notice", buildJsonObject {
            put("text", context.getString(R.string.budget_exceeded, p.s("kind") ?: "", p.s("used") ?: "", p.s("limit") ?: ""))
        })
    }

    /** A device call of [sessionId] waits for the phone to be unlocked. Ignored for a session that is no longer running. */
    suspend fun setWaitingForUnlock(sessionId: String, waiting: Boolean) = withContext(NonCancellable) {
        mutate(rootOf(sessionId)) { if (waiting && !it.running) it else it.copy(waitingForUnlock = waiting) }
    }

    private suspend fun onTurnFinished(sessionId: String) {
        if (waitForNetwork(sessionId)) return
        val live = flowOf(sessionId).value
        if (live.queue.isNotEmpty()) {
            val next = live.queue.first()
            mutate(sessionId) { it.copy(queue = it.queue.drop(1)) }
            scope.launch { prompt(sessionId, next.text) }
            return
        }
        if (!hasRunning(live.hostId)) engineOf(live.hostId).scheduleIdleShutdown()
        val finishedRuleId = ruleIdOfSession(sessionId)
        if (finishedRuleId != null) {
            val terminal = live.events.lastOrNull {
                it.type == "turn/start" || it.type == "turn/end" || it.type == "app/stopped" || it.type == "app/error"
            }
            val finalOutcome = when (terminal?.type) {
                "turn/end" -> {
                    val reason = terminal.data.o("reason")
                    when (reason?.s("kind")) {
                        "error" -> "failed: ${(reason.o("error")?.s("message") ?: reason.o("error")?.s("code") ?: "error").take(200)}"
                        "cancelled" -> "stopped"
                        else -> "ok"
                    }
                }
                "app/stopped" -> "stopped"
                "app/error" -> "failed: ${(terminal.data.s("message") ?: "error").take(200)}"
                else -> "ok"
            }
            runCatching { rules.updateRunOutcome(sessionId, finalOutcome) }
            val ruleSpec = rules.get(finishedRuleId)?.let { runCatching { RpcJson.decodeFromString(RuleSpec.serializer(), it.specJson) }.getOrNull() }
            agentStepCache.finish(sessionId, finalOutcome == "ok", finishedRuleId, ruleSpec?.replaySteps == true)
        }
        // Only the user's own conversations (#43): a plugin's background session has no row, a subagent has a parent.
        val row = dao.get(sessionId) ?: return
        if (!SessionVisibility.userFacing(sessionId, row)) return
        if (!isViewed(sessionId) || !AppVisibility.isForeground) dao.setUnread(sessionId, true)
        if (!AppVisibility.isForeground) {
            val last = Projector.conversation(live.events, running = false).lastModelTurn
            SessionNotices.turnFinished(context, sessionId, row, live.title, last)
        }
    }

    /**
     * The turn just ended failed with a network-type model error ([NETWORK_CODES], already retried
     * for ~25 s by dsh's llm-retry) while the phone has no validated internet, e.g. the agent itself
     * turned Wi‑Fi off. Instead of a final failure the session stays running, waiting (no wake lock)
     * for the network, and then gets one continuation prompt. One automatic continuation per turn
     * (shared with [onEngineLost], see [autoContinued]): the continuation turn failing offline again
     * is a final failure. Stop or a new prompt ends the wait. Returns whether it waits.
     */
    private suspend fun waitForNetwork(sessionId: String): Boolean {
        val flow = flowOf(sessionId)
        val end = flow.value.events.lastOrNull { it.type == "turn/start" || it.type == "turn/end" }?.takeIf { it.type == "turn/end" } ?: return false
        val reason = end.data.o("reason")
        if (reason?.s("kind") != "error" || reason.o("error")?.s("code") !in NETWORK_CODES) return false
        // A computer's dsh (#51) has its own network: the phone being offline says nothing about its errors.
        if (flow.value.needsReview) {
            changeWatch(sessionId) { it.copy(watch = it.watch.copy(hold = RunHold.Disconnected)) }
            finishHeld(sessionId)
            return true
        }
        if (flow.value.hostId != null) return false
        if (dao.get(sessionId)?.parentId != null || Connectivity.online(context) || !autoContinued.add(sessionId)) return false
        android.util.Log.w(TAG, "session $sessionId: turn failed offline; continuing when the network is back")
        // Marked running like a live turn, so an app restart meanwhile shows it as interrupted (继续).
        dao.setRunning(sessionId, true)
        mutate(sessionId) { it.copy(running = true, waitingForNetwork = true, runStartedAt = System.currentTimeMillis()) }
        appendLocal(sessionId, "app/notice", buildJsonObject { put("kind", NETWORK_WAIT); put("text", context.getString(R.string.network_wait)) })
        scope.launch {
            combine(Connectivity.onlineFlow(context), flow) { online, s -> (online && !s.blocked) || !s.waitingForNetwork }.first { it }
            if (!flow.value.waitingForNetwork) return@launch
            val started = flow.value.runStartedAt ?: return@launch
            mutate(sessionId) { it.copy(waitingForNetwork = false) }
            prompt(sessionId, CONTINUE_AFTER_NETWORK, ruleIdOfSession(sessionId), preparedAt = started)
        }
        return true
    }

    /**
     * The engine channel closed unexpectedly (AC8). dsh's `session/resume` only repairs the
     * interrupted final turn (closes dangling tool calls) and cannot continue it, so recovery is:
     * after the [RestartPolicy][io.github.mam15mon.dsh.core.engine.RestartPolicy] backoff
     * ([retryInMs]) each interrupted root session is resumed (prompt() does that once per engine
     * generation) and sent one continuation prompt that tells the model what happened. A session
     * gets one automatic continuation per turn; a second loss in the same turn, or an open circuit
     * breaker ([retryInMs] == null), leaves the visible engine_lost error with its 继续 button.
     */
    suspend fun onEngineLost(gen: Int, retryInMs: Long?, source: SdkEngine = engine) {
        if (stopping) return
        val hostId = source.hostId
        val remote = hostId != null
        android.util.Log.w(TAG, "${if (remote) "remote $hostId" else "engine"} gen $gen lost; retry in $retryInMs ms")
        val interrupted = states.values.map { it.value }.filter { it.hostId == hostId && it.needsReview }.map { it.sessionId }.toSet()
        cancelPending(hostId)
        // A session waiting for the network has no turn in the engine; its continuation starts a new one.
        val waiting = states.values.map { it.value }.filter { it.waitingForNetwork }.map { it.sessionId }.toSet()
        // Only the lost runtime's conversations (#51).
        val running = states.values.map { it.value }.filter { it.running && it.hostId == hostId }.map { it.sessionId }.toSet() +
            dao.running().filter { it.hostId == hostId }.map { it.id } - waiting
        val roots = mutableListOf<String>()
        running.forEach { id ->
            dao.setRunning(id, false)
            if (dao.get(id)?.parentId == null) roots += id
            else mutate(id) { it.idle() }
        }
        val resume = mutableMapOf<String, Long>()
        roots.forEach { id ->
            if (id in interrupted || flowOf(id).value.needsReview) {
                changeWatch(id) { s ->
                    if (s.blocked) s else s.copy(watch = s.watch.copy(hold = RunHold.Disconnected))
                }
                finishHeld(id)
            } else if (retryInMs != null && autoContinued.add(id)) {
                val started = System.currentTimeMillis()
                resume[id] = started
                // Continues the same task: its queue stays and is sent after the continuation, as usual;
                // steers the lost engine never ran join it (the resumed engine drops them).
                mutate(id) { it.steersQueued().copy(running = true, startingEngine = true, runStartedAt = started, waitingForUnlock = false) }
                appendLocal(id, "app/notice", buildJsonObject {
                    put("kind", ENGINE_RECOVERING); put("text", context.getString(if (remote) R.string.remote_recovering else R.string.engine_recovering))
                })
            } else {
                mutate(id) { it.idle() }
                appendLocal(id, "app/error", buildJsonObject {
                    if (remote) {
                        put("kind", RemoteErrors.KIND); put("code", RemoteException.Kind.Disconnected.name)
                        put("message", context.getString(R.string.err_remote_lost))
                    } else {
                        put("kind", "engine_lost")
                        put("message", context.getString(if (retryInMs == null) R.string.err_engine_crash_loop else R.string.err_engine_lost))
                    }
                })
            }
        }
        if (retryInMs == null) return
        if (resume.isEmpty()) return
        scope.launch {
            delay(retryInMs)
            // Skip sessions the user stopped during the backoff.
            resume.forEach { (id, started) ->
                scope.launch {
                    if (flowOf(id).value.reconnecting)
                        prompt(id, if (remote) CONTINUE_AFTER_DISCONNECT else CONTINUE_AFTER_CRASH, ruleIdOfSession(id), preparedAt = started)
                }
            }
        }
    }

    private suspend fun recordUsage(data: JsonObject) {
        val u = Usage.of(data.o("usage")) ?: return
        val day = LocalDate.now().toString()
        val cur = usage.get(day) ?: UsageEntity(day, 0, 0, 0)
        // inputTokens is the whole prompt (cached part included), cachedTokens the cache hits within it.
        usage.upsert(cur.copy(inputTokens = cur.inputTokens + u.input, outputTokens = cur.outputTokens + u.output, cachedTokens = cur.cachedTokens + u.cacheRead))
    }

    private companion object {
        const val TAG = "SessionStore"
        const val RESUME_RETRY_MS = 1_000L
        /** Tools that send messages to other people; the only ones full access still asks about. */
        val OUTWARD_TOOLS = setOf("sms_send", "notification_reply")

        /** Model-facing continuation after an engine crash (the interrupted tool calls were closed by session/resume). */
        const val CONTINUE_AFTER_CRASH = APP_PROMPT_PREFIX + "The agent engine stopped unexpectedly and was restarted, so your previous turn was " +
            "interrupted. Every tool call above that has a successful result already took effect: do NOT call any tool to repeat or " +
            "re-apply it, even if the device state now looks different (the user may have changed it since). A call without a result " +
            "may not have run; check before redoing only that one. Then continue the remaining steps; if nothing is left, just give the final reply."

        /** Model-facing continuation after the link to a computer's dsh dropped (#51; that dsh ended with it, session/resume closed the calls). */
        const val CONTINUE_AFTER_DISCONNECT = APP_PROMPT_PREFIX + "The connection between the user's phone and this computer dropped, which " +
            "ended the agent process, so your previous turn was interrupted. Every tool call above that has a successful result already " +
            "took effect: do NOT repeat or re-apply it. A call without a result may not have run; check before redoing only that one. Then " +
            "continue the remaining steps; if nothing is left, just give the final reply."

        /** Model-facing continuation once the phone is back online after a turn failed offline ([waitForNetwork]). */
        const val CONTINUE_AFTER_NETWORK = APP_PROMPT_PREFIX + "The network dropped and your previous reply could not be sent, so your " +
            "previous turn ended early; the network is back now. Every tool call shown above already ran and its effect is done. Do NOT call " +
            "any tool to repeat or re-apply them, even if the device state now looks different: the user may have changed it since " +
            "(e.g. turned the network back on). Only do steps of the task that were never attempted; if all its actions are done, just give the final reply."

        /** Model-facing prompt of 继续 on an end card ([continueTask]). */
        const val CONTINUE_TASK = APP_PROMPT_PREFIX + "The user tapped Continue: carry on with the task from where it stopped. First check the todo " +
            "list and the tool results above: every action with a successful result already took effect, so do NOT repeat it. Then do the " +
            "remaining items, keeping the todo list current, until the task is done; if you have to stop, say why, what is done and what remains."

        /** Model error codes of a request that could not reach the provider (dsh LlmError). */
        val NETWORK_CODES = setOf("TRANSPORT", "TIMEOUT")

        /** Log-only records the phone UI never shows; they carry the whole prompt and tool schema. */
        val UNLOGGED = setOf("request/header", "request/context", "system/message", "developer/message", "session/end-seed",
            // A web search's DeepSeek Messages request (dsh 0.2.2, #79); the web_search call and result show it.
            "web/deepseek-search-llm-request",
            // plugin-mode's selection record; the session row already holds the mode.
            "plugin:android-mode/selected")

        /** Maps a PermissionMissingException description to a PermissionCatalog id. */
        fun permissionIdFor(what: String): String? {
            val w = what.lowercase()
            return when {
                "accessibility" in w -> "accessibility"
                "notification access" in w -> "notif_access"
                "all files" in w -> "files"
                "do not disturb" in w -> "dnd"
                "modify system" in w -> "write_settings"
                "shizuku" in w -> null
                listOf("contacts", "sms", "call log", "calendar").any { it in w } -> "comms"
                "location" in w -> "location"
                "bluetooth" in w -> "bluetooth"
                else -> null
            }
        }
    }
}
