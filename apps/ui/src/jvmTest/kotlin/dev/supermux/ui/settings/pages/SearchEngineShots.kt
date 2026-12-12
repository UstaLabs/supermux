package dev.supermux.ui.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.supermux.net.SearchEngineSetting
import dev.supermux.net.TelemetryState
import dev.supermux.ui.adaptive.LocalPointerAvailable
import dev.supermux.ui.adaptive.LocalWindowWidthClass
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.platform.FakePlatform
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.settings.SystemSettingsActions
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * #196: Settings › Privacy's search engine row and its sheet. A no-op unless SHOTS_DIR is set:
 * SHOTS_DIR=/tmp/shots ./gradlew :ui:jvmTest --tests '*SearchEngineShots*'
 */
@OptIn(ExperimentalTestApi::class)
class SearchEngineShots {
    private class Shot(val name: String, val theme: AppearanceMode, val width: Dp, val phone: Boolean, val sheet: Boolean, val custom: Boolean = false, val engine: String = "duckduckgo")

    @Test fun shots() {
        val dir = System.getenv("SHOTS_DIR")?.let(::File) ?: return
        dir.mkdirs()
        val shots = listOf(
            Shot("search-row-dark", AppearanceMode.DARK, 760.dp, phone = false, sheet = false),
            Shot("search-sheet-dark", AppearanceMode.DARK, 760.dp, phone = false, sheet = true),
            Shot("search-custom-light", AppearanceMode.LIGHT, 760.dp, phone = false, sheet = true, custom = true),
            Shot("search-sheet-phone-light", AppearanceMode.LIGHT, 390.dp, phone = true, sheet = true),
            Shot("search-row-custom-light", AppearanceMode.LIGHT, 760.dp, phone = false, sheet = false, engine = "https://search.example.org/find?q=%s"),
        )
        for (shot in shots) runComposeUiTest {
            setContent {
                CompositionLocalProvider(
                    LocalPlatform provides FakePlatform(),
                    LocalWindowWidthClass provides if (shot.phone) WindowWidthClass.Compact else WindowWidthClass.Expanded,
                    LocalPointerAvailable provides !shot.phone,
                ) {
                    SupermuxTheme(appearance = shot.theme) {
                        Box(Modifier.size(shot.width, 760.dp).background(MaterialTheme.colorScheme.surface)) {
                            PrivacyLabsPage(
                                SystemSettingsActions(
                                    getTelemetry = { TelemetryState(enabled = true) },
                                    getSearchEngine = { SearchEngineSetting(engine = shot.engine) },
                                    setSearchEngine = { SearchEngineSetting(engine = it) },
                                ),
                            )
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("browser_search_engine").fetchSemanticsNodes().isNotEmpty() }
            if (shot.sheet) {
                onNodeWithTag("browser_search_engine").performScrollTo().performClick()
                waitForIdle()
            }
            if (shot.custom) {
                onNodeWithTag("browser_search_custom").performClick()
                onNodeWithTag("browser_search_template").performTextInput("https://search.example.org/find?q=%s")
                waitForIdle()
            }
            save(dir, shot.name)
        }
    }

    private fun ComposeUiTest.save(dir: File, name: String) {
        val roots = onAllNodes(isRoot())
        val n = roots.fetchSemanticsNodes().size
        ImageIO.write(roots[0].captureToImage().toAwtImage(), "png", File(dir, "$name.png"))
        if (n > 1) ImageIO.write(roots[n - 1].captureToImage().toAwtImage(), "png", File(dir, "$name-popup.png"))
    }
}
