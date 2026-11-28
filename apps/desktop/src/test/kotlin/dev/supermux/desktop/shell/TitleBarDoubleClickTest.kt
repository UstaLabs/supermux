package dev.supermux.desktop.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.Frame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TitleBarDoubleClickTest {

    @Test
    fun macFollowsAppleActionOnDoubleClickAsJbrDoes() {
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.macAction(null), "unset: zoom")
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.macAction("Maximize"))
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.macAction("Fill"))
        assertEquals(TitleBarAction.Minimise, TitleBarDoubleClick.macAction("Minimize\n"))
        assertEquals(TitleBarAction.None, TitleBarDoubleClick.macAction("None"))
    }

    @Test
    fun linuxFollowsGnomeAndKde() {
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.gnomeAction("'toggle-maximize'"))
        assertEquals(TitleBarAction.Minimise, TitleBarDoubleClick.gnomeAction("'minimize'"))
        assertEquals(TitleBarAction.None, TitleBarDoubleClick.gnomeAction("'none'"))
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.gnomeAction(null), "no gsettings: maximise")
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.kdeAction("Maximize"))
        assertEquals(TitleBarAction.Minimise, TitleBarDoubleClick.kdeAction("Minimize"))
        assertEquals(TitleBarAction.None, TitleBarDoubleClick.kdeAction("Shade"))
        assertEquals(TitleBarAction.ToggleMaximise, TitleBarDoubleClick.kdeAction(null))
    }

    @Test
    fun actionsDriveTheFrame() {
        val f = object : WindowControlTarget {
            override var extendedState = Frame.NORMAL
            override fun requestClose() = Unit
        }
        TitleBarDoubleClick.apply(TitleBarAction.ToggleMaximise, f)
        assertEquals(Frame.MAXIMIZED_BOTH, f.extendedState)
        TitleBarDoubleClick.apply(TitleBarAction.ToggleMaximise, f)
        assertEquals(Frame.NORMAL, f.extendedState)
        TitleBarDoubleClick.apply(TitleBarAction.None, f)
        assertEquals(Frame.NORMAL, f.extendedState)
        TitleBarDoubleClick.apply(TitleBarAction.Minimise, f)
        assertEquals(Frame.ICONIFIED, f.extendedState)
    }

    @Test
    fun onlyEmptyBandChromeIsOurs() {
        val r = MacChromeRegions()
        r.set("strip", Rect(0f, 0f, 100f, 32f), hole = false)
        r.set("tabs", Rect(100f, 0f, 200f, 32f), hole = true)
        assertFalse(TitleBarDoubleClick.hits(Offset(50f, 10f), 32f, r), "a drag region: the native path's")
        assertFalse(TitleBarDoubleClick.hits(Offset(150f, 10f), 32f, r), "a hole keeps its own double-click")
        assertTrue(TitleBarDoubleClick.hits(Offset(250f, 10f), 32f, r))
        assertFalse(TitleBarDoubleClick.hits(Offset(250f, 40f), 32f, r), "below the band")
    }

    @Test
    fun aDoubleClickOnEmptyBandFiresButNotOnAButtonOrBelow() = runComposeUiTest {
        val regions = MacChromeRegions()
        var fired = 0
        var buttonClicks = 0
        setContent {
            CompositionLocalProvider(LocalMacWindowChrome provides regions) {
                Box(Modifier.size(400.dp, 200.dp).titleBarDoubleClick(regions, 32.dp) { fired++ }) {
                    Column {
                        Row {
                            Box(Modifier.size(100.dp, 32.dp).clickable { buttonClicks++ }.testTag("button"))
                            Box(Modifier.size(100.dp, 32.dp).macTitleBarDragRegion("strip"))
                            Box(Modifier.size(100.dp, 32.dp).macTitleBarNoDragRegion("tabs"))
                        }
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
        }
        waitForIdle()
        onRoot().performMouseInput { doubleClick(Offset(350f, 16f)) }
        waitForIdle()
        assertEquals(1, fired, "empty band")
        onRoot().performMouseInput { doubleClick(Offset(50f, 16f)) }
        waitForIdle()
        assertEquals(1, fired, "the button consumed it")
        assertEquals(2, buttonClicks)
        onRoot().performMouseInput { doubleClick(Offset(150f, 16f)) }
        onRoot().performMouseInput { doubleClick(Offset(250f, 16f)) }
        onRoot().performMouseInput { doubleClick(Offset(350f, 100f)) }
        waitForIdle()
        assertEquals(1, fired, "drag region, hole and below the band are not ours")
    }
}
