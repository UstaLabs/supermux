package dev.supermux.ui.browser.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

/** #191: where a session's use of a tab is. */
enum class AgentPhase {
    /** It acts: the strip says "<name> is using this tab · Take over · Stop", the tab glows. */
    Acting,
    /** It asked something ([AgentTab.ask]) and waits for the answer. */
    Waiting,
    /** The person took over (touched the tab, or Take over): its commands fail as paused until Hand back. */
    Paused,
    /** It said it is done ([AgentTabs.release]): the strip says it handed the tab back, then goes. */
    Done,
}

/** What the session is doing now, for the strip: a verb (`click`, `type`, `read`…) and what it acts on. */
data class AgentNow(val verb: String, val target: String = "")

/** The element about to get input, as fractions of the viewport, with the verb and ref drawn on it. */
data class AgentHighlight(val x: Float, val y: Float, val width: Float, val height: Float, val verb: String, val ref: String)

/** A `browser ask` waiting on the tab: [choices] empty means Yes and No. */
data class AgentAsk(val question: String, val choices: List<String>)

/** One tab a session uses: Compose state the tab's strip, glow, cursor, highlight and ask prompt draw from. */
@Stable
class AgentTab(val view: String, sessionId: String, sessionName: String) {
    var sessionId: String by mutableStateOf(sessionId)
    var sessionName: String by mutableStateOf(sessionName)
    var phase: AgentPhase by mutableStateOf(AgentPhase.Acting)
    var now: AgentNow? by mutableStateOf(null)
    var highlight: AgentHighlight? by mutableStateOf(null)
    /** The session's cursor, fractions of the viewport; null before its first element. */
    var cursorX: Float? by mutableStateOf(null)
    var cursorY: Float? by mutableStateOf(null)
    var ask: AgentAsk? by mutableStateOf(null)
    internal var answer: CompletableDeferred<Int?>? = null
}

/**
 * #191: every tab a session uses on this device, by view id, and what the person does about it: take over, hand back,
 * Stop, answer an ask. [onStop] tells the broker (it refuses the session there until the person's next message to it).
 */
@Stable
class AgentTabs(private val onStop: (view: String, session: String) -> Unit = { _, _ -> }) {
    val tabs = mutableStateMapOf<String, AgentTab>()

    /** A session's command starts on [view]: its tab, made or taken over from another session. */
    fun begin(view: String, sessionId: String, sessionName: String): AgentTab {
        val tab = tabs[view]
        if (tab != null && tab.sessionId == sessionId) {
            tab.sessionName = sessionName
            if (tab.phase == AgentPhase.Done) tab.phase = AgentPhase.Acting
            return tab
        }
        if (tab != null && tab.phase == AgentPhase.Paused) return tab
        return AgentTab(view, sessionId, sessionName).also { tabs[view] = it }
    }

    /** The person took the tab (a touch, a key, or Take over). */
    fun takeOver(view: String) {
        val tab = tabs[view] ?: return
        if (tab.phase == AgentPhase.Done) return
        tab.phase = AgentPhase.Paused
        tab.highlight = null
    }

    fun handBack(view: String) {
        val tab = tabs[view] ?: return
        if (tab.phase == AgentPhase.Paused) tab.phase = AgentPhase.Acting
    }

    /** Stop: the session's hold on [view] ends now; what it waits on fails. */
    fun stop(view: String) {
        val tab = tabs.remove(view) ?: return
        tab.answer?.complete(null)
        onStop(view, tab.sessionId)
    }

    /** The person answered the ask on [view] with choice [index] (for Yes/No: 0 Yes, 1 No). */
    fun answer(view: String, index: Int) {
        val tab = tabs[view] ?: return
        tab.answer?.complete(index)
    }

    /** The session is done with [view]: the strip says so, and the tab is the person's again. */
    fun release(view: String) {
        val tab = tabs[view] ?: return
        tab.phase = AgentPhase.Done
        tab.highlight = null
        tab.ask = null
    }

    /** The strip of a released tab has been seen: it goes. */
    fun forget(view: String) {
        if (tabs[view]?.phase == AgentPhase.Done) tabs.remove(view)
    }

    /** What each tab is doing, for the broker's `browser tabs`. */
    fun states(): Map<String, String> = tabs.mapValues { (_, t) ->
        when (t.phase) {
            AgentPhase.Acting -> "acting"
            AgentPhase.Waiting -> "waiting"
            AgentPhase.Paused -> "paused"
            AgentPhase.Done -> "idle"
        }
    }
}
