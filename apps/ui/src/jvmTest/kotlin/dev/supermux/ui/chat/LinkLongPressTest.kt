package dev.supermux.ui.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import dev.supermux.ui.browser.LocalOpenLink
import dev.supermux.ui.platform.FakePlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #199: a tap on a chat link opens the built-in Browser (the chat's [LocalOpenLink]); a LONG press opens the device's
 * own browser (`Platform.openUrl`: ACTION_VIEW on Android, UIApplication.open on iOS).
 */
@OptIn(ExperimentalTestApi::class)
class LinkLongPressTest {
    private val md = "[Vite](https://vitejs.dev/) is a build tool"

    @Test fun aTapOnALinkStillOpensTheBuiltInBrowser() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        setPlatformContent(platform = platform) {
            CompositionLocalProvider(LocalOpenLink provides { url: String -> inApp += url }) {
                LinkSelectionContainer { MarkdownBody(md) }
            }
        }
        onNodeWithText("Vite", substring = true).performTouchInput { click(Offset(8f, height / 2f)) }; waitForIdle()
        assertEquals(listOf("https://vitejs.dev/"), inApp)
        assertTrue(platform.openedUrls.isEmpty())
    }

    @Test fun aLongPressOnALinkOpensTheSystemBrowser() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        setPlatformContent(platform = platform) {
            CompositionLocalProvider(LocalOpenLink provides { url: String -> inApp += url }) {
                LinkSelectionContainer { MarkdownBody(md) }
            }
        }
        onNodeWithText("Vite", substring = true).performTouchInput { longClick(Offset(8f, height / 2f)) }; waitForIdle()
        assertEquals(listOf("https://vitejs.dev/"), platform.openedUrls)
        assertTrue(inApp.isEmpty(), "the built-in Browser must not open as well: $inApp")
    }

    @Test fun aLongPressOnALinkOutsideASelectionContainerOpensTheSystemBrowserToo() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        setPlatformContent(platform = platform) {
            CompositionLocalProvider(LocalOpenLink provides { url: String -> inApp += url }) { MarkdownBody(md) }
        }
        onNodeWithText("Vite", substring = true).performTouchInput { longClick(Offset(8f, height / 2f)) }; waitForIdle()
        assertEquals(listOf("https://vitejs.dev/"), platform.openedUrls)
        assertTrue(inApp.isEmpty(), "the built-in Browser must not open as well: $inApp")
    }

    @Test fun aLongPressOnPlainTextOpensNothing() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        setPlatformContent(platform = platform) {
            CompositionLocalProvider(LocalOpenLink provides { url: String -> inApp += url }) {
                LinkSelectionContainer { MarkdownBody(md) }
            }
        }
        onNodeWithText("Vite", substring = true).performTouchInput { longClick(Offset(width - 8f, height / 2f)) }; waitForIdle()
        assertTrue(platform.openedUrls.isEmpty())
        assertTrue(inApp.isEmpty())
    }

    @Test fun aMouseClickIsUntouched() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        setPlatformContent(platform = platform) {
            CompositionLocalProvider(LocalOpenLink provides { url: String -> inApp += url }) {
                LinkSelectionContainer { MarkdownBody(md) }
            }
        }
        onNodeWithText("Vite", substring = true).performMouseInput { click(Offset(8f, height / 2f)) }; waitForIdle()
        assertEquals(listOf("https://vitejs.dev/"), inApp)
        assertTrue(platform.openedUrls.isEmpty())
    }

    @Test fun aLongPressOnAnImageLinkOpensTheSystemBrowser() = runComposeUiTest {
        val inApp = mutableListOf<String>()
        val platform = FakePlatform()
        val image = dev.supermux.ui.MdBlock.Image(alt = "diagram", url = "https://example.com/d.png")
        setPlatformContent(platform = platform) {
            MarkdownImageLinkLine(image, loadFailed = true) { url -> inApp += url }
        }
        onNodeWithText("diagram", substring = true).performTouchInput { longClick(Offset(width / 2f, height / 2f)) }; waitForIdle()
        assertEquals(listOf("https://example.com/d.png"), platform.openedUrls)
        assertTrue(inApp.isEmpty())
    }
}
