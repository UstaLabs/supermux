// #169: Settings › Providers & accounts › Import sessions — the broker calls the page makes, in one holder (the same
// shape as [WorktreesSettingsActions]): a `null` answer is "couldn't ask", never "nothing to import".
package dev.supermux.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import dev.supermux.net.ImportResultDto
import dev.supermux.net.ImportableSessionsDto
import dev.supermux.state.FleetStore
import dev.supermux.state.HostStore

/** The agents whose conversations can be imported, in the page's order (the broker refuses any other). */
internal val IMPORT_AGENTS = listOf("claude", "codex", "opencode", "antigravity", "grok")

@Immutable
class ImportSessionsActions(
    /** [agent]'s conversations that can be imported; [days] 0 = every one, however old. */
    val list: suspend (agent: String, days: Int) -> ImportableSessionsDto? = { _, _ -> null },
    /** Imports the ids the last list of [agent] offered: one result each. */
    val import: suspend (agent: String, ids: List<String>) -> List<ImportResultDto>? = { _, _ -> null },
)

/** [ImportSessionsActions] against the fleet's ACTIVE machine. */
@Composable
fun rememberImportSessionsActions(fleet: FleetStore): ImportSessionsActions = remember(fleet) {
    ImportSessionsActions(
        list = { agent, days -> fleet.importableSessions(agent, days) },
        import = { agent, ids -> fleet.importSessions(agent, ids) },
    )
}

/** [ImportSessionsActions] against one paired machine — desktop's wiring. */
@Composable
fun rememberImportSessionsActions(host: HostStore): ImportSessionsActions = remember(host) {
    ImportSessionsActions(
        list = { agent, days -> host.importableSessions(agent, days) },
        import = { agent, ids -> host.importSessions(agent, ids) },
    )
}
