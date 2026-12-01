// #169: Settings › Providers & accounts › Import sessions. The machine's Claude Code or Codex conversations, grouped by
// folder, newest first, each with a checkbox; "Import N sessions" brings the picked ones in. Ahmet's rule (2026-11-28): no
// options. An import is always a copy in the conversation's own folder (the original stays the terminal's), and the
// session waits asleep, with its history in the chat, until its first message.
package dev.supermux.ui.settings.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.net.ImportResultDto
import dev.supermux.net.ImportableSessionDto
import dev.supermux.ui.i18n.Plurals
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.i18n.localizedPlural
import dev.supermux.ui.i18n.timeAgoText
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.settings.IMPORT_AGENTS
import dev.supermux.ui.settings.IMPORT_SUB
import dev.supermux.ui.settings.ImportSessionsActions
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.kit.KitButtons
import dev.supermux.ui.settings.kit.KitCheckbox
import dev.supermux.ui.settings.kit.KitGhostButton
import dev.supermux.ui.settings.kit.KitItem
import dev.supermux.ui.settings.kit.KitItemList
import dev.supermux.ui.settings.kit.KitMachineScope
import dev.supermux.ui.settings.kit.KitNote
import dev.supermux.ui.settings.kit.KitOptions
import dev.supermux.ui.settings.kit.KitOfflineNote
import dev.supermux.ui.settings.kit.KitPage
import dev.supermux.ui.settings.kit.KitTextAction
import dev.supermux.ui.settings.kit.currentMachineOnline
import dev.supermux.ui.settings.kit.kitColors
import dev.supermux.ui.settings.localizedSettingsTitle
import dev.supermux.util.timeAgo
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** The list's load: a failure is never "nothing to import". */
internal sealed interface ImportLoad {
    data object Loading : ImportLoad
    data object Error : ImportLoad
    data class Ready(val sessions: List<ImportableSessionDto>) : ImportLoad
}

/** How many days the list starts with; "Show older ones too" lifts it. */
internal const val IMPORT_RECENT_DAYS = 30

/** The page. [onBack] returns to Providers & accounts. */
@Composable
fun ImportSessionsPage(
    actions: ImportSessionsActions,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    KitPage(
        localizedSettingsTitle(SettingsPlace(SettingsSection.Providers, IMPORT_SUB)),
        modifier,
        scope = { KitMachineScope() },
        lede = localized(Str.import_lede, providerMachine()),
        backLabel = localized(Str.import_back),
        onBack = onBack,
        tag = "import_sessions_page",
    ) {
        if (!currentMachineOnline()) KitOfflineNote() else ImportList(actions)
    }
}

/** The conversations grouped by folder, the folder with the newest one first (the list comes newest first). */
internal fun groupByFolder(sessions: List<ImportableSessionDto>): List<Pair<String, List<ImportableSessionDto>>> =
    sessions.groupBy { it.cwd }.toList()

@Composable
private fun ImportList(actions: ImportSessionsActions) {
    val c = kitColors()
    val scope = rememberCoroutineScope()
    val couldntReach = pagesCouldntReach()
    var agent by remember { mutableStateOf(IMPORT_AGENTS.first()) }
    var days by remember { mutableIntStateOf(IMPORT_RECENT_DAYS) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var load by remember { mutableStateOf<ImportLoad>(ImportLoad.Loading) }
    val picked = remember { mutableStateListOf<String>() }
    var importing by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf<List<ImportResultDto>?>(null) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(agent, days, reloadKey) {
        if (load !is ImportLoad.Ready) load = ImportLoad.Loading
        val answer = actions.list(agent, days)
        load = if (answer == null) ImportLoad.Error else ImportLoad.Ready(answer.sessions)
        val offered = answer?.sessions?.map { it.id }?.toSet().orEmpty()
        picked.retainAll(offered)
    }

    fun runImport() {
        val ids = picked.toList()
        if (ids.isEmpty() || importing) return
        importing = true
        failed = false
        scope.launch {
            val results = actions.import(agent, ids)
            importing = false
            if (results == null) {
                failed = true
            } else {
                done = results
                picked.removeAll(results.filter { it.ok }.map { it.id })
                reloadKey++
            }
        }
    }

    KitOptions(
        IMPORT_AGENTS,
        selected = agent,
        onSelect = {
            // Another agent's list: nothing picked, no earlier outcome, the recent ones first.
            agent = it
            picked.clear()
            done = null
            failed = false
            days = IMPORT_RECENT_DAYS
            load = ImportLoad.Loading
        },
        label = ::providerName,
        modifier = Modifier.padding(bottom = 6.dp),
        tag = { "import_agent_$it" },
    )

    done?.let { results ->
        val ok = results.count { it.ok }
        if (ok > 0) KitNote(localizedPlural(Plurals.import_done, ok, ok), Modifier.testTag("import_done"))
        val titles = (load as? ImportLoad.Ready)?.sessions?.associate { it.id to it.title }.orEmpty()
        results.filter { !it.ok }.forEach { r ->
            Text(
                localized(Str.import_failed_one, titles[r.id] ?: r.id, r.error.orEmpty()),
                fontSize = 12.sp,
                color = c.danger,
                modifier = Modifier.padding(top = 6.dp).testTag("import_failed_${r.id}"),
            )
        }
    }
    if (failed) Text(localized(Str.import_failed), fontSize = 12.sp, color = c.danger, modifier = Modifier.padding(top = 6.dp).testTag("import_failed"))

    when (val s = load) {
        ImportLoad.Loading -> KitNote(localized(Str.import_loading), Modifier.testTag("import_loading"))
        ImportLoad.Error -> Column(Modifier.testTag("import_load_error")) {
            KitNote(couldntReach)
            KitTextAction(localized(Str.settings_pages_try_again), onClick = { reloadKey++ }, modifier = Modifier.testTag("import_retry"))
        }
        is ImportLoad.Ready -> {
            if (s.sessions.isEmpty()) {
                KitNote(localized(if (days > 0) Str.import_none_recent else Str.import_none), Modifier.testTag("import_empty"))
            } else {
                // Above the list, not under it: a machine can have hundreds of conversations (#169's e2e).
                KitButtons {
                    KitGhostButton(
                        if (importing) localized(Str.import_importing) else localizedPlural(Plurals.import_button, picked.size, picked.size),
                        onClick = { runImport() },
                        enabled = picked.isNotEmpty() && !importing,
                        modifier = Modifier.testTag("import_button"),
                    )
                }
                val now = Clock.System.now().toEpochMilliseconds()
                for ((folder, items) in groupByFolder(s.sessions)) {
                    val allPicked = items.all { it.id in picked }
                    FolderHead(
                        folder,
                        action = localized(if (allPicked) Str.import_select_none else Str.import_select_all),
                        onAction = {
                            if (allPicked) picked.removeAll(items.map { it.id })
                            else items.forEach { if (it.id !in picked) picked.add(it.id) }
                        },
                    )
                    KitItemList(Modifier.testTag("import_folder")) {
                        for (item in items) {
                            val on = item.id in picked
                            val toggle = { if (on) picked.remove(item.id) else picked.add(item.id); Unit }
                            KitItem(
                                item.title,
                                Modifier.testTag("import_item_${item.id}"),
                                subtitle = importSubtitle(item, now),
                                onClick = toggle,
                                trailing = {
                                    KitCheckbox(
                                        checked = on,
                                        onCheckedChange = { toggle() },
                                        label = item.title,
                                        modifier = Modifier.testTag("import_check_${item.id}"),
                                    )
                                },
                            )
                        }
                    }
                }
            }
            if (days > 0) {
                KitTextAction(
                    localized(Str.import_show_older),
                    onClick = { days = 0 },
                    modifier = Modifier.padding(top = 10.dp).testTag("import_show_older"),
                )
            }
        }
    }
}

/** A folder's head: its path as it is (a path is never uppercased, unlike a section head) and Select all / none. */
@Composable
private fun FolderHead(path: String, action: String, onAction: () -> Unit) {
    val c = kitColors()
    Row(
        Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 2.dp).testTag("import_folder_head"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            path,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = c.dim,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        KitTextAction(action, onClick = onAction, modifier = Modifier.testTag("import_select_folder"))
    }
}

/** "2 h ago · fix/upload · open in a terminal now". */
@Composable
private fun importSubtitle(item: ImportableSessionDto, now: Long): String = listOfNotNull(
    timeAgoText(timeAgo(now, item.updatedAt)),
    item.gitBranch?.takeIf { it.isNotBlank() && it != "HEAD" },
    if (item.live) localized(Str.import_open_in_terminal) else null,
).joinToString(" · ")
