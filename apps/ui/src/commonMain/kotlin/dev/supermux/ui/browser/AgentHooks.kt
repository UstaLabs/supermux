package dev.supermux.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.supermux.state.FleetStore

/**
 * #191: what the shared UI draws when sessions use this device's Browser tabs (the strip, the page layers, a phone's
 * live card, the host that keeps their tabs live). The native apps install it ([BrowserAgentHooks.ui]); the web app
 * never does, so none of it reaches the web bundle: its frames can't run a session's commands.
 */
interface BrowserAgentUi {
    @Composable fun Strip(view: String, touch: Boolean)
    @Composable fun PageLayers(view: String, touch: Boolean)
    @Composable fun LiveCard(sessionId: String?, host: (String) -> String?, onOpen: (String) -> Unit)
    @Composable fun TabsHost(fleet: FleetStore, phone: Boolean)
    /** A pane shows [view] (any window). */
    @Composable fun Shown(view: String)
    /** A session uses [view]: its pane keeps the page running even where it is composed out of sight (a phone's). */
    @Composable fun holds(view: String): Boolean
    fun foreground(on: Boolean)
}

object BrowserAgentHooks {
    var ui: BrowserAgentUi? by mutableStateOf(null)
}
