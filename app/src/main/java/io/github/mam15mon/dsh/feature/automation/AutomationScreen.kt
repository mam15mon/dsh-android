package io.github.mam15mon.dsh.feature.automation

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.R
import io.github.mam15mon.dsh.core.data.RuleDao
import io.github.mam15mon.dsh.core.data.RuleEntity
import io.github.mam15mon.dsh.core.data.RuleRunEntity
import io.github.mam15mon.dsh.core.data.SettingsRepository
import io.github.mam15mon.dsh.core.engine.RpcJson
import io.github.mam15mon.dsh.core.designsystem.BtnSize
import io.github.mam15mon.dsh.core.designsystem.BtnVariant
import io.github.mam15mon.dsh.core.designsystem.DButton
import io.github.mam15mon.dsh.core.designsystem.DDialog
import io.github.mam15mon.dsh.core.designsystem.DIcon
import io.github.mam15mon.dsh.core.designsystem.DInput
import io.github.mam15mon.dsh.core.designsystem.DSwitch
import io.github.mam15mon.dsh.core.designsystem.DTopBar
import io.github.mam15mon.dsh.core.designsystem.DotKind
import io.github.mam15mon.dsh.core.designsystem.Dsh
import io.github.mam15mon.dsh.core.designsystem.DshType
import io.github.mam15mon.dsh.core.designsystem.EmptyNote
import io.github.mam15mon.dsh.core.designsystem.FilterPill
import io.github.mam15mon.dsh.core.designsystem.Fmt
import io.github.mam15mon.dsh.core.designsystem.Hairline
import io.github.mam15mon.dsh.core.designsystem.IconBtn
import io.github.mam15mon.dsh.core.designsystem.KeyValue
import io.github.mam15mon.dsh.core.designsystem.Radius
import io.github.mam15mon.dsh.core.designsystem.SettingsCard
import io.github.mam15mon.dsh.core.designsystem.SettingsGroupTitle
import io.github.mam15mon.dsh.core.designsystem.SettingsRow
import io.github.mam15mon.dsh.core.designsystem.StateDot
import io.github.mam15mon.dsh.core.designsystem.Tag
import io.github.mam15mon.dsh.core.designsystem.Tone
import io.github.mam15mon.dsh.core.designsystem.Whale
import io.github.mam15mon.dsh.core.designsystem.pressable
import io.github.mam15mon.dsh.core.model.Condition
import io.github.mam15mon.dsh.core.model.RuleAction
import io.github.mam15mon.dsh.core.model.RuleSpec
import io.github.mam15mon.dsh.core.model.Trigger
import io.github.mam15mon.dsh.core.provider.DEEPSEEK_MODELS
import io.github.mam15mon.dsh.core.trigger.AppShortcuts
import io.github.mam15mon.dsh.core.trigger.RuleMatcher
import io.github.mam15mon.dsh.core.trigger.RuleSortMode
import io.github.mam15mon.dsh.core.trigger.TriggerHub
import io.github.mam15mon.dsh.core.trigger.sortRuleItems
import io.github.mam15mon.dsh.feature.settings.isZh
import io.github.mam15mon.dsh.nativeextra.NativeRoot
import io.github.mam15mon.dsh.nativeextra.RootProject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt

data class RuleRow(val entity: RuleEntity, val spec: RuleSpec?)

@HiltViewModel
class AutomationViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hub: TriggerHub,
    private val dao: RuleDao,
    settingsRepo: SettingsRepository,
    saved: SavedStateHandle,
) : ViewModel() {
    val rules = dao.observe().map { list -> list.map { RuleRow(it, hub.decode(it)) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val uiPrefs = context.getSharedPreferences("dsh_automation_ui", Context.MODE_PRIVATE)
    private val _sortMode = MutableStateFlow(RuleSortMode.fromPref(uiPrefs.getString("sort_mode", null)))
    val sortMode: StateFlow<RuleSortMode> = _sortMode
    private val ruleId: Long? = saved.get<String>("id")?.toLongOrNull()
    val editingRuleId: Long? = ruleId
    val templateKey: String? = saved.get<String>("template")
    val rule = (ruleId?.let { id -> dao.observeOne(id).map { e -> e?.let { RuleRow(it, hub.decode(it)) } } } ?: emptyFlow())
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val runs: Flow<List<RuleRunEntity>> = ruleId?.let { dao.runs(it) } ?: emptyFlow()
    val settings = settingsRepo.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun setSortMode(mode: RuleSortMode) {
        _sortMode.value = mode
        uiPrefs.edit().putString("sort_mode", mode.prefKey).apply()
    }

    fun togglePin(id: Long) = viewModelScope.launch { hub.togglePinned(id) }
    fun saveSortOrders(orderedIds: List<Long>) = viewModelScope.launch { hub.saveSortOrders(orderedIds) }
    fun toggle(id: Long, on: Boolean) = viewModelScope.launch { hub.setEnabled(id, on) }
    fun delete(id: Long) = viewModelScope.launch { hub.delete(id) }
    fun editableTools() = hub.editableTools()
    fun missingPrerequisites(spec: RuleSpec): List<String> = hub.missingPrerequisites(spec)
    fun caveats(spec: RuleSpec): List<String> = hub.caveats(spec)
    fun nextFireAt(row: RuleRow): Long? = row.spec?.let { hub.nextFireAt(row.entity, it) }
    fun rootEnabled(): Boolean = NativeRoot.enabled(context)
    fun rootProjects(): List<RootProject> = NativeRoot.projects(context)
    fun canPinShortcut(): Boolean = AppShortcuts.canPinShortcut(context)
    fun pinShortcut(id: Long, name: String): Boolean = AppShortcuts.pinRuleShortcut(context, id, name)
    fun updateSpec(id: Long, spec: RuleSpec) = viewModelScope.launch { hub.editSpec(id) { spec } }

    fun saveAllowedTools(id: Long, added: Set<String>, removed: Set<String>, result: (Boolean) -> Unit) = viewModelScope.launch {
        val saved = try { hub.editAllowedTools(id, added, removed) } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
        result(saved)
    }

    fun runNow(id: Long, onDone: (TriggerHub.ManualRunResult) -> Unit) = viewModelScope.launch {
        val res = try { hub.runNow(id) } catch (e: Exception) {
            if (e is CancellationException) throw e
            TriggerHub.ManualRunResult(false, message = e.message ?: "error")
        }
        onDone(res)
    }

    fun createRule(spec: RuleSpec, onDone: (Result<Long>) -> Unit) = viewModelScope.launch {
        val res = try {
            Result.success(hub.create(spec))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
        onDone(res)
    }

    fun saveEditedRule(id: Long, spec: RuleSpec, onDone: (Result<RuleSpec>) -> Unit) = viewModelScope.launch {
        onDone(hub.editSpec(id) { spec })
    }
}

private enum class RuleFilter { All, On, Off }

@Composable
private fun rememberResumeTick(): Int {
    val owner = LocalLifecycleOwner.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return tick
}

/**
 * dsh 自动化任务 list: search, filter strip, permission warnings, next trigger time, quick templates,
 * visual creation, and one-tap manual execution.
 */
@Composable
fun AutomationScreen(
    onBack: () -> Unit,
    onNew: (String) -> Unit,
    onOpenRule: (Long) -> Unit,
    onCreateManual: () -> Unit = {},
    onCreateFromTemplate: (String) -> Unit = {},
    onOpenSession: (String) -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    vm: AutomationViewModel = hiltViewModel(),
) {
    val c = Dsh.colors
    val zh = isZh()
    val context = LocalContext.current
    val resumeTick = rememberResumeTick()
    val rules by vm.rules.collectAsStateWithLifecycle()
    val sortMode by vm.sortMode.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(RuleFilter.All) }
    var newChoiceOpen by remember { mutableStateOf(false) }
    var templatesOpen by remember { mutableStateOf(false) }
    var busyRuleId by remember { mutableStateOf<Long?>(null) }
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val sortedAll = remember(rules, sortMode) {
        sortRuleItems(
            items = rules,
            mode = sortMode,
            enabledOf = { it.entity.enabled },
            pinnedOf = { it.spec?.pinned == true },
            manualOf = { it.spec?.allTriggers?.all { t -> t is Trigger.Manual } == true },
            sortOrderOf = { it.spec?.sortOrder },
            lastFiredOf = { it.entity.lastFiredAt },
            createdAtOf = { it.entity.createdAt },
            nameOf = { it.spec?.name.orEmpty() },
            idOf = { it.entity.id },
        )
    }

    val shown = sortedAll.filter { r ->
        when (filter) {
            RuleFilter.All -> true
            RuleFilter.On -> r.entity.enabled
            RuleFilter.Off -> !r.entity.enabled
        }
    }.filter { r ->
        query.isBlank() ||
            (r.spec?.name ?: "").contains(query, true) ||
            (r.spec?.allTriggers?.any { describeTrigger(it, zh).contains(query, true) } == true)
    }
    val canReorder = sortMode == RuleSortMode.Manual && filter == RuleFilter.All && query.isBlank()

    fun isRowActive(r: RuleRow) = r.entity.enabled || r.spec?.allTriggers?.all { it is Trigger.Manual } == true
    val splitDisabled = filter == RuleFilter.All && sortMode != RuleSortMode.Manual &&
        shown.any(::isRowActive) && shown.any { !isRowActive(it) }
    val activeShown = if (splitDisabled) shown.filter(::isRowActive) else shown
    val disabledShown = if (splitDisabled) shown.filterNot(::isRowActive) else emptyList()

    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().imePadding()) {
        DTopBar(stringResource(R.string.automation), onBack) {
            DButton(stringResource(R.string.rule_templates_btn), { templatesOpen = true }, variant = BtnVariant.Ghost, size = BtnSize.Sm)
            DButton(stringResource(R.string.new_), { newChoiceOpen = true }, size = BtnSize.Sm, icon = R.drawable.dsw_plus_outline, modifier = Modifier.padding(end = 8.dp))
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DInput(query, { query = it }, placeholder = stringResource(R.string.search_rules), minHeight = 36.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterPill(stringResource(R.string.filter_all_rules), filter == RuleFilter.All) { filter = RuleFilter.All }
                FilterPill(stringResource(R.string.filter_on), filter == RuleFilter.On) { filter = RuleFilter.On }
                FilterPill(stringResource(R.string.filter_off), filter == RuleFilter.Off) { filter = RuleFilter.Off }
            }
            if (rules.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterPill(stringResource(R.string.rule_sort_smart), sortMode == RuleSortMode.Smart) { vm.setSortMode(RuleSortMode.Smart) }
                    FilterPill(stringResource(R.string.rule_sort_manual), sortMode == RuleSortMode.Manual) {
                        filter = RuleFilter.All
                        query = ""
                        vm.setSortMode(RuleSortMode.Manual)
                    }
                    FilterPill(stringResource(R.string.rule_sort_recent), sortMode == RuleSortMode.Recent) { vm.setSortMode(RuleSortMode.Recent) }
                    FilterPill(stringResource(R.string.rule_sort_name), sortMode == RuleSortMode.Name) { vm.setSortMode(RuleSortMode.Name) }
                }
            }
            statusBanner?.let { (ok, text) ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(Radius.md).background(c.bgModule).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StateDot(if (ok) DotKind.Done else DotKind.Error)
                    Text(text, Modifier.weight(1f), style = DshType.xs13, color = c.labelSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconBtn(R.drawable.dsw_close_outline, { statusBanner = null }, size = 28.dp, iconSize = 14.dp, tint = c.labelTertiary)
                }
            }
        }
        if (rules.isEmpty()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Whale(width = 40.dp, tint = c.labelCaption)
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.rules_empty_title), style = DshType.base16m, color = c.labelPrimary)
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.rules_empty_body), style = DshType.xs13, color = c.labelTertiary)
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DButton(stringResource(R.string.rule_new_manual), onCreateManual, size = BtnSize.Sm)
                            DButton(stringResource(R.string.new_rule_via_chat), { onNew(context.getString(R.string.new_rule_prefill)) }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                        }
                    }
                }
                item { SettingsGroupTitle(stringResource(R.string.rule_templates_title)) }
                item {
                    SettingsCard {
                        RULE_TEMPLATES.forEachIndexed { idx, tpl ->
                            SettingsRow(
                                title = if (zh) tpl.titleZh else tpl.titleEn,
                                description = if (zh) tpl.descZh else tpl.descEn,
                                divider = idx > 0,
                                onClick = { onCreateFromTemplate(tpl.key) },
                            )
                        }
                    }
                }
                item { Spacer(Modifier.navigationBarsPadding()) }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (shown.isEmpty()) item { EmptyNote(stringResource(R.string.no_matching_rules)) }
                items(activeShown, key = { it.entity.id }) { r ->
                    AutomationRuleItem(
                        r = r,
                        zh = zh,
                        resumeTick = resumeTick,
                        canReorder = canReorder,
                        shown = shown,
                        sortedAll = sortedAll,
                        busyRuleId = busyRuleId,
                        vm = vm,
                        onOpenRule = onOpenRule,
                        onOpenSession = onOpenSession,
                        onOpenPermissions = onOpenPermissions,
                        onBusyChange = { busyRuleId = it },
                        onBanner = { statusBanner = it },
                    )
                }
                if (disabledShown.isNotEmpty()) {
                    item(key = "disabled_header") {
                        SettingsGroupTitle("${stringResource(R.string.rule_section_disabled)} (${disabledShown.size})")
                    }
                    items(disabledShown, key = { it.entity.id }) { r ->
                        AutomationRuleItem(
                            r = r,
                            zh = zh,
                            resumeTick = resumeTick,
                            canReorder = canReorder,
                            shown = shown,
                            sortedAll = sortedAll,
                            busyRuleId = busyRuleId,
                            vm = vm,
                            onOpenRule = onOpenRule,
                            onOpenSession = onOpenSession,
                            onOpenPermissions = onOpenPermissions,
                            onBusyChange = { busyRuleId = it },
                            onBanner = { statusBanner = it },
                        )
                    }
                }
                item { Spacer(Modifier.navigationBarsPadding()) }
            }
        }
    }

    if (newChoiceOpen) {
        DDialog(
            onDismiss = { newChoiceOpen = false },
            title = stringResource(R.string.rule_editor_new_title),
            buttons = { DButton(stringResource(R.string.cancel), { newChoiceOpen = false }, variant = BtnVariant.Outline, size = BtnSize.Sm) },
        ) {
            SettingsCard {
                SettingsRow(
                    title = stringResource(R.string.rule_new_manual),
                    description = stringResource(R.string.rule_new_manual_desc),
                    divider = false,
                    onClick = { newChoiceOpen = false; onCreateManual() },
                )
                SettingsRow(
                    title = stringResource(R.string.rule_new_ai),
                    description = stringResource(R.string.rule_new_ai_desc),
                    divider = true,
                    onClick = { newChoiceOpen = false; onNew(context.getString(R.string.new_rule_prefill)) },
                )
                SettingsRow(
                    title = stringResource(R.string.rule_new_template),
                    description = stringResource(R.string.rule_new_template_desc),
                    divider = true,
                    onClick = { newChoiceOpen = false; templatesOpen = true },
                )
            }
        }
    }

    if (templatesOpen) {
        DDialog(
            onDismiss = { templatesOpen = false },
            title = stringResource(R.string.rule_templates_title),
            buttons = { DButton(stringResource(R.string.cancel), { templatesOpen = false }, variant = BtnVariant.Outline, size = BtnSize.Sm) },
        ) {
            Text(stringResource(R.string.rule_templates_subtitle), style = DshType.xs13, color = c.labelTertiary)
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(RULE_TEMPLATES, key = { it.key }) { tpl ->
                    SettingsRow(
                        title = if (zh) tpl.titleZh else tpl.titleEn,
                        description = if (zh) tpl.descZh else tpl.descEn,
                        divider = false,
                        onClick = {
                            templatesOpen = false
                            onCreateFromTemplate(tpl.key)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AutomationRuleItem(
    r: RuleRow,
    zh: Boolean,
    resumeTick: Int,
    canReorder: Boolean,
    shown: List<RuleRow>,
    sortedAll: List<RuleRow>,
    busyRuleId: Long?,
    vm: AutomationViewModel,
    onOpenRule: (Long) -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenPermissions: () -> Unit,
    onBusyChange: (Long?) -> Unit,
    onBanner: (Pair<Boolean, String>) -> Unit,
) {
    val context = LocalContext.current
    val missing = remember(r.entity.enabled, r.entity.specJson, resumeTick) {
        if (r.entity.enabled && r.spec != null) vm.missingPrerequisites(r.spec) else emptyList()
    }
    val nextAt = remember(r.entity.enabled, r.entity.lastFiredAt, r.entity.specJson) { vm.nextFireAt(r) }
    val indexInShown = remember(shown, r.entity.id) { shown.indexOfFirst { it.entity.id == r.entity.id } }
    val samePinGroupUp = indexInShown > 0 && (shown[indexInShown - 1].spec?.pinned == true) == (r.spec?.pinned == true)
    val samePinGroupDown = indexInShown in 0 until shown.lastIndex && (shown[indexInShown + 1].spec?.pinned == true) == (r.spec?.pinned == true)
    SwipeToDeleteRule(r.entity.id, onDelete = { vm.delete(r.entity.id) }) { modifier, reveal ->
        RuleCard(
            modifier = modifier,
            reveal = reveal,
            r = r,
            zh = zh,
            nextAt = nextAt,
            missingCount = missing.size,
            busy = busyRuleId == r.entity.id,
            reorderMode = canReorder,
            canMoveUp = canReorder && samePinGroupUp,
            canMoveDown = canReorder && samePinGroupDown,
            onClick = { onOpenRule(r.entity.id) },
            onToggle = { vm.toggle(r.entity.id, it) },
            onMoveUp = {
                val ids = sortedAll.map { it.entity.id }.toMutableList()
                val idx = ids.indexOf(r.entity.id)
                if (idx > 0) {
                    ids.add(idx - 1, ids.removeAt(idx))
                    vm.saveSortOrders(ids)
                }
            },
            onMoveDown = {
                val ids = sortedAll.map { it.entity.id }.toMutableList()
                val idx = ids.indexOf(r.entity.id)
                if (idx in 0 until ids.lastIndex) {
                    ids.add(idx + 1, ids.removeAt(idx))
                    vm.saveSortOrders(ids)
                }
            },
            onRunManual = {
                if (busyRuleId != null) return@RuleCard
                onBusyChange(r.entity.id)
                vm.runNow(r.entity.id) { res ->
                    onBusyChange(null)
                    if (res.sessionId != null && res.ok) {
                        onOpenSession(res.sessionId)
                    } else {
                        val name = r.spec?.name ?: context.getString(R.string.automation)
                        onBanner(
                            res.ok to if (res.ok) context.getString(R.string.rule_run_steps_ok, name)
                            else context.getString(R.string.rule_run_steps_fail, name, res.message),
                        )
                    }
                }
            },
            onFixPermissions = onOpenPermissions,
        )
    }
}

@Composable
private fun SwipeToDeleteRule(id: Long, onDelete: () -> Unit, content: @Composable (Modifier, Float) -> Unit) {
    val c = Dsh.colors
    var actionWidth by remember { mutableIntStateOf(0) }
    var reveal by remember(id) { mutableFloatStateOf(0f) }
    var dragging by remember(id) { mutableStateOf(false) }
    var deleting by remember(id) { mutableStateOf(false) }
    val open = reveal == 1f && !dragging && !deleting
    val revealedWidth = (actionWidth * reveal).roundToInt()
    Box(
        Modifier.fillMaxWidth().clip(Radius.lg).draggable(
            state = rememberDraggableState { delta ->
                reveal = (reveal - delta / actionWidth).coerceIn(0f, 1f)
            },
            orientation = Orientation.Horizontal,
            enabled = actionWidth > 0,
            onDragStarted = { dragging = true },
            onDragStopped = {
                reveal = if (reveal >= 0.5f) 1f else 0f
                dragging = false
            },
        ),
    ) {
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            Row(
                Modifier.fillMaxHeight().onSizeChanged { actionWidth = it.width }
                    .offset { IntOffset(actionWidth - revealedWidth, 0) }
                    .background(c.hoverDanger)
                    .then(
                        if (open) Modifier.pressable({
                            if (!deleting) {
                                deleting = true
                                onDelete()
                            }
                        }, Radius.lg) else Modifier.clearAndSetSemantics {},
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DIcon(R.drawable.dsw_trash_outline, size = 18.dp, tint = c.error)
                Text(stringResource(R.string.delete), style = DshType.s14m, color = c.error)
            }
        }
        content(
            Modifier.padding(end = with(LocalDensity.current) { revealedWidth.toDp() }).semantics {
                if (open) {
                    collapse {
                        reveal = 0f
                        true
                    }
                } else if (!dragging && !deleting) {
                    expand {
                        reveal = 1f
                        true
                    }
                }
            },
            reveal,
        )
    }
}

@Composable
private fun RuleCard(
    modifier: Modifier,
    reveal: Float,
    r: RuleRow,
    zh: Boolean,
    nextAt: Long?,
    missingCount: Int,
    busy: Boolean,
    reorderMode: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRunManual: () -> Unit,
    onFixPermissions: () -> Unit,
) {
    val c = Dsh.colors
    val context = LocalContext.current
    val allManual = r.spec?.allTriggers?.all { it is Trigger.Manual } == true
    val isPinned = r.spec?.pinned == true
    Row(
        modifier.fillMaxWidth().clip(Radius.lg).background(c.bgLayer1).border(Hairline, c.borderL2, Radius.lg).pressable(onClick, Radius.lg)
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(48.dp * (1f - reveal)).clipToBounds().wrapContentWidth(Alignment.End, unbounded = true)
                .padding(end = 12.dp).size(36.dp).clip(Radius.tile).background(c.selector),
            contentAlignment = Alignment.Center,
        ) {
            DIcon(triggerIcon(r.spec?.trigger), size = 18.dp, tint = c.labelSecondary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (isPinned) {
                    DIcon(R.drawable.dsw_pin_fill, size = 13.dp, tint = c.link)
                }
                Text(
                    r.spec?.name ?: stringResource(R.string.automation),
                    style = DshType.s14m,
                    color = if (r.entity.enabled || allManual) c.labelPrimary else c.labelTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            r.spec?.let {
                val base = describeTrigger(it.trigger, zh)
                val summary = if (it.extraTriggers.isEmpty()) base else "$base · +${it.extraTriggers.size}"
                Text(summary, style = DshType.xs13, color = c.labelTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                r.spec?.let {
                    Tag(
                        stringResource(if (it.action is RuleAction.Steps) R.string.rule_fixed_steps else R.string.rule_agent_run),
                        if (it.action is RuleAction.Steps) Tone.Success else Tone.Info,
                    )
                }
                if (missingCount > 0) {
                    Tag(
                        stringResource(R.string.rule_missing_perm_tag, missingCount),
                        Tone.Warn,
                        Modifier.pressable(onFixPermissions, Radius.sm),
                    )
                }
            }
            val subline = when {
                nextAt != null -> stringResource(R.string.rule_next_fire, Fmt.dateTime(nextAt))
                r.entity.lastFiredAt != null -> stringResource(R.string.rule_last_fired, Fmt.relative(context, r.entity.lastFiredAt))
                else -> stringResource(R.string.rule_never_fired)
            }
            Text(subline, style = DshType.xxs12, color = c.labelCaption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (reorderMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBtn(
                    res = R.drawable.dsw_chevron_up_outline,
                    onClick = onMoveUp,
                    enabled = canMoveUp,
                    size = 30.dp,
                    iconSize = 15.dp,
                    tint = if (canMoveUp) c.labelSecondary else c.labelCaption,
                )
                IconBtn(
                    res = R.drawable.dsw_chevron_down_outline,
                    onClick = onMoveDown,
                    enabled = canMoveDown,
                    size = 30.dp,
                    iconSize = 15.dp,
                    tint = if (canMoveDown) c.labelSecondary else c.labelCaption,
                )
            }
        } else if (allManual) {
            IconBtn(
                res = R.drawable.dsw_play_outline,
                onClick = onRunManual,
                enabled = !busy,
                contentDescription = stringResource(R.string.rule_run_now),
                tint = c.link,
            )
        } else {
            DSwitch(r.entity.enabled, onToggle)
        }
    }
}

internal fun triggerIcon(t: Trigger?): Int = when (t) {
    is Trigger.Time -> R.drawable.dsw_alarm_clock_outline
    is Trigger.Manual -> R.drawable.dsw_play_outline
    is Trigger.Notification, is Trigger.Sms -> R.drawable.dsw_info_outline
    is Trigger.AppOpened, is Trigger.AppClosed -> R.drawable.dsw_apps_add_outline
    is Trigger.Geofence -> R.drawable.dsw_globe_outline
    is Trigger.BatteryLow, is Trigger.BatteryHigh, is Trigger.Power -> R.drawable.dsw_gauge_outline
    is Trigger.Call -> R.drawable.dsw_microphone_outline
    is Trigger.Network, is Trigger.Wifi -> R.drawable.dsw_globe_outline
    is Trigger.Boot, is Trigger.AirplaneMode -> R.drawable.dsw_settings_outline
    else -> R.drawable.dsw_clock_outline
}

/** Rule detail: prerequisites, one-tap run, full visual edit, desktop pin, triggers, action, runs. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RuleDetailScreen(
    onBack: () -> Unit,
    onOpenSession: (String) -> Unit,
    onEdit: (Long) -> Unit = {},
    onEditInChat: (String) -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    vm: AutomationViewModel = hiltViewModel(),
) {
    val c = Dsh.colors
    val zh = isZh()
    val context = LocalContext.current
    val resumeTick = rememberResumeTick()
    val row by vm.rule.collectAsStateWithLifecycle()
    val runs by vm.runs.collectAsStateWithLifecycle(emptyList())
    var deleting by remember { mutableStateOf(false) }
    var editingTools by remember { mutableStateOf(false) }
    var toolsSaving by remember { mutableStateOf(false) }
    var toolsFailed by remember { mutableStateOf(false) }
    var runningNow by remember { mutableStateOf(false) }
    var runNotice by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val r = row
    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding()) {
        DTopBar(r?.spec?.name ?: stringResource(R.string.automation), onBack) {
            if (r != null) {
                val pinned = r.spec?.pinned == true
                IconBtn(
                    res = if (pinned) R.drawable.dsw_pin_fill else R.drawable.dsw_pin_outline,
                    onClick = { vm.togglePin(r.entity.id) },
                    contentDescription = stringResource(if (pinned) R.string.rule_unpin else R.string.rule_pin),
                    tint = if (pinned) c.link else c.labelSecondary,
                )
            }
            if (r != null && r.spec?.allTriggers?.all { it is Trigger.Manual } != true) {
                DSwitch(r.entity.enabled, { on -> vm.toggle(r.entity.id, on) })
                Spacer(Modifier.width(8.dp))
            }
        }
        if (r == null) return@Column
        val s = r.spec
        val missing = remember(r.entity.enabled, r.entity.specJson, resumeTick) {
            if (s != null && r.entity.enabled) vm.missingPrerequisites(s) else emptyList()
        }
        val caveats = remember(r.entity.enabled, r.entity.specJson, resumeTick) {
            if (s != null && r.entity.enabled) vm.caveats(s) else emptyList()
        }
        val nextAt = remember(r.entity.enabled, r.entity.lastFiredAt, r.entity.specJson) { vm.nextFireAt(r) }

        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
            if (missing.isNotEmpty() || caveats.isNotEmpty()) {
                SettingsCard(Modifier.padding(top = 12.dp)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Tag(stringResource(R.string.rule_prereq_title), if (missing.isNotEmpty()) Tone.Warn else Tone.Info)
                        missing.forEach { Text("• $it", style = DshType.xs13, color = c.labelPrimary) }
                        caveats.forEach { Text("• $it", style = DshType.xs13, color = c.labelSecondary) }
                        if (missing.isNotEmpty()) {
                            DButton(stringResource(R.string.rule_open_permissions), onOpenPermissions, variant = BtnVariant.Outline, size = BtnSize.Sm)
                        }
                    }
                }
            }

            if (s != null) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DButton(
                        text = stringResource(R.string.rule_run_now),
                        onClick = {
                            if (runningNow) return@DButton
                            runningNow = true
                            runNotice = null
                            vm.runNow(r.entity.id) { res ->
                                runningNow = false
                                if (res.sessionId != null && res.ok) {
                                    onOpenSession(res.sessionId)
                                } else {
                                    runNotice = res.ok to if (res.ok) context.getString(R.string.rule_run_steps_ok, s.name)
                                    else context.getString(R.string.rule_run_steps_fail, s.name, res.message)
                                }
                            }
                        },
                        enabled = !runningNow,
                        size = BtnSize.Sm,
                        icon = R.drawable.dsw_play_outline,
                    )
                    DButton(stringResource(R.string.rule_edit), { onEdit(r.entity.id) }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                    DButton(
                        stringResource(R.string.rule_edit_in_chat),
                        { onEditInChat(context.getString(R.string.rule_edit_chat_prefill, s.name)) },
                        variant = BtnVariant.Outline,
                        size = BtnSize.Sm,
                    )
                    if (vm.canPinShortcut()) {
                        DButton(
                            stringResource(R.string.rule_pin_to_home),
                            {
                                val ok = vm.pinShortcut(r.entity.id, s.name)
                                runNotice = ok to if (ok) context.getString(R.string.rule_pin_requested)
                                else if (zh) "当前桌面不支持固定快捷方式" else "Launcher does not support pinned shortcuts"
                            },
                            variant = BtnVariant.Outline,
                            size = BtnSize.Sm,
                        )
                    }
                }
            }

            runNotice?.let { (ok, text) ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp).clip(Radius.md).background(c.bgModule).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StateDot(if (ok) DotKind.Done else DotKind.Error)
                    Text(text, style = DshType.xs13, color = c.labelSecondary)
                }
            }

            SettingsGroupTitle(stringResource(R.string.rule_when))
            SettingsCard {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    when {
                        s == null -> KeyValue(stringResource(R.string.rule_trigger), "—")
                        s.allTriggers.size == 1 -> KeyValue(stringResource(R.string.rule_trigger), describeTrigger(s.trigger, zh))
                        else -> s.allTriggers.forEachIndexed { idx, t ->
                            KeyValue(stringResource(R.string.rule_trigger_any_idx, idx + 1), describeTrigger(t, zh))
                        }
                    }
                    s?.conditions?.forEach { KeyValue(stringResource(R.string.rule_condition), describeCondition(it, zh)) }
                    nextAt?.let { KeyValue(stringResource(R.string.rule_next_trigger), Fmt.dateTime(it)) }
                    if (s != null && s.allTriggers.any { it !is Trigger.Manual }) {
                        KeyValue(stringResource(R.string.rule_cooldown), stringResource(R.string.rule_cooldown_seconds, s.cooldownSeconds))
                    }
                    if (s != null) {
                        KeyValue(stringResource(R.string.rule_notify_setting), stringResource(if (s.notifyOnSuccess) R.string.rule_notify_on else R.string.rule_notify_fail_only))
                    }
                    KeyValue(stringResource(R.string.rule_created), Fmt.dateTime(r.entity.createdAt))
                    KeyValue(stringResource(R.string.rule_last_trigger), r.entity.lastFiredAt?.let { Fmt.dateTime(it) } ?: stringResource(R.string.rule_never_fired))
                }
            }

            SettingsGroupTitle(stringResource(R.string.rule_then))
            SettingsCard {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (val a = s?.action) {
                        is RuleAction.Agent -> {
                            Tag(stringResource(R.string.rule_agent_run), Tone.Info)
                            Text(a.prompt, style = DshType.s14, color = c.labelPrimary)
                        }
                        is RuleAction.Steps -> {
                            Tag(stringResource(R.string.rule_fixed_steps), Tone.Success)
                            a.steps.forEachIndexed { i, st -> Text("${i + 1}. ${describeStep(st, zh)}", style = DshType.s14, color = c.labelSecondary) }
                        }
                        null -> Text("—")
                    }
                    if (s?.action is RuleAction.Agent) {
                        val modelDesc = s.modelId?.let { mid ->
                            if (s.modelProvider.isNullOrEmpty()) DEEPSEEK_MODELS.firstOrNull { it.first == mid }?.second ?: mid
                            else mid
                        } ?: stringResource(R.string.rule_model_default)
                        KeyValue(stringResource(R.string.rule_model_label), modelDesc)
                        if (s.workspace != null) {
                            val wsLabel = if (s.workspace.isEmpty()) stringResource(R.string.rule_workspace_app_home) else s.workspace
                            KeyValue(stringResource(R.string.rule_workspace_label), wsLabel)
                        }
                    }
                    if (s != null) {
                        Text(stringResource(R.string.rule_allowed_tools), style = DshType.xs13m, color = c.labelTertiary)
                        Text(s.allowedTools.joinToString(", ").ifEmpty { stringResource(R.string.automation_no_tools) }, style = DshType.mono12, color = c.labelSecondary)
                        if (s.action is RuleAction.Agent) {
                            DButton(stringResource(R.string.automation_edit_tools), { toolsFailed = false; editingTools = true }, variant = BtnVariant.Outline, size = BtnSize.Sm)
                        }
                    }
                }
            }

            if (s != null && RuleMatcher.hasEndBehavior(s)) {
                SettingsGroupTitle(stringResource(R.string.rule_section_end))
                SettingsCard {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (s.revertOnEnd) {
                                if (zh) "结束时自动中止延迟步骤并还原已更改的设置" else "Stops waiting steps and reverts changed settings when ended"
                            } else {
                                if (zh) "仅执行下方结束动作（不自动还原）" else "Runs end actions below without auto-revert"
                            },
                            style = DshType.xs13,
                            color = c.labelSecondary,
                        )
                        s.endSteps.forEachIndexed { i, st ->
                            Text("${i + 1}. ${describeStep(st, zh)}", style = DshType.s14, color = c.labelPrimary)
                        }
                    }
                }
            }

            if (s != null) RuleLimits(s) { vm.updateSpec(r.entity.id, it) }

            SettingsGroupTitle(stringResource(R.string.rule_recent_runs))
            SettingsCard {
                if (runs.isEmpty()) SettingsRow(stringResource(R.string.rule_no_runs), divider = false)
                runs.forEachIndexed { i, run ->
                    val outcome = when {
                        run.outcome == "ok" -> stringResource(R.string.run_outcome_ok)
                        run.outcome == "ok (stopped)" -> if (zh) "条件满足提前结束" else "Stopped early by condition"
                        run.outcome == "started" -> stringResource(R.string.run_outcome_running)
                        run.outcome == "deferred" -> stringResource(R.string.run_outcome_deferred)
                        run.outcome == "stopped" -> stringResource(R.string.run_outcome_stopped)
                        run.outcome == "cancelled" -> if (zh) "已被结束事件中断" else "Cancelled when routine ended"
                        run.outcome == "ended_reverted" -> if (zh) "日常程序结束 · 已还原设置" else "Routine ended · reverted"
                        run.outcome == "ended" -> if (zh) "日常程序结束" else "Routine ended"
                        run.outcome.startsWith("fail") || run.outcome.startsWith("error") ->
                            stringResource(R.string.run_outcome_failed, run.outcome.substringAfter(':', "").trim().ifEmpty { run.outcome })
                        else -> run.outcome
                    }
                    val dot = when {
                        run.outcome.startsWith("ok") || run.outcome == "ended_reverted" || run.outcome == "ended" -> DotKind.Done
                        run.outcome == "started" -> DotKind.Info
                        run.outcome == "deferred" -> DotKind.Warn
                        run.outcome.startsWith("fail") || run.outcome.startsWith("error") -> DotKind.Error
                        else -> DotKind.Idle
                    }
                    SettingsRow(
                        Fmt.dateTime(run.firedAt),
                        outcome,
                        onClick = run.sessionId?.let { sid -> { onOpenSession(sid) } },
                        divider = i > 0,
                        leading = { StateDot(dot) },
                        trailing = if (run.sessionId != null) ({ Text(stringResource(R.string.open_session), style = DshType.xs13, color = c.link) }) else null,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            DButton(stringResource(R.string.delete_rule), { deleting = true }, variant = BtnVariant.Danger, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }
    }
    if (editingTools && r?.spec != null) {
        val initial = r.spec.allowedTools.toSet()
        ToolPickerDialog(
            initial = initial,
            allTools = vm.editableTools(),
            saving = toolsSaving,
            failed = toolsFailed,
            onDismiss = { editingTools = false },
            onConfirm = { selected ->
                toolsSaving = true
                toolsFailed = false
                vm.saveAllowedTools(r.entity.id, selected - initial, initial - selected) { ok ->
                    toolsSaving = false
                    if (ok) editingTools = false else toolsFailed = true
                }
            },
        )
    }
    if (deleting && r != null) DDialog({ deleting = false }, stringResource(R.string.delete_rule), buttons = {
        DButton(stringResource(R.string.cancel), { deleting = false }, variant = BtnVariant.Outline)
        DButton(stringResource(R.string.delete), { deleting = false; vm.delete(r.entity.id); onBack() }, variant = BtnVariant.Danger)
    }) { Text(stringResource(R.string.delete_rule_body), style = DshType.s14) }
}

private class LimitEdit(val title: Int, val hint: Int, val value: Int, val range: IntRange, val apply: (Int) -> RuleSpec)

/** 运行频率: the interval of an "every N minutes" trigger, the cooldown (event rules) and the daily limit (#93). */
@Composable
private fun RuleLimits(s: RuleSpec, onSave: (RuleSpec) -> Unit) {
    val c = Dsh.colors
    var editing by remember { mutableStateOf<LimitEdit?>(null) }
    val onlyTime = s.allTriggers.all { it is Trigger.Time }
    val primaryTimeEvery = (s.trigger as? Trigger.Time)?.takeIf { it.everyMinutes != null }
    val extraTimeEveryIdx = s.extraTriggers.indexOfFirst { it is Trigger.Time && it.everyMinutes != null }
    SettingsGroupTitle(stringResource(R.string.rule_limits))
    SettingsCard {
        var first = true
        fun divider() = !first.also { first = false }
        when {
            primaryTimeEvery != null -> {
                val m = primaryTimeEvery.everyMinutes!!
                SettingsRow(stringResource(R.string.rule_interval), stringResource(R.string.rule_interval_value, m), divider = divider(), onClick = {
                    editing = LimitEdit(R.string.rule_interval, R.string.rule_interval_hint, m, RuleSpec.MIN_EVERY_MINUTES..10_080) { v ->
                        s.copy(trigger = primaryTimeEvery.copy(everyMinutes = v))
                    }
                })
            }
            extraTimeEveryIdx >= 0 -> {
                val et = s.extraTriggers[extraTimeEveryIdx] as Trigger.Time
                val m = et.everyMinutes!!
                SettingsRow(stringResource(R.string.rule_interval), stringResource(R.string.rule_interval_value, m), divider = divider(), onClick = {
                    editing = LimitEdit(R.string.rule_interval, R.string.rule_interval_hint, m, RuleSpec.MIN_EVERY_MINUTES..10_080) { v ->
                        s.copy(extraTriggers = s.extraTriggers.toMutableList().apply { set(extraTimeEveryIdx, et.copy(everyMinutes = v)) })
                    }
                })
            }
        }
        if (!onlyTime) {
            SettingsRow(
                stringResource(R.string.rule_cooldown),
                if (s.cooldownSeconds == 0) stringResource(R.string.rule_cooldown_none) else stringResource(R.string.rule_cooldown_value, s.cooldownSeconds),
                divider = divider(),
                onClick = {
                    editing = LimitEdit(R.string.rule_cooldown, R.string.rule_cooldown_hint, s.cooldownSeconds, 0..RuleSpec.MAX_COOLDOWN_SECONDS) { v ->
                        s.copy(cooldownSeconds = v)
                    }
                },
            )
        }
        SettingsRow(
            stringResource(R.string.rule_daily_limit),
            if (s.dailyLimit == 0) stringResource(R.string.rule_unlimited) else stringResource(R.string.rule_daily_limit_value, s.dailyLimit),
            divider = divider(),
            onClick = {
                editing = LimitEdit(R.string.rule_daily_limit, R.string.rule_daily_limit_hint, s.dailyLimit, 0..100_000) { v ->
                    s.copy(dailyLimit = v)
                }
            },
        )
    }
    Text(stringResource(R.string.rule_overlap_note), Modifier.padding(horizontal = 4.dp, vertical = 6.dp), style = DshType.xxs12, color = c.labelCaption)
    editing?.let { ed ->
        var text by remember(ed) { mutableStateOf(ed.value.toString()) }
        val v = text.toIntOrNull()?.takeIf { it in ed.range }
        DDialog({ editing = null }, stringResource(ed.title), buttons = {
            DButton(stringResource(R.string.cancel), { editing = null }, variant = BtnVariant.Outline)
            DButton(stringResource(R.string.save), { if (v != null) { onSave(ed.apply(v)); editing = null } }, enabled = v != null)
        }) {
            DInput(text, { text = it.filter(Char::isDigit).take(6) }, keyboardType = KeyboardType.Number)
            Spacer(Modifier.height(8.dp))
            Text(
                if (v == null && text.isNotEmpty()) stringResource(R.string.rule_limit_invalid, ed.range.first, ed.range.last) else stringResource(ed.hint),
                style = DshType.xs13,
                color = if (v == null && text.isNotEmpty()) c.error else c.labelTertiary,
            )
        }
    }
}

fun describeTrigger(t: Trigger, zh: Boolean): String = when (t) {
    is Trigger.Manual -> if (zh) "手动触发" else "Manual trigger"
    is Trigger.Time -> t.at?.let {
        val window = if (t.endAt != null) "$it–${t.endAt}" else it
        (if (zh) "每天 " else "Daily ") + window + if (t.days.isNotEmpty()) " (${t.days.joinToString(if (zh) "、" else ", ") { weekday(it, zh) }})" else ""
    }
        ?: t.everyMinutes?.let { if (zh) "每 $it 分钟" else "Every $it min" }
        ?: t.onceAtEpochMs?.let { (if (zh) "单次 · " else "Once · ") + Fmt.dateTime(it) } ?: (if (zh) "单次" else "Once")
    is Trigger.Wifi -> (if (t.connected) (if (zh) "连上 Wi‑Fi" else "Wi‑Fi connected") else (if (zh) "断开 Wi‑Fi" else "Wi‑Fi disconnected")) + (t.ssid?.let { " $it" } ?: "")
    is Trigger.Bluetooth -> (if (t.connected) (if (zh) "蓝牙连接" else "Bluetooth connected") else (if (zh) "蓝牙断开" else "Bluetooth disconnected")) + (t.deviceName?.let { " $it" } ?: "")
    is Trigger.Power -> if (t.connected) (if (zh) "开始充电" else "Charger connected") else (if (zh) "拔掉充电器" else "Charger removed")
    is Trigger.BatteryLow -> (if (zh) "电量降到 " else "Battery at ") + "${t.percent}%"
    is Trigger.Headset -> if (t.plugged) (if (zh) "插入耳机" else "Headset plugged") else (if (zh) "拔出耳机" else "Headset unplugged")
    is Trigger.Screen -> when (t.event) { "on" -> if (zh) "屏幕点亮" else "Screen on"; "off" -> if (zh) "屏幕关闭" else "Screen off"; else -> if (zh) "解锁手机" else "Phone unlocked" }
    is Trigger.Notification -> (if (zh) "收到通知 " else "Notification ") + listOfNotNull(
        t.packageName,
        t.keyword,
        t.excludeKeyword?.let { if (zh) "排除 $it" else "except $it" },
    ).joinToString(" · ")
    is Trigger.AppOpened -> (if (zh) "打开 " else "Opened ") + t.packageName
    is Trigger.AppClosed -> (if (zh) "退出 " else "Closed ") + t.packageName
    is Trigger.Geofence -> (if (t.enter) (if (zh) "到达" else "Arrive") else (if (zh) "离开" else "Leave")) + " ${"%.4f".format(t.lat)},${"%.4f".format(t.lng)}"
    is Trigger.Call -> {
        val label = when (t.event) {
            "ringing" -> if (zh) "来电响铃" else "Incoming call"
            "answered" -> if (zh) "接通电话" else "Call answered"
            "missed" -> if (zh) "未接来电" else "Missed call"
            else -> if (zh) "挂断电话" else "Call ended"
        }
        label + (t.number?.let { " · $it" } ?: "")
    }
    is Trigger.Sms -> (if (zh) "收到短信 " else "SMS ") + listOfNotNull(
        t.sender,
        t.keyword,
        t.excludeKeyword?.let { if (zh) "排除 $it" else "except $it" },
    ).joinToString(" · ").ifEmpty { if (zh) "任意短信" else "any" }
    is Trigger.BatteryHigh -> (if (zh) "电量充到 " else "Battery charged to ") + "${t.percent}%"
    is Trigger.Network -> when (t.type) {
        "wifi" -> if (zh) "网络切换为 Wi‑Fi" else "Network switched to Wi‑Fi"
        "cellular" -> if (zh) "网络切换为移动流量" else "Network switched to cellular"
        else -> if (zh) "网络已断开" else "Network offline"
    }
    is Trigger.AirplaneMode -> if (t.enabled) (if (zh) "开启飞行模式" else "Airplane mode on") else (if (zh) "关闭飞行模式" else "Airplane mode off")
    is Trigger.Boot -> if (zh) "开机启动完成" else "Device booted"
}

fun describeCondition(c: Condition, zh: Boolean): String = when (c) {
    is Condition.TimeRange -> (if (zh) "时间 " else "Time ") + "${c.from}–${c.to}"
    is Condition.Days -> (if (zh) "星期" else "Days ") + c.days.joinToString(if (zh) "、" else ", ") { weekday(it, zh) }
    is Condition.Battery -> (if (zh) "电量 " else "Battery ") + listOfNotNull(c.min?.let { "≥$it%" }, c.max?.let { "≤$it%" }).joinToString(" ")
    is Condition.Charging -> if (c.charging) (if (zh) "充电中" else "Charging") else (if (zh) "未充电" else "Not charging")
    is Condition.Wifi -> (if (c.connected) (if (zh) "已连 Wi‑Fi" else "On Wi‑Fi") else (if (zh) "未连 Wi‑Fi" else "Not on Wi‑Fi")) + (c.ssid?.let { " $it" } ?: "")
    is Condition.Screen -> when (c.state) {
        "on" -> if (zh) "亮屏中" else "Screen on"
        "off" -> if (zh) "息屏中" else "Screen off"
        "unlocked" -> if (zh) "已解锁" else "Unlocked"
        else -> if (zh) "未解锁" else "Locked"
    }
    is Condition.Bluetooth -> if (c.connected) (if (zh) "蓝牙已连接" else "Bluetooth connected") else (if (zh) "蓝牙未连接" else "Bluetooth disconnected")
    is Condition.InCall -> if (c.inCall) (if (zh) "通话中" else "In a call") else (if (zh) "未在通话中" else "Not in a call")
    is Condition.ForegroundApp -> (if (c.invert) (if (zh) "当前不在 " else "Not in ") else (if (zh) "当前位于 " else "In ")) + c.packageName
    is Condition.Network -> when (c.type) {
        "wifi" -> if (zh) "当前为 Wi‑Fi" else "On Wi‑Fi"
        "cellular" -> if (zh) "当前为移动流量" else "On cellular"
        else -> if (zh) "当前无网络" else "Offline"
    }
    is Condition.SoundMode -> when (c.mode) {
        "silent" -> if (zh) "当前为静音" else "Silent mode"
        "vibrate" -> if (zh) "当前为震动" else "Vibrate mode"
        "dnd" -> if (zh) "当前已开启勿扰" else "Do Not Disturb on"
        else -> if (zh) "当前为正常响铃" else "Normal ringer"
    }
    is Condition.Headset -> if (c.plugged) (if (zh) "已连接耳机" else "Headset connected") else (if (zh) "未连接耳机" else "Headset disconnected")
}

internal fun describeStep(step: io.github.mam15mon.dsh.core.model.Step, zh: Boolean): String {
    val args = step.args
    return when (step.tool) {
        "sound_mode" -> {
            val mode = when (args["mode"]?.jsonPrimitive?.contentOrNull) {
                "silent" -> if (zh) "静音" else "Silent"
                "vibrate" -> if (zh) "震动" else "Vibrate"
                else -> if (zh) "正常响铃" else "Normal"
            }
            if (zh) "铃声模式：$mode" else "Ringer: $mode"
        }
        "volume_set" -> {
            val stream = when (args["stream"]?.jsonPrimitive?.contentOrNull) {
                "music" -> if (zh) "媒体" else "Media"
                "ring" -> if (zh) "铃声" else "Ring"
                "alarm" -> if (zh) "闹钟" else "Alarm"
                "notification" -> if (zh) "通知" else "Notification"
                "call" -> if (zh) "通话" else "Call"
                else -> if (zh) "媒体" else "Media"
            }
            val pct = args["percent"]?.jsonPrimitive?.intOrNull
            val delta = args["delta"]?.jsonPrimitive?.intOrNull
            when {
                pct != null -> if (zh) "设置${stream}音量：$pct%" else "Set $stream volume to $pct%"
                delta != null -> {
                    val signed = if (delta >= 0) "+$delta%" else "$delta%"
                    if (zh) "调整${stream}音量：$signed" else "Adjust $stream volume $signed"
                }
                else -> if (zh) "设置${stream}音量" else "Set $stream volume"
            }
        }
        "dnd_set" -> {
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            if (zh) (if (on) "开启勿扰模式" else "关闭勿扰模式") else "Do Not Disturb ${if (on) "on" else "off"}"
        }
        "brightness_set" -> {
            val auto = args["auto"]?.jsonPrimitive?.booleanOrNull == true
            val pct = args["percent"]?.jsonPrimitive?.intOrNull
            when {
                auto -> if (zh) "开启自动亮度" else "Auto brightness"
                pct != null -> if (zh) "设置屏幕亮度：$pct%" else "Brightness $pct%"
                else -> if (zh) "调节屏幕亮度" else "Set brightness"
            }
        }
        "flashlight" -> {
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            if (zh) (if (on) "打开手电筒" else "关闭手电筒") else "Flashlight ${if (on) "on" else "off"}"
        }
        "wifi_toggle" -> {
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            if (zh) (if (on) "打开 Wi‑Fi" else "关闭 Wi‑Fi") else "Wi‑Fi ${if (on) "on" else "off"}"
        }
        "bluetooth_toggle" -> {
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            if (zh) (if (on) "打开蓝牙" else "关闭蓝牙") else "Bluetooth ${if (on) "on" else "off"}"
        }
        "mobile_data_toggle" -> {
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            if (zh) (if (on) "打开移动数据" else "关闭移动数据") else "Mobile data ${if (on) "on" else "off"}"
        }
        "media_control" -> {
            val act = when (args["action"]?.jsonPrimitive?.contentOrNull) {
                "play" -> if (zh) "播放" else "Play"
                "pause" -> if (zh) "暂停" else "Pause"
                "toggle" -> if (zh) "播放/暂停" else "Play/Pause"
                "next" -> if (zh) "下一首" else "Next"
                "previous" -> if (zh) "上一首" else "Previous"
                "stop" -> if (zh) "停止" else "Stop"
                else -> args["action"]?.jsonPrimitive?.contentOrNull ?: "status"
            }
            if (zh) "媒体控制：$act" else "Media: $act"
        }
        "app_launch" -> {
            val pkg = args["package"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (zh) "打开应用：$pkg" else "Launch $pkg"
        }
        "app_open_link" -> {
            val url = args["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (zh) "打开链接：$url" else "Open $url"
        }
        "wait" -> {
            val sec = args["seconds"]?.jsonPrimitive?.doubleOrNull ?: 1.0
            val fmt = if (sec % 1.0 == 0.0) sec.toInt().toString() else sec.toString()
            if (zh) "等待 $fmt 秒" else "Wait ${fmt}s"
        }
        "notify" -> {
            val title = args["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val text = args["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val body = listOfNotNull(title, text).joinToString(" · ")
            if (zh) "发送通知：$body" else "Notify: $body"
        }
        "speak" -> {
            val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (zh) "语音播报：$text" else "Speak: $text"
        }
        "vibrate" -> {
            val ms = args["ms"]?.jsonPrimitive?.longOrNull ?: 250L
            val repeat = args["repeat"]?.jsonPrimitive?.intOrNull ?: 1
            if (repeat > 1) (if (zh) "震动 ${ms}ms × $repeat" else "Vibrate ${ms}ms × $repeat")
            else (if (zh) "震动 ${ms}ms" else "Vibrate ${ms}ms")
        }
        "state_save" -> {
            val key = args["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val kind = args["kind"]?.jsonPrimitive?.contentOrNull ?: "volume"
            if (zh) "保存状态「$key」($kind)" else "Save state '$key' ($kind)"
        }
        "state_restore" -> {
            val key = args["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (zh) "恢复状态「$key」" else "Restore state '$key'"
        }
        "cancel_rule" -> {
            val target = args["ruleName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: args["ruleId"]?.jsonPrimitive?.longOrNull?.let { "#$it" }.orEmpty()
            if (zh) "中止规则：$target" else "Cancel rule: $target"
        }
        "rule_toggle" -> {
            val on = args["enabled"]?.jsonPrimitive?.booleanOrNull == true
            val target = args["ruleName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: args["ruleId"]?.jsonPrimitive?.longOrNull?.let { "#$it" }.orEmpty()
            if (zh) "${if (on) "开启" else "关闭"}规则：$target" else "${if (on) "Enable" else "Disable"} rule: $target"
        }
        "stop_if" -> {
            val cond = args["condition"]?.let { runCatching { RpcJson.decodeFromJsonElement(Condition.serializer(), it) }.getOrNull() }
            if (cond != null) (if (zh) "若满足「${describeCondition(cond, zh)}」则停止" else "Stop if ${describeCondition(cond, zh)}")
            else (if (zh) "条件停止" else "Stop if condition")
        }
        "system_toggle" -> {
            val feat = args["feature"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val on = args["on"]?.jsonPrimitive?.booleanOrNull == true
            when (feat) {
                "auto_rotate" -> if (zh) (if (on) "开启自动旋转" else "关闭自动旋转") else "Auto-rotate ${if (on) "on" else "off"}"
                "screen_timeout" -> {
                    val sec = args["seconds"]?.jsonPrimitive?.intOrNull ?: 60
                    if (zh) "息屏时间：${sec}秒" else "Screen timeout: ${sec}s"
                }
                "dark_mode" -> if (zh) (if (on) "开启深色模式" else "关闭深色模式") else "Dark mode ${if (on) "on" else "off"}"
                "power_save" -> if (zh) (if (on) "开启省电模式" else "关闭省电模式") else "Power saver ${if (on) "on" else "off"}"
                "nfc" -> if (zh) (if (on) "开启 NFC" else "关闭 NFC") else "NFC ${if (on) "on" else "off"}"
                else -> "$feat"
            }
        }
        "clipboard_set" -> {
            val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (zh) "写入剪贴板：$text" else "Copy text: $text"
        }
        "notification_dismiss" -> if (zh) "清理可清除通知" else "Dismiss notifications"
        "alarm_set" -> {
            val timer = args["timerSeconds"]?.jsonPrimitive?.intOrNull
            if (timer != null) (if (zh) "启动 ${timer}秒 倒计时" else "Start ${timer}s timer")
            else {
                val h = args["hour"]?.jsonPrimitive?.intOrNull ?: 8
                val m = args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                if (zh) "设置闹钟 %02d:%02d".format(h, m) else "Set alarm %02d:%02d".format(h, m)
            }
        }
        else -> "${step.tool} ${step.args}"
    }
}

/** 1 = Monday … 7 = Sunday (ISO), as 一…日 / Mon…Sun. */
private fun weekday(d: Int, zh: Boolean): String =
    runCatching { java.time.DayOfWeek.of(d) }.getOrNull()?.let {
        if (zh) "一二三四五六日"[it.value - 1].toString() else it.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH)
    } ?: d.toString()
