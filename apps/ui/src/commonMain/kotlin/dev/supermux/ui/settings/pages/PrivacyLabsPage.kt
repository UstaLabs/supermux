// Privacy & labs (#97 spec §2.2, §10.5): the machine's anonymous usage statistics (the switch, its lock reason, the
// events it sent and the document listing every field — TELEMETRY.md at the repo root), and, where the platform has
// one, the experimental assistant overlay with its permission walk. Mixed: Privacy is the machine's, Labs this
// device's, and each section head says whose it is.
package dev.supermux.ui.settings.pages

import androidx.compose.runtime.collectAsState
import dev.supermux.ui.browser.permissionKindName
import dev.supermux.ui.browser.rememberSitePermissions
import dev.supermux.ui.browser.siteName
import dev.supermux.ui.platform.PageDevice
import dev.supermux.ui.settings.kit.KitRow
import dev.supermux.browser.SearchEngine
import dev.supermux.browser.isSearchTemplate
import dev.supermux.ui.settings.kit.KitGlyphs
import dev.supermux.ui.settings.kit.KitItem
import dev.supermux.ui.settings.kit.KitItemList
import dev.supermux.ui.settings.kit.KitTextField
import dev.supermux.ui.settings.kit.KitValueRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import dev.supermux.ui.settings.kit.KitToggle
import dev.supermux.webview.PermissionKind
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.net.TelemetryState
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.platform.AssistantOverlayHost
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.prefs.LocalUiPrefs
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.SystemSettingsActions
import dev.supermux.ui.settings.kit.KitButtons
import dev.supermux.ui.settings.kit.KitGhostButton
import dev.supermux.ui.settings.kit.KitMixedScope
import dev.supermux.ui.settings.kit.KitNote
import dev.supermux.ui.settings.kit.KitOfflineNote
import dev.supermux.ui.settings.kit.KitPage
import dev.supermux.ui.settings.kit.KitSectionHead
import dev.supermux.ui.settings.kit.KitSheet
import dev.supermux.ui.settings.kit.KitTextAction
import dev.supermux.ui.settings.kit.KitToggleRow
import dev.supermux.ui.settings.kit.LocalSettingsMachines
import dev.supermux.ui.settings.kit.currentMachineOnline
import dev.supermux.ui.settings.kit.kitAnchor
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.theme.MonoFontFamily
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.settings.localizedSettingsTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Every event and field supermux sends, opened by "What we send". */
const val TELEMETRY_DOC_URL = "https://github.com/UstaLabs/supermux/blob/main/TELEMETRY.md"

private val prettyJson = Json { prettyPrint = true }

/**
 * Why the switch can't be used, or null when it can. Says where, never how: the environment variables that lock it
 * are named in TELEMETRY.md, not on the page (spec §6).
 */
@Composable
internal fun telemetryLockedReason(state: TelemetryState): String? {
    val machine = LocalSettingsMachines.current?.current?.name
    return when (state.source) {
        "env" -> if (machine != null) {
            localized(Str.settings_privacy_off_on, machine)
        } else {
            localized(Str.settings_privacy_off_on_this_machine)
        }
        "build" -> localized(Str.settings_privacy_test_build)
        else -> null
    }
}

@Composable
fun PrivacyLabsPage(
    system: SystemSettingsActions,
    modifier: Modifier = Modifier,
    anchor: String? = null,
    onAnchorShown: () -> Unit = {},
) {
    val caps = LocalPlatform.current.caps
    KitPage(
        localizedSettingsTitle(SettingsPlace(SettingsSection.PrivacyLabs), labs = caps.assistantOverlay),
        modifier,
        scope = { KitMixedScope() },
        anchor = anchor,
        onAnchorShown = onAnchorShown,
        tag = "privacy_settings_screen",
    ) {
        KitSectionHead(localized(Str.settings_privacy_title), note = pagesMachineNote())
        if (!currentMachineOnline()) KitOfflineNote() else TelemetryRows(system)
        // #196: where the Browser bar searches: the user's, kept on the machine's broker, so every device follows it.
        SearchEngineRows(system)
        // This device's answers to websites in Browser tabs (#157): where pages ask through the app at all.
        if (LocalPlatform.current.page !== PageDevice.None) {
            KitSectionHead(localized(Str.site_permissions_title), Modifier.kitAnchor("site-permissions"), note = pagesDeviceNote())
            SitePermissionRows()
        }
        if (caps.assistantOverlay) {
            LocalPlatform.current.assistantOverlay?.let { host ->
                KitSectionHead(localized(Str.settings_privacy_labs), note = pagesDeviceNote())
                AssistantOverlayRows(host)
            }
        }
    }
}

/** The usage-statistics switch, its buttons and the recent-events sheet, for the machine Settings is about. */
@Composable
private fun TelemetryRows(actions: SystemSettingsActions) {
    val c = kitColors()
    val scope = rememberCoroutineScope()
    val platform = LocalPlatform.current
    val machineName = LocalSettingsMachines.current?.current?.name
    val changeFailed = localized(Str.settings_privacy_change_failed)
    val machineId = LocalSettingsMachines.current?.current?.id
    var state by remember(machineId) { mutableStateOf<TelemetryState?>(null) }
    var failed by remember(machineId) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var recent by remember { mutableStateOf<List<JsonObject>?>(null) }

    LaunchedEffect(machineId, attempt) {
        failed = false
        val got = actions.getTelemetry()
        state = got
        failed = got == null
    }

    if (failed) {
        KitNote(pagesCouldntReach(), Modifier.testTag("privacy_telemetry_failed"))
        KitTextAction(localized(Str.settings_pages_try_again), onClick = { attempt++ }, modifier = Modifier.padding(top = 4.dp))
        return
    }
    val s = state ?: return
    val locked = telemetryLockedReason(s)
    KitToggleRow(
        label = localized(Str.settings_privacy_send_stats),
        checked = s.enabled,
        onCheckedChange = { on ->
            saving = true
            error = null
            scope.launch {
                val next = actions.setTelemetry(on)
                if (next != null) state = next else error = changeFailed
                saving = false
            }
        },
        modifier = Modifier.kitAnchor("telemetry").testTag("system_telemetry_switch"),
        description = locked ?: localized(Str.settings_privacy_send_stats_description),
        enabled = locked == null && !saving,
    )
    error?.let { Text(it, fontSize = 12.sp, color = c.danger, modifier = Modifier.padding(top = 6.dp)) }
    KitButtons {
        KitGhostButton(
            localized(Str.settings_privacy_recent_events),
            onClick = { scope.launch { recent = actions.getTelemetryRecent()?.events ?: emptyList() } },
            modifier = Modifier.testTag("system_telemetry_recent"),
        )
        KitGhostButton(
            localized(Str.settings_privacy_what_we_send),
            onClick = { platform.openUrl(TELEMETRY_DOC_URL) },
            modifier = Modifier.testTag("system_telemetry_doc"),
        )
    }

    recent?.let { events ->
        KitSheet(
            title = localized(Str.settings_privacy_recent_events),
            onDismiss = { recent = null },
            description = if (machineName != null) {
                localized(Str.settings_privacy_recent_description, machineName)
            } else {
                localized(Str.settings_privacy_recent_description_this_machine)
            },
            tag = "system_telemetry_recent_dialog",
            buttons = { KitGhostButton(localized(Str.settings_pages_close), onClick = { recent = null }) },
        ) {
            Column(
                Modifier.padding(top = 12.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (events.isEmpty()) Text(localized(Str.settings_privacy_nothing_yet), fontSize = 12.5.sp, color = c.dim)
                for (e in events) {
                    val sent = (e["sent"] as? JsonPrimitive)?.booleanOrNull == true
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(localized(if (sent) Str.settings_privacy_sent else Str.settings_privacy_queued), fontSize = 11.5.sp, color = c.faint)
                        Text(
                            prettyJson.encodeToString(JsonElement.serializer(), JsonObject(e - "sent")),
                            fontFamily = MonoFontFamily,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = c.text,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The assistant overlay switch (#62, experimental): the default Agent floating over other apps. Turning it on walks
 * through the two permissions it needs, in context: "Display over other apps" (a system page; the switch turns on
 * once you come back with it allowed) and the mic for hold-to-talk (asked, never required: tap-to-chat works
 * without it).
 */
@Composable
private fun AssistantOverlayRows(host: AssistantOverlayHost) {
    val prefs = LocalUiPrefs.current
    val scope = rememberCoroutineScope()
    val on by prefs.assistantOverlay.collectAsState(false)
    var waiting by remember { mutableStateOf(false) }
    // The system page has no result: look again until it is allowed (or the switch is let go).
    LaunchedEffect(waiting) {
        while (waiting) {
            delay(600)
            if (host.canDrawOverOtherApps()) {
                waiting = false
                host.requestMic()
                prefs.putAssistantOverlay(true)
            }
        }
    }
    Column(Modifier.testTag("appearance_overlay_row")) {
        KitToggleRow(
            label = localized(Str.settings_privacy_overlay),
            checked = on || waiting,
            onCheckedChange = { want ->
                when {
                    !want -> {
                        waiting = false
                        scope.launch { prefs.putAssistantOverlay(false) }
                    }
                    host.canDrawOverOtherApps() -> scope.launch {
                        host.requestMic()
                        prefs.putAssistantOverlay(true)
                    }
                    else -> {
                        waiting = true
                        host.openPermissionPage()
                    }
                }
            },
            modifier = Modifier.kitAnchor("assistant-overlay").testTag("appearance_overlay_switch"),
            description = localized(Str.settings_privacy_overlay_description),
            badge = localized(Str.settings_privacy_experimental),
        )
        if (waiting) {
            KitNote(localized(Str.settings_privacy_overlay_allow))
            KitTextAction(
                localized(Str.settings_privacy_overlay_open_again),
                onClick = { host.openPermissionPage() },
                modifier = Modifier.testTag("appearance_overlay_allow"),
            )
        }
        if (on) {
            val screen by prefs.assistantOverlayScreen.collectAsState(true)
            KitToggleRow(
                label = localized(Str.settings_privacy_overlay_screen),
                checked = screen,
                onCheckedChange = { scope.launch { prefs.putAssistantOverlayScreen(it) } },
                modifier = Modifier.testTag("appearance_overlay_screen_switch"),
                description = host.screenNote,
                indent = true,
            )
            host.moreSettings?.invoke()
        }
    }
}

/** Every site's answers on this device, each changeable or forgotten, and Forget all. */
@Composable
private fun SitePermissionRows() {
    val sites = rememberSitePermissions()
    val decisions by sites.decisions.collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    KitNote(localized(Str.site_permissions_hint))
    if (decisions.isEmpty()) {
        KitNote(localized(Str.site_permissions_empty), Modifier.testTag("site_permissions_empty"))
        return
    }
    for (d in decisions.sortedWith(compareBy({ it.origin }, { it.kind }))) {
        KitRow(
            label = siteName(d.origin),
            description = "${permissionKindName(d.kind)} · ${localized(if (d.allow) Str.site_allowed else Str.site_blocked)}",
            modifier = Modifier.testTag("site_permission_${siteName(d.origin)}_${d.kind}"),
        ) {
            KitToggle(
                checked = d.allow,
                onCheckedChange = { allow -> scope.launch { sites.decide(d.origin, setOfNotNull(kindOf(d.kind)), allow) } },
                label = permissionKindName(d.kind),
            )
            KitTextAction(localized(Str.site_forget), { scope.launch { sites.forget(d.origin, d.kind) } })
        }
    }
    KitButtons {
        KitGhostButton(
            localized(Str.site_forget_all),
            onClick = { scope.launch { sites.forgetAll() } },
            modifier = Modifier.testTag("site_permissions_forget_all"),
            destructive = true,
        )
    }
}

/** The Browser bar's search engine (#196): a row naming it, and a sheet to pick a preset or type a custom address. */
@Composable
private fun SearchEngineRows(system: SystemSettingsActions) {
    val scope = rememberCoroutineScope()
    val machineId = LocalSettingsMachines.current?.current?.id
    var engine by remember(machineId) { mutableStateOf<SearchEngine?>(null) }
    var picking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val online = currentMachineOnline()
    LaunchedEffect(machineId, online) { if (online) engine = system.getSearchEngine()?.let { SearchEngine.of(it.engine) } }
    val head = @Composable {
        KitSectionHead(localized(Str.browser_search_title), Modifier.kitAnchor("search-engine"), note = pagesMachineNote())
    }
    // Offline, the page's first section already says so once; this one waits until the machine is back.
    if (!online) return
    // An older broker has no such setting: its Browser tabs search Google, and there is nothing to change here.
    val current = engine ?: return
    head()
    val customName = localized(Str.browser_search_custom)
    fun name(e: SearchEngine) = when (e) {
        is SearchEngine.Preset -> e.label
        is SearchEngine.Custom -> customName
    }
    val failed = localized(Str.browser_search_failed)
    val invalid = localized(Str.browser_search_custom_invalid, "%s") // i18n-ok: the placeholder itself
    fun save(id: String, done: () -> Unit) {
        scope.launch {
            val answer = system.setSearchEngine(id)
            when {
                answer == null -> error = failed
                answer.refused -> error = invalid
                else -> {
                    engine = SearchEngine.of(answer.engine)
                    error = null
                    done()
                }
            }
        }
    }
    KitNote(localized(Str.browser_search_hint))
    KitValueRow(
        localized(Str.browser_search_default),
        name(current),
        modifier = Modifier.testTag("browser_search_engine"),
        description = (current as? SearchEngine.Custom)?.template,
        onClick = { error = null; picking = true },
    )
    if (error != null && !picking) KitNote(error!!, Modifier.testTag("browser_search_error"))
    if (!picking) return
    var custom by remember { mutableStateOf(current is SearchEngine.Custom) }
    var template by remember { mutableStateOf((current as? SearchEngine.Custom)?.template.orEmpty()) }
    KitSheet(
        localized(Str.browser_search_title),
        onDismiss = { picking = false },
        description = localized(Str.browser_search_hint),
        tag = "browser_search_sheet",
        buttons = {
            KitGhostButton(localized(Str.browser_search_cancel), { picking = false }, Modifier.testTag("browser_search_cancel"))
            if (custom) KitGhostButton(
                localized(Str.browser_search_save),
                {
                    if (isSearchTemplate(template)) save(template.trim()) { picking = false } else error = invalid
                },
                Modifier.testTag("browser_search_save"),
            )
        },
    ) {
        KitItemList(Modifier.padding(top = 12.dp)) {
            for (p in SearchEngine.Preset.entries) {
                KitItem(
                    p.label,
                    Modifier.testTag("browser_search_${p.id}"),
                    onClick = { save(p.id) { picking = false } },
                    chevron = false,
                    role = Role.RadioButton,
                    trailing = { if (!custom && current == p) KitCheckMark() },
                )
            }
            KitItem(
                customName,
                Modifier.testTag("browser_search_custom"),
                onClick = { custom = true; error = null },
                chevron = false,
                role = Role.RadioButton,
                trailing = { if (custom) KitCheckMark() },
            )
        }
        if (custom) {
            KitTextField(
                template,
                { template = it; error = null },
                Modifier.padding(top = 10.dp),
                label = localized(Str.browser_search_custom_address),
                placeholder = "https://example.com/search?q=%s", // i18n-ok: an address, not words
                mono = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                onSubmit = { if (isSearchTemplate(template)) save(template.trim()) { picking = false } else error = invalid },
                fieldTag = "browser_search_template",
            )
            KitNote(localized(Str.browser_search_custom_hint, "%s", "https://example.com/search?q=%s")) // i18n-ok: placeholders
        }
        error?.let { KitNote(it, Modifier.testTag("browser_search_error")) }
    }
}

@Composable
private fun KitCheckMark() {
    androidx.compose.material3.Icon(KitGlyphs.Check, contentDescription = null, tint = kitColors().accent, modifier = Modifier.size(16.dp))
}

private fun kindOf(name: String): PermissionKind? = PermissionKind.entries.firstOrNull { it.name == name }
