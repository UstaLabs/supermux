// The sidebar's Agent dialogs — New Agent, Change character, Rename, Archive — in one desktop
// style (not Material alerts). The "New Agent" modal: pick a character from the avatar gallery, name it, choose a provider.
//
// A desktop-style sheet rather than a Material alert: a live preview of the picked character that
// cycles through its states, a grid of characters, a quiet text field, a segmented provider
// control and a compact model menu; Enter creates, Esc cancels.
package dev.supermux.ui.session

import androidx.compose.foundation.BorderStroke
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.supermux.net.ModelInfo
import dev.supermux.net.ReasoningResponse
import dev.supermux.net.resolveReasoningLevel
import dev.supermux.net.showReasoningPicker
import dev.supermux.net.sortEffortLevelsLowToHigh
import dev.supermux.state.LauncherPrefs
import dev.supermux.ui.prefs.LocalUiPrefsOrNull
import dev.supermux.ui.retain.rememberRetained
import dev.supermux.ui.retain.rememberRetainedScope
import kotlinx.coroutines.flow.first
import dev.supermux.state.AccountResult
import dev.supermux.state.AgentNameError
import dev.supermux.state.agentNameError
import dev.supermux.state.agentNameTrim
import dev.supermux.ui.accounts.agentDisplayName
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.widgets.Dialog
import dev.supermux.ui.widgets.DropdownMenu
import dev.supermux.ui.widgets.DropdownMenuItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One gallery character: its display name, the JSON the Agent will keep, and the parsed rig. */
private class GalleryCharacter(val name: String, val json: String, val rig: AvatarRig)

/**
 * The New Agent dialog's picks and typing, with the lists they were picked from, kept for a dialog
 * rebuilt by a rotation or a width change (`rememberRetained`, #89). [clear] makes it a new one.
 */
private class NewAgentForm {
    var picked by mutableIntStateOf(0)
    var name by mutableStateOf("")
    var providers by mutableStateOf<List<String>?>(null)
    var provider by mutableStateOf<String?>(null)
    var models by mutableStateOf<List<ModelInfo>>(emptyList())
    var model by mutableStateOf<String?>(null)
    /** The provider and prefs [model] was last resolved for. */
    var modelsFor: Pair<String?, LauncherPrefs?>? = null
    var efforts by mutableStateOf<ReasoningResponse?>(null)
    var effort by mutableStateOf<String?>(null)
    var launcherPrefs by mutableStateOf<LauncherPrefs?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<AccountResult.Failed?>(null)

    fun clear() {
        picked = 0
        name = ""
        providers = null
        provider = null
        models = emptyList()
        model = null
        modelsFor = null
        efforts = null
        effort = null
        launcherPrefs = null
        busy = false
        error = null
    }
}

/** The states the preview cycles through, with the caption shown under it. */
private val PreviewStates = listOf(
    "idle" to Str.agentdlg_state_idle,
    "working" to Str.agentdlg_state_working,
    "waiting" to Str.agentdlg_state_waiting,
    "listening" to Str.agentdlg_state_listening,
    "speaking" to Str.agentdlg_state_speaking,
    "asleep" to Str.agentdlg_state_asleep,
)

/** Effort ids shown by name; any other id is shown capitalised. */
private val EffortNames = mapOf(
    "low" to Str.agentdlg_effort_low,
    "medium" to Str.agentdlg_effort_medium,
    "high" to Str.agentdlg_effort_high,
    "xhigh" to Str.agentdlg_effort_xhigh,
    "max" to Str.agentdlg_effort_max,
)

/**
 * What to show for a refused Agents call, in the app's language: the broker's own message first, then the codes it
 * is known to send, then [fallback] (the action's "Couldn't …" line).
 */
private fun agentFailure(failure: AccountResult.Failed, fallback: String): String =
    failure.message?.takeIf { it.isNotBlank() } ?: when (failure.code) {
        "name_invalid" -> localized(Str.agentdlg_name_invalid)
        "name_taken" -> localized(Str.agentdlg_name_taken)
        "agent_not_installed" -> localized(Str.agentdlg_not_installed)
        else -> fallback
    }

/** Why a typed name is refused ([agentNameError]), in the app's language. */
private fun agentNameErrorText(e: AgentNameError): String = localized(
    when (e) {
        AgentNameError.CONTROL_CHARACTER -> Str.words_agent_name_control
        AgentNameError.EMPTY -> Str.words_agent_name_empty
        AgentNameError.TOO_LONG -> Str.words_agent_name_too_long
        AgentNameError.LEADING_DOT -> Str.words_agent_name_dot
        AgentNameError.SLASH -> Str.words_agent_name_slash
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateAgentDialog(
    actions: AgentsActions,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // A create in flight finishes even if a rotation rebuilds the dialog under it (#89).
    val scope = rememberRetainedScope()
    val gallery = remember {
        AvatarRigExamples.mapNotNull { (n, j) -> parseAvatarRig(j)?.let { GalleryCharacter(n, j, it) } }
    }
    // What was picked and typed, and the lists it was picked from, live outside this composition:
    // a rotation or a width change rebuilt the dialog from nothing (#89). One New Agent at a time,
    // so one key; every way out empties it for the next.
    val form = rememberRetained("sidebar.new-agent") { NewAgentForm() }
    val dismiss: () -> Unit = { form.clear(); onDismiss() }
    val created: () -> Unit = { form.clear(); onCreated() }
    var picked by form::picked
    var name by form::name
    var providers by form::providers
    var providersFailed by remember { mutableStateOf(false) }
    var providersAttempt by remember { mutableIntStateOf(0) }
    var provider by form::provider
    var models by form::models
    var model by form::model
    var efforts by form::efforts
    var effort by form::effort
    var busy by form::busy
    var error by form::error

    LaunchedEffect(providersAttempt) {
        // Listed already: a dialog rebuilt over the user's provider keeps it.
        if (providers != null) return@LaunchedEffect
        providersFailed = false
        val list = actions.providers()
        if (list == null) {
            providersFailed = true
            return@LaunchedEffect
        }
        providers = list
        provider = list.firstOrNull { it == "claude" } ?: list.firstOrNull()
    }
    // The composer's memory (LauncherPrefs): the last model + effort used per provider.
    val uiPrefs = LocalUiPrefsOrNull.current
    var launcherPrefs by form::launcherPrefs
    LaunchedEffect(uiPrefs) { launcherPrefs = uiPrefs?.launcherPrefs?.first() }

    // A real model is always picked (no "Default"): the composer's last one for this provider,
    // else the provider's first. Not again for the inputs it was last picked for: that is a
    // rebuilt dialog (this effect's first run), and the model may be the user's own pick.
    LaunchedEffect(provider, launcherPrefs) {
        val inputs = provider to launcherPrefs
        if (form.modelsFor == inputs) return@LaunchedEffect
        model = null
        models = provider?.let { actions.models(it) }.orEmpty()
        val remembered = provider?.let { launcherPrefs?.models?.get(it) }
        // #201: a remembered model is kept though the list doesn't name it (the list can lag the agent).
        model = remembered?.takeIf { it.isNotBlank() } ?: models.firstOrNull()?.id
        form.modelsFor = inputs
    }
    // Efforts depend on the model. The same rule as the composer (resolveReasoningLevel): the one
    // already picked or remembered, fitted to this model; none picked = none (the agent's own default, #161).
    LaunchedEffect(provider, model) {
        val p = provider
        val m = model
        efforts = if (p != null && m != null) actions.efforts(p, m) else null
        val levels = efforts?.levels.orEmpty()
        effort = resolveReasoningLevel(levels, effort?.takeIf { e -> levels.any { it.id == e } } ?: p?.let { launcherPrefs?.reasoningLevels?.get(it) })
    }
    val effortIds = efforts?.takeIf { it.visible }?.levels.orEmpty()
        .let { if (showReasoningPicker(it)) sortEffortLevelsLowToHigh(it) else emptyList() }
        .map { it.id }

    val character = gallery.getOrNull(picked)
    // An empty name takes the character's: picking Hoot makes an Agent called Hoot.
    val finalName = agentNameTrim(name).ifEmpty { character?.name.orEmpty() }
    val nameError = if (finalName.isEmpty()) null else agentNameError(finalName)
    // No effort picked is allowed (#161): the Agent then starts at the user's last pick, or the agent's own default.
    val canCreate = !busy && provider != null && model != null &&
        finalName.isNotEmpty() && nameError == null

    fun create() {
        if (!canCreate) return
        val p = provider ?: return
        busy = true
        error = null
        scope.launch {
            when (val r = actions.create(finalName, p, model, character?.json, effort?.takeIf { it in effortIds })) {
                is AccountResult.Ok -> created()
                is AccountResult.Failed -> error = r
            }
            busy = false
        }
    }

    // A phone gets a bottom sheet laid out for a narrow screen; wider windows the centred dialog.
    val compact = LocalWindowWidthClass.current == WindowWidthClass.Compact

    val createLabel = if (busy) localized(Str.agentdlg_creating) else localized(Str.agentdlg_create, finalName.ifEmpty { localized(Str.agentdlg_agent) })
    val body: @Composable () -> Unit = {
        // ── Title ──
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(localized(Str.agentdlg_new_title), color = cs.onSurface, fontSize = if (compact) 19.sp else 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text(
                    localized(Str.agentdlg_new_subtitle),
                    color = cs.onSurfaceVariant,
                    fontSize = if (compact) 13.sp else 12.5.sp,
                )
            }
            if (!compact) {
                GhostIconButton(onClick = { if (!busy) dismiss() }, tag = "agents_create_cancel_x") {
                    Icon(Icons.Filled.Close, contentDescription = localized(Str.agentdlg_close), tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
            }
        }
        Spacer(Modifier.height(if (compact) 16.dp else 18.dp))

        // ── Character: live preview + gallery ──
        val grid: @Composable (Modifier) -> Unit = { m ->
            Column(m, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                gallery.withIndex().chunked(5).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { (i, c) ->
                            CharacterTile(c, selected = i == picked, onClick = { picked = i }, modifier = Modifier.weight(1f), compact = compact)
                        }
                        repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        if (compact) {
            // Preview beside its name, then the full-width grid: nothing is squeezed.
            character?.let { CharacterPreview(it, compact = true) }
            Spacer(Modifier.height(14.dp))
            grid(Modifier.fillMaxWidth())
        } else {
            Row(Modifier.padding(end = 8.dp)) {
                character?.let { CharacterPreview(it) }
                Spacer(Modifier.width(18.dp))
                grid(Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(20.dp))

        Column(Modifier.padding(end = if (compact) 0.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 16.dp else 14.dp)) {
            // ── Name ──
            Field(localized(Str.agentdlg_name)) {
                QuietTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    placeholder = character?.name ?: localized(Str.agentdlg_name),
                    isError = nameError != null && name.isNotEmpty(),
                    tag = "agents_create_name",
                    // On a phone the keyboard would cover the gallery before anything is picked.
                    autoFocus = !compact,
                    tall = compact,
                )
                if (nameError != null && name.isNotEmpty()) {
                    Text(agentNameErrorText(nameError), color = cs.error, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }

            // ── Provider ──
            Field(localized(Str.agentdlg_provider)) {
                when {
                    providersFailed -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(localized(Str.agentdlg_providers_failed), color = cs.error, fontSize = 12.5.sp)
                        Spacer(Modifier.width(8.dp))
                        LinkButton(localized(Str.agentdlg_retry), tag = "agents_create_providers_error") { providersAttempt++ }
                    }
                    providers == null -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    providers!!.isEmpty() -> Text(
                        localized(Str.agentdlg_no_provider),
                        color = cs.onSurfaceVariant,
                        fontSize = 12.5.sp,
                        modifier = Modifier.testTag("agents_create_no_provider"),
                    )
                    else -> Segmented(
                        options = providers!!,
                        selected = provider,
                        label = ::agentDisplayName,
                        onSelect = { provider = it },
                        // Six providers don't fit a phone's width: the track scrolls sideways.
                        modifier = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
                        tall = compact,
                    )
                }
            }

            // ── Model + effort (side by side on a wide window, stacked on a phone) ──
            if (provider != null && providers?.isNotEmpty() == true) {
                val modelField: @Composable () -> Unit = {
                    Field(localized(Str.agentdlg_model)) {
                        if (models.isEmpty()) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            ModelMenu(models, model, onSelect = { model = it }, tall = compact)
                        }
                    }
                }
                val effortField: @Composable () -> Unit = {
                    if (effortIds.isNotEmpty()) {
                        val names = EffortNames.mapValues { localized(it.value) }
                        Field(localized(Str.agentdlg_effort)) {
                            Segmented(
                                options = effortIds,
                                selected = effort,
                                label = { names[it] ?: it.replaceFirstChar { c -> c.uppercase() } },
                                onSelect = { effort = it },
                                tagPrefix = "agents_create_effort_",
                                modifier = if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
                                tall = compact,
                            )
                        }
                    }
                }
                if (compact) {
                    modelField()
                    effortField()
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        modelField()
                        effortField()
                    }
                }
            }
            error?.let { Text(agentFailure(it, localized(Str.agentdlg_create_failed)), color = cs.error, fontSize = 12.5.sp, modifier = Modifier.testTag("agents_create_error")) }
        }
        if (!compact) {
            Spacer(Modifier.height(22.dp))
            // ── Footer (the sheet pins its own below the scrolling part) ──
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(localized(Str.agentdlg_hint), color = cs.onSurfaceVariant.copy(alpha = 0.55f), fontSize = 11.sp)
                Spacer(Modifier.weight(1f))
                SecondaryButton(localized(Str.agentdlg_cancel), enabled = !busy, tag = "agents_create_cancel", onClick = dismiss)
                Spacer(Modifier.width(8.dp))
                PrimaryButton(createLabel, enabled = canCreate, tag = "agents_create_confirm", onClick = ::create)
            }
        }
    }

    if (compact) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = dismiss,
            sheetState = sheetState,
            containerColor = cs.surfaceContainerHigh,
        ) {
            // The sheet hands its content unbounded height: without weight(fill = false) this
            // column grows past the screen, never scrolls, and a drag moves the whole sheet instead
            // ("stuck and jumping"). Bounded, it scrolls inside the sheet.
            // No inset padding either: ModalBottomSheet applies the system bars itself, and a
            // second, position-dependent inset makes the content height change as the sheet moves.
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp)
                    .testTag("agents_create_dialog"),
            ) { body() }
            // Always reachable: one thumb-sized action pinned under the scrolling part.
            Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp)) {
                PrimaryButton(createLabel, enabled = canCreate, tag = "agents_create_confirm", onClick = ::create, modifier = Modifier.fillMaxWidth(), tall = true)
            }
        }
    } else {
        Dialog(
            onDismissRequest = { if (!busy) dismiss() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = cs.surfaceContainerHigh,
                border = BorderStroke(1.dp, cs.onSurface.copy(alpha = 0.08f)),
                shadowElevation = 24.dp,
                modifier = Modifier
                    .padding(24.dp)
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .testTag("agents_create_dialog")
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.Escape -> { if (!busy) dismiss(); true }
                            Key.Enter, Key.NumPadEnter -> { create(); true }
                            else -> false
                        }
                    },
            ) {
                Column(Modifier.padding(start = 24.dp, end = 16.dp, top = 18.dp, bottom = 20.dp)) { body() }
            }
        }
    }
}

/** The picked character, large, cycling through its states so you see it come alive. */
@Composable
private fun CharacterPreview(c: GalleryCharacter, compact: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    var step by remember(c) { mutableIntStateOf(0) }
    LaunchedEffect(c) {
        while (true) {
            delay(2400)
            step = (step + 1) % PreviewStates.size
        }
    }
    val (state, captionKey) = PreviewStates[step]
    val caption = localized(captionKey)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val box: @Composable () -> Unit = {
        Box(
            Modifier
                .size(if (compact) 96.dp else 136.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(cs.onSurface.copy(alpha = 0.045f))
                .hoverable(interaction)
                .testTag("agents_create_preview"),
            contentAlignment = Alignment.Center,
        ) {
            AvatarRigView(
                c.rig,
                state = state,
                hovered = hovered,
                level = if (state == "listening" || state == "speaking") 0.55f else 0f,
                size = if (compact) 80 else 112,
            )
        }
    }
    if (compact) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            box()
            Spacer(Modifier.width(16.dp))
            Column {
                Text(c.name, color = cs.onSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text(caption, color = cs.onSurfaceVariant.copy(alpha = 0.7f), fontSize = 12.5.sp)
            }
        }
    } else {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            box()
            Spacer(Modifier.height(8.dp))
            Text(c.name, color = cs.onSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(caption, color = cs.onSurfaceVariant.copy(alpha = 0.7f), fontSize = 11.sp)
        }
    }
}

@Composable
private fun CharacterTile(c: GalleryCharacter, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    selected -> cs.primary.copy(alpha = 0.12f)
                    hovered -> cs.onSurface.copy(alpha = 0.05f)
                    else -> Color.Transparent
                },
            )
            .border(
                if (selected) 1.5.dp else 1.dp,
                if (selected) cs.primary.copy(alpha = 0.7f) else Color.Transparent,
                RoundedCornerShape(10.dp),
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(top = 6.dp, bottom = 5.dp)
            .testTag("agents_create_character_${c.name}"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AvatarRigView(c.rig, state = "idle", hovered = hovered || selected, seed = c.name, size = if (compact) 44 else 40)
        Spacer(Modifier.height(2.dp))
        Text(
            c.name,
            color = if (selected) cs.onSurface else cs.onSurfaceVariant,
            fontSize = 10.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun Field(label: String, content: @Composable () -> Unit) {
    Column {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun QuietTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    isError: Boolean,
    tag: String,
    autoFocus: Boolean = true,
    /** Thumb-sized (touch). */
    tall: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (autoFocus) runCatching { focus.requestFocus() } }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(color = cs.onSurface, fontSize = if (tall) 15.sp else 13.5.sp),
        cursorBrush = SolidColor(cs.primary),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .onFocusChanged { focused = it.isFocused }
            .testTag(tag),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(if (tall) 46.dp else 36.dp)
                    .clip(RoundedCornerShape(if (tall) 10.dp else 8.dp))
                    .background(cs.onSurface.copy(alpha = 0.05f))
                    .border(
                        1.dp,
                        when {
                            isError -> cs.error
                            focused -> cs.primary.copy(alpha = 0.6f)
                            else -> cs.onSurface.copy(alpha = 0.08f)
                        },
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) Text(placeholder, color = cs.onSurfaceVariant.copy(alpha = 0.5f), fontSize = 13.5.sp)
                inner()
            }
        },
    )
}

/** A macOS-style segmented control: one track, the selected segment raised. */
@Composable
private fun Segmented(
    options: List<String>,
    selected: String?,
    label: (String) -> String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    tagPrefix: String = "agents_create_provider_",
    tall: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(cs.onSurface.copy(alpha = 0.06f))
            .padding(2.dp),
    ) {
        options.forEach { o ->
            val on = o == selected
            Box(
                Modifier
                    .height(if (tall) 38.dp else 28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (on) cs.surfaceBright else Color.Transparent)
                    .then(if (on) Modifier.border(0.5.dp, cs.onSurface.copy(alpha = 0.1f), RoundedCornerShape(6.dp)) else Modifier)
                    .clickable { onSelect(o) }
                    .padding(horizontal = if (tall) 14.dp else 11.dp)
                    .testTag("$tagPrefix$o"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(o),
                    color = if (on) cs.onSurface else cs.onSurfaceVariant,
                    fontSize = if (tall) 14.sp else 12.5.sp,
                    fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ModelMenu(models: List<ModelInfo>, selected: String?, onSelect: (String) -> Unit, tall: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val label = models.firstOrNull { it.id == selected }?.displayName ?: selected?.takeIf { it.isNotBlank() } ?: localized(Str.agentdlg_choose_model)
    Box {
        Row(
            Modifier
                .height(if (tall) 42.dp else 32.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(cs.onSurface.copy(alpha = 0.06f))
                .clickable { open = true }
                .padding(start = 11.dp, end = 6.dp)
                .testTag("agents_create_model"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = cs.onSurface, fontSize = if (tall) 14.sp else 12.5.sp, maxLines = 1)
            Icon(Icons.Filled.ExpandMore, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            models.forEach { m ->
                DropdownMenuItem(
                    text = { Text(m.displayName) },
                    onClick = { open = false; onSelect(m.id) },
                    modifier = Modifier.testTag("agents_create_model_${m.id}"),
                )
            }
        }
    }
}

@Composable
private fun PrimaryButton(text: String, enabled: Boolean, tag: String, onClick: () -> Unit, modifier: Modifier = Modifier, tall: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .height(if (tall) 48.dp else 32.dp)
            .clip(RoundedCornerShape(if (tall) 12.dp else 8.dp))
            .background(if (enabled) cs.primary else cs.onSurface.copy(alpha = 0.08f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) cs.onPrimary else cs.onSurfaceVariant.copy(alpha = 0.6f), fontSize = if (tall) 15.sp else 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun SecondaryButton(text: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(cs.onSurface.copy(alpha = 0.06f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = cs.onSurface, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun LinkButton(text: String, tag: String, onClick: () -> Unit) {
    Text(
        text,
        color = MaterialTheme.colorScheme.primary,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 2.dp).testTag(tag),
    )
}

@Composable
private fun GhostIconButton(onClick: () -> Unit, tag: String, content: @Composable () -> Unit) {
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { content() }
}

// ── The smaller Agent dialogs (sidebar menu) ─────────────────────────────────────────────────

/** The shared frame of the small Agent dialogs: title, body, footer; Enter submits, Esc cancels. */
@Composable
private fun AgentSheet(
    title: String,
    subtitle: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
    tag: String,
    maxWidth: Int = 440,
    footer: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = cs.surfaceContainerHigh,
            border = BorderStroke(1.dp, cs.onSurface.copy(alpha = 0.08f)),
            shadowElevation = 24.dp,
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = maxWidth.dp)
                .fillMaxWidth()
                .testTag(tag)
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (e.key) {
                        Key.Escape -> { if (!busy) onDismiss(); true }
                        Key.Enter, Key.NumPadEnter -> { onSubmit(); true }
                        else -> false
                    }
                },
        ) {
            Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 20.dp)) {
                Text(title, color = cs.onSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                subtitle?.let {
                    Spacer(Modifier.height(3.dp))
                    Text(it, color = cs.onSurfaceVariant, fontSize = 12.5.sp)
                }
                Spacer(Modifier.height(16.dp))
                content()
                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    footer()
                }
            }
        }
    }
}

/** "Change character…": the gallery with a live preview; saves the Agent's avatar. */
@Composable
internal fun ChangeCharacterDialog(
    agentId: String,
    agentName: String,
    current: AvatarRig?,
    setAvatar: suspend (id: String, json: String) -> AccountResult<Unit>,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val gallery = remember {
        AvatarRigExamples.mapNotNull { (n, j) -> parseAvatarRig(j)?.let { GalleryCharacter(n, j, it) } }
    }
    var picked by remember { mutableIntStateOf(-1) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<AccountResult.Failed?>(null) }
    val character = gallery.getOrNull(picked)
    fun save() {
        val c = character ?: return
        if (busy) return
        busy = true
        scope.launch {
            when (val r = setAvatar(agentId, c.json)) {
                is AccountResult.Ok -> onDismiss()
                is AccountResult.Failed -> error = r
            }
            busy = false
        }
    }
    AgentSheet(
        title = localized(Str.agentdlg_character_title, agentName),
        subtitle = localized(Str.agentdlg_character_subtitle),
        busy = busy,
        onDismiss = onDismiss,
        onSubmit = ::save,
        tag = "agents_character_dialog",
        maxWidth = 600,
        footer = {
            SecondaryButton(localized(Str.agentdlg_cancel), enabled = !busy, tag = "agents_character_cancel", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            PrimaryButton(
                when {
                    busy -> localized(Str.agentdlg_saving)
                    character != null -> localized(Str.agentdlg_use, character.name)
                    else -> localized(Str.agentdlg_use_character)
                },
                enabled = character != null && !busy, tag = "agents_character_save", onClick = ::save)
        },
    ) {
        Row {
            if (character != null) {
                CharacterPreview(character)
            } else if (current != null) {
                // Nothing picked yet: show the Agent as it looks today.
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(136.dp).clip(RoundedCornerShape(14.dp)).background(cs.onSurface.copy(alpha = 0.045f)),
                        contentAlignment = Alignment.Center,
                    ) { AvatarRigView(current, state = "idle", size = 112) }
                    Spacer(Modifier.height(8.dp))
                    Text(agentName, color = cs.onSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(localized(Str.agentdlg_current), color = cs.onSurfaceVariant.copy(alpha = 0.7f), fontSize = 11.sp)
                }
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                gallery.withIndex().chunked(5).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { (i, c) ->
                            CharacterTile(c, selected = i == picked, onClick = { picked = i }, modifier = Modifier.weight(1f))
                        }
                        repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(agentFailure(it, localized(Str.agentdlg_character_failed, agentName)), color = cs.error, fontSize = 12.5.sp)
        }
    }
}

/** Rename an Agent; its memory follows its id, so nothing else changes. */
@Composable
internal fun RenameAgentDialog(
    agentId: String,
    agentName: String,
    rename: suspend (id: String, name: String) -> AccountResult<Unit>,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var name by remember(agentId) { mutableStateOf(agentName) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<AccountResult.Failed?>(null) }
    val trimmed = agentNameTrim(name)
    val nameError = if (name.isEmpty()) null else agentNameError(name)
    val canRename = !busy && trimmed.isNotEmpty() && nameError == null && trimmed != agentName
    fun submit() {
        if (!canRename) return
        busy = true
        error = null
        scope.launch {
            when (val r = rename(agentId, trimmed)) {
                is AccountResult.Ok -> onDismiss()
                is AccountResult.Failed -> error = r
            }
            busy = false
        }
    }
    AgentSheet(
        title = localized(Str.agentdlg_rename_title, agentName),
        subtitle = localized(Str.agentdlg_rename_subtitle),
        busy = busy,
        onDismiss = onDismiss,
        onSubmit = ::submit,
        tag = "agents_rename_dialog",
        footer = {
            SecondaryButton(localized(Str.agentdlg_cancel), enabled = !busy, tag = "agents_rename_cancel", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            PrimaryButton(localized(Str.agentdlg_rename), enabled = canRename, tag = "agents_rename_confirm", onClick = ::submit)
        },
    ) {
        QuietTextField(
            value = name,
            onValueChange = { name = it; error = null },
            placeholder = agentName,
            isError = nameError != null,
            tag = "agents_rename_name",
        )
        (nameError?.let(::agentNameErrorText) ?: error?.let { agentFailure(it, localized(Str.agentdlg_rename_failed, agentName)) })?.let { Text(it, color = cs.error, fontSize = 11.5.sp, modifier = Modifier.padding(top = 6.dp)) }
    }
}

/** Archive (kill) an Agent, after a confirmation. */
@Composable
internal fun ArchiveAgentDialog(
    agentId: String,
    agentName: String,
    kill: suspend (id: String) -> AccountResult<Unit>,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<AccountResult.Failed?>(null) }
    fun submit() {
        if (busy) return
        busy = true
        scope.launch {
            when (val r = kill(agentId)) {
                is AccountResult.Ok -> onDismiss()
                is AccountResult.Failed -> error = r.copy(message = null)
            }
            busy = false
        }
    }
    AgentSheet(
        title = localized(Str.agentdlg_archive_title, agentName),
        subtitle = localized(Str.agentdlg_archive_subtitle),
        busy = busy,
        onDismiss = onDismiss,
        onSubmit = ::submit,
        tag = "agents_kill_dialog",
        footer = {
            SecondaryButton(localized(Str.agentdlg_cancel), enabled = !busy, tag = "agents_kill_cancel", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            DangerButton(localized(if (busy) Str.agentdlg_archiving else Str.agentdlg_archive), enabled = !busy, tag = "agents_kill_confirm", onClick = ::submit)
        },
    ) {
        error?.let { Text(agentFailure(it, localized(Str.agentdlg_archive_failed, agentName)), color = cs.error, fontSize = 12.5.sp) }
    }
}

@Composable
private fun DangerButton(text: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(cs.error.copy(alpha = if (enabled) 0.9f else 0.3f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = cs.onError, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
