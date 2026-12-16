package dev.supermux.ui.browser.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.supermux.proto.ViewDto
import dev.supermux.state.FleetStore
import dev.supermux.ui.browser.BrowserPane
import dev.supermux.ui.browser.rememberBrowserActions

/**
 * #191: which Browser tabs a pane shows now (any window), by view id with a count: a tab a session uses but no pane
 * shows is kept live by [AgentTabsHost] instead.
 */
object ShownBrowserTabs {
    internal val counts = mutableStateMapOf<String, Int>()

    @Composable
    fun Register(view: String) {
        DisposableEffect(view) {
            counts[view] = (counts[view] ?: 0) + 1
            onDispose { counts[view] = (counts[view] ?: 1) - 1; if ((counts[view] ?: 0) <= 0) counts.remove(view) }
        }
    }
}

/**
 * #191: keeps live every tab a session is using that no pane shows: one it just opened in a workspace you aren't
 * looking at, or one you left for another screen on a phone. Such a tab is composed here, measured at a usual size and
 * never placed, as a desktop keeps tabs in the back ([dev.supermux.ui.browser.KeepBrowserTabsLive]): its page keeps
 * running until the session is done with it. Phones hold at most [PHONE_PINS] this way (their engine pool is small).
 * The app going to the background still pauses them: that is the OS's. Composed once per process ([BrowserAgents.claimHost]).
 */
@Composable
fun AgentTabsHost(fleet: FleetStore, phone: Boolean) {
    val owner = remember { Any() }
    DisposableEffect(owner) { onDispose { BrowserAgents.releaseHost(owner) } }
    if (!BrowserAgents.claimHost(owner)) return
    val stores by fleet.hostStores.collectAsState()
    // Observed: a tab a session just opened reaches the workspaces after the session's hold on it.
    val workspaces by fleet.workspaces.collectAsState()
    val held = BrowserAgents.tabs.tabs.keys.toList()
    val shown = ShownBrowserTabs.counts.keys
    // Each held tab's view, its workspace, and the store that workspace is on.
    val hosted = held.filter { it !in shown }.mapNotNull { id ->
        val w = workspaces.firstOrNull { ws -> ws.views.any { it.id == id && it.kind == "browser" } } ?: return@mapNotNull null
        val store = stores.firstOrNull { st -> st.workspaces.value.any { it.id == w.id } } ?: return@mapNotNull null
        Triple(w.views.first { it.id == id }, w.id, store)
    }.take(if (phone) PHONE_PINS else DESKTOP_PINS)
    Layout(
        content = {
            hosted.forEach { (view: ViewDto, workspaceId: String, store) ->
                key(view.id) { BrowserPane(view, workspaceId, rememberBrowserActions(store), Modifier, keepRunning = true, preload = true) }
            }
        },
        measurePolicy = { measurables, _ ->
            val w = (if (phone) 390.dp else 1280.dp).roundToPx()
            val h = (if (phone) 760.dp else 800.dp).roundToPx()
            measurables.forEach { it.measure(Constraints.fixed(w, h)) }
            layout(0, 0) {}
        },
    )
}

/** A phone's engine pool holds 4 live pages: at most 2 of them are tabs sessions use and no screen shows. */
const val PHONE_PINS = 2
private const val DESKTOP_PINS = 8
