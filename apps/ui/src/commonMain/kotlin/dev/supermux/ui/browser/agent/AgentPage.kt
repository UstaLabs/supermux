package dev.supermux.ui.browser.agent

import androidx.compose.ui.graphics.ImageBitmap
import dev.supermux.webview.LoadingState
import dev.supermux.webview.WebViewPhase
import dev.supermux.webview.WebViewState

/**
 * #191: one Browser tab as a session's commands see it: run the agent script, send input, picture it, navigate. The
 * real one wraps the tab's [WebViewState]; tests use a fake.
 */
interface AgentPage {
    /** A live engine holds the page: commands can run. */
    val live: Boolean
    val url: String?
    val title: String?
    val loading: Boolean

    /** [script] in a world of its own; null when the engine has none ([evaluatePage] then). */
    suspend fun evaluateIsolated(script: String): String?
    suspend fun evaluatePage(script: String): String?

    /** Real input; false where the engine can only script it. */
    suspend fun pointer(fx: Float, fy: Float, button: Int, clicks: Int): Boolean
    suspend fun text(text: String): Boolean
    suspend fun key(key: String, modifiers: Int): Boolean

    suspend fun screenshot(): ImageBitmap?

    fun load(url: String)
    fun back()
    fun forward()
    fun reload()
}

/** A Browser tab's page ([dev.supermux.ui.browser.BrowserTabPage.state]) as an [AgentPage]. */
class WebViewAgentPage(private val state: WebViewState) : AgentPage {
    /**
     * An engine holds the page: Live, or Activating (leased, not painted yet). A tab a phone keeps for a session off
     * screen is never painted (iOS paints only what is in a window) and still runs its page and the session's script.
     */
    override val live: Boolean get() = state.phase == WebViewPhase.Live || state.phase == WebViewPhase.Activating
    override val url: String? get() = state.url
    override val title: String? get() = state.title
    override val loading: Boolean get() = state.loading is LoadingState.Loading
    override suspend fun evaluateIsolated(script: String): String? = state.navigator.evaluateIsolated(script)
    override suspend fun evaluatePage(script: String): String? = state.navigator.evaluatePage(script)
    override suspend fun pointer(fx: Float, fy: Float, button: Int, clicks: Int): Boolean = state.navigator.inputPointer(fx, fy, button, clicks)
    override suspend fun text(text: String): Boolean = state.navigator.inputText(text)
    override suspend fun key(key: String, modifiers: Int): Boolean = state.navigator.inputKey(key, modifiers)
    override suspend fun screenshot(): ImageBitmap? = state.navigator.screenshot()
    override fun load(url: String) = state.navigator.load(url)
    override fun back() = state.navigator.back()
    override fun forward() = state.navigator.forward()
    override fun reload() = state.navigator.reload()
}
