package dev.supermux.webview

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import dev.supermux.webview.engine.WebEngineFactory
import dev.supermux.webview.runtime.ImageCodec
import dev.supermux.webview.runtime.RuntimeConfig
import dev.supermux.webview.runtime.SnapshotCodec
import dev.supermux.webview.runtime.TestCodec
import dev.supermux.webview.runtime.WebViewRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlin.time.Duration
import androidx.compose.ui.test.v2.runComposeUiTest as composeUiTest

internal const val TIMEOUT = 5_000L

/** The dispatcher of the [runWebViewTest] under way: its composition's, which its [testRuntime]s run on. */
@Volatile
private var testMain: TestDispatcher? = null

/**
 * `runComposeUiTest` (v2) with one standard test dispatcher for the composition and every [testRuntime] it makes
 * (#166). The test framework delivers input, and pumps that dispatcher, on the test thread as well as the UI thread,
 * one at a time; a runtime on `Dispatchers.Main` (the Swing EDT) ran beside them instead, so a click, or a view's own
 * coroutine, could reach the pool or an engine while the runtime's work did on the EDT. On the composition's dispatcher
 * every coroutine of the views and of the runtime runs when the test pumps frames, serialized, as on the app's one main
 * thread, and the runtime's timeouts follow the test's clock as its [RuntimeConfig.clock] already did.
 */
@OptIn(ExperimentalTestApi::class)
internal fun runWebViewTest(testTimeout: Duration? = null, block: suspend ComposeUiTest.() -> Unit) {
    val main = StandardTestDispatcher()
    val outer = testMain
    testMain = main
    try {
        if (testTimeout == null) composeUiTest(effectContext = main, block = block)
        else composeUiTest(effectContext = main, testTimeout = testTimeout, block = block)
    } finally {
        testMain = outer
    }
}

/**
 * A runtime on the test's virtual clock, so hidden and settle times are deterministic. Its scope is cancelled when the
 * test ends, so nothing it started outlives the test.
 *
 * Its snapshots are real JPEGs, but by default ([TestCodec]) coded on the UI thread, at once: a test that waits for a
 * snapshot or a cover needs no more than it did when snapshots were kept as they were taken. [SnapshotCodec] codes them
 * off the UI thread, as apps do.
 */
@OptIn(ExperimentalTestApi::class)
internal suspend fun ComposeUiTest.testRuntime(
    factory: WebEngineFactory,
    maxLive: Int = 4,
    maxIdle: Int = 0,
    hiddenReleaseMillis: Long = 600_000,
    snapshotCacheBytes: Long = 64L shl 20,
    decodedSnapshotBytes: Long = 64L shl 20,
    codec: ImageCodec = TestCodec(),
): WebViewRuntime {
    val main = checkNotNull(testMain) { "a test runtime runs on its test's dispatcher: run the test with runWebViewTest" }
    val scope = CoroutineScope(SupervisorJob() + main)
    currentCoroutineContext().job.invokeOnCompletion { scope.cancel() }
    return WebViewRuntime(
        RuntimeConfig(
            maxLive = maxLive,
            maxIdle = maxIdle,
            snapshotCacheBytes = snapshotCacheBytes,
            decodedSnapshotBytes = decodedSnapshotBytes,
            hiddenReleaseMillis = hiddenReleaseMillis,
            factory = factory,
            scope = scope,
            clock = { mainClock.currentTime },
        ),
    ).also { it.snapshots.codec = codec }
}
