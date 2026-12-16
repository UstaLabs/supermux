// #183 Channels, the Agent side: where an Agent's details and its rooms open. Approach D (approved 2 Dec): tap the
// Agent's name for its details, like a contact's info in a messenger; a room opens from there or from any card in
// the chat. On a wide window the panel sits beside the chat; on a phone it covers the chat as its own page, with
// back (and the system back) returning to the chat.
package dev.supermux.ui.channels

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.supermux.chat.TimelineItem
import dev.supermux.proto.RoomCard
import dev.supermux.ui.widgets.SwipeBackHandler

/** What is open beside (or over) an Agent's chat. */
sealed interface ChannelsPanel {
    data object Details : ChannelsPanel

    /** A room, scrolled to [highlight] (a message id) when set. */
    data class Room(val roomId: String, val highlight: String? = null, val fromDetails: Boolean = false) : ChannelsPanel
}

/**
 * The Agent side's UI state for the whole app: which panel each Agent's chat shows, and the links from room messages
 * to the chat entries that carry their cards (so "Woke Miso · Miso's chat ›" can jump there).
 */
@Stable
class ChannelsUi(
    /** Settings ▸ Channels (where accounts and rooms are connected). Null where Settings can't be opened. */
    val openSettings: (() -> Unit)? = null,
    /** Settings ▸ Channels with [requestId]'s Agent picker up (a request that belongs to no Agent yet). */
    val openRequest: ((requestId: String) -> Unit)? = null,
    /** Bring [sessionId]'s chat on screen at [entryId], tinted a moment. False when it can't. */
    val revealInChat: (sessionId: String, entryId: String) -> Boolean = { _, _ -> false },
) {
    private val panels = mutableStateMapOf<String, ChannelsPanel>()

    /** Per session: a room card's link keys (event, message, draft, run ids) → the chat entry carrying it. */
    private val links = HashMap<String, Map<String, String>>()

    fun panel(sessionId: String): ChannelsPanel? = panels[sessionId]
    fun openDetails(sessionId: String) { panels[sessionId] = ChannelsPanel.Details }
    fun openRoom(sessionId: String, roomId: String, highlight: String? = null) {
        val fromDetails = panels[sessionId] == ChannelsPanel.Details || (panels[sessionId] as? ChannelsPanel.Room)?.fromDetails == true
        panels[sessionId] = ChannelsPanel.Room(roomId, highlight, fromDetails)
    }

    /** Back from a panel: a room opened from the details returns to them; anything else closes. */
    fun back(sessionId: String) {
        val p = panels[sessionId]
        if (p is ChannelsPanel.Room && p.fromDetails) panels[sessionId] = ChannelsPanel.Details else panels.remove(sessionId)
    }

    fun close(sessionId: String) { panels.remove(sessionId) }

    /** Per room: a draft whose Edit was pressed in the chat, for the room's composer to load once. */
    private val pendingEdits = mutableStateMapOf<String, String>()

    /** Edit on a draft card: open its room with the draft loaded into the composer. */
    fun editDraft(sessionId: String, roomId: String, draftId: String) {
        pendingEdits[roomId] = draftId
        openRoom(sessionId, roomId)
    }

    /** The draft the room's composer should load, consumed once. */
    fun takeDraftEdit(roomId: String): String? = pendingEdits.remove(roomId)
    fun pendingDraftEdit(roomId: String): String? = pendingEdits[roomId]

    /** The chat publishes its room cards' entries (ChatPanel, as the timeline changes). */
    fun indexChat(sessionId: String, items: List<TimelineItem>) {
        val m = HashMap<String, String>()
        for (it in items) {
            val e = (it as? TimelineItem.Msg)?.entry ?: continue
            val c = e.room_card ?: continue
            for (k in linkKeys(c)) if (k !in m) m[k] = e.id
        }
        links[sessionId] = m
    }

    /** The chat entry a room message links to ([RoomMessage.event_id] for a wake, its id or draft for what was sent). */
    fun entryFor(sessionId: String, vararg keys: String?): String? {
        val m = links[sessionId] ?: return null
        return keys.firstNotNullOfOrNull { k -> k?.let { m[it] } }
    }

    companion object {
        fun linkKeys(c: RoomCard): List<String> = buildList {
            c.event_id?.let(::add)
            c.message_id?.let(::add)
            c.draft_id?.let(::add)
            c.run_id?.let(::add)
            addAll(c.message_ids)
        }
    }
}

val LocalChannelsUi = staticCompositionLocalOf<ChannelsUi?> { null }

/** The Agent whose chat is on screen, for its room cards (null in a worker's chat: no cards, plain text). */
data class ChannelsChatSession(val id: String, val name: String)

val LocalChannelsChatSession = androidx.compose.runtime.compositionLocalOf<ChannelsChatSession?> { null }

/** The side panel's width on a wide window (the prototype's 452 px column). */
private val PANEL_WIDTH = 452.dp

/** Below this the chat and a panel don't fit side by side: the panel becomes a page over the chat. */
private val SIDE_BY_SIDE_MIN = 900.dp

/**
 * An Agent's chat with its Channels panel. [chat] is the chat itself; [isAgent] false (a worker session) or no
 * Channels source draws the chat alone, untouched.
 */
@Composable
fun ChannelsChatFrame(
    sessionId: String,
    agentName: String,
    isAgent: Boolean,
    /** The details' line under the name: "Claude · ~/agents/miso". */
    agentSubtitle: String = "",
    modifier: Modifier = Modifier,
    chat: @Composable (Modifier) -> Unit,
) {
    val ui = LocalChannelsUi.current
    val source = LocalChannelsAgentSource.current
    val repo = if (isAgent) androidx.compose.runtime.remember(source, sessionId) { source?.repoFor(sessionId) } else null
    if (ui == null || repo == null) {
        chat(modifier)
        return
    }
    // Fresh when the chat opens, then every 15 s while it is on screen: drafts and requests come and go between
    // frames, and a broker without the channels_* frames still shows them within a moment.
    androidx.compose.runtime.LaunchedEffect(repo) { repo.follow() }
    androidx.compose.runtime.LaunchedEffect(repo) {
        while (true) {
            repo.refresh()
            kotlinx.coroutines.delay(15_000)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalChannelsAgent provides repo,
        LocalChannelsChatSession provides ChannelsChatSession(sessionId, agentName),
    ) {
        ChannelsSplit(sessionId, agentName, agentSubtitle, ui, repo, modifier, chat)
    }
}

@Composable
private fun ChannelsSplit(
    sessionId: String,
    agentName: String,
    agentSubtitle: String,
    ui: ChannelsUi,
    repo: ChannelsAgentRepo,
    modifier: Modifier,
    chat: @Composable (Modifier) -> Unit,
) {
    val panel = ui.panel(sessionId)
    if (panel == null) {
        chat(modifier)
        return
    }
    BoxWithConstraints(modifier) {
        val content: @Composable (Modifier, Boolean) -> Unit = { m, phone ->
            when (panel) {
                ChannelsPanel.Details -> AgentDetailsPanel(
                    sessionId = sessionId, agentName = agentName, subtitle = agentSubtitle, repo = repo, ui = ui, phone = phone, modifier = m,
                )
                is ChannelsPanel.Room -> RoomViewPanel(
                    sessionId = sessionId, agentName = agentName, roomId = panel.roomId, highlight = panel.highlight,
                    backIsBack = panel.fromDetails, repo = repo, ui = ui, phone = phone, modifier = m,
                )
            }
        }
        if (maxWidth >= SIDE_BY_SIDE_MIN) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) { chat(Modifier.fillMaxSize()) }
                Spacer(Modifier.width(6.dp))
                content(Modifier.width(PANEL_WIDTH).fillMaxHeight().padding(bottom = 6.dp, end = 6.dp, top = 6.dp).testTag("channels_side_panel"), false)
            }
        } else {
            Box(Modifier.fillMaxSize()) {
                chat(Modifier.fillMaxSize())
                SwipeBackHandler(onBack = { ui.back(sessionId) })
                content(Modifier.fillMaxSize().testTag("channels_page"), true)
            }
        }
    }
}
