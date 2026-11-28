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

/** Claude Code only for now; the broker refuses an agent it can't import from yet. */
internal const val IMPORT_AGENT = "claude"

@Immutable
class ImportSessionsActions(
    /** The conversations that can be imported; [days] 0 = every one, however old. */
    val list: suspend (days: Int) -> ImportableSessionsDto? = { null },
    /** Imports the ids the last list offered: one result each. */
    val import: suspend (ids: List<String>) -> List<ImportResultDto>? = { null },
)

/** [ImportSessionsActions] against the fleet's ACTIVE machine. */
@Composable
fun rememberImportSessionsActions(fleet: FleetStore): ImportSessionsActions = remember(fleet) {
    ImportSessionsActions(
        list = { fleet.importableSessions(IMPORT_AGENT, it) },
        import = { fleet.importSessions(IMPORT_AGENT, it) },
    )
}

/** [ImportSessionsActions] against one paired machine — desktop's wiring. */
@Composable
fun rememberImportSessionsActions(host: HostStore): ImportSessionsActions = remember(host) {
    ImportSessionsActions(
        list = { host.importableSessions(IMPORT_AGENT, it) },
        import = { host.importSessions(IMPORT_AGENT, it) },
    )
}
