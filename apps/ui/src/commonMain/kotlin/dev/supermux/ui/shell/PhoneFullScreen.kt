package dev.supermux.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.supermux.ui.i18n.Str
import dev.supermux.ui.i18n.localized
import dev.supermux.ui.panes.ExpandEasing
import dev.supermux.ui.panes.PaneExpandState
import dev.supermux.ui.settings.kit.KitGlyphs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How far a swipe down from the top has to go before letting go ends full screen. */
private val ExitPull = 90.dp

/** Past [ExitPull] the page follows the finger less and less, and never springs back past it. */
private val PullSoftFrom = 120.dp

/**
 * The phone's full screen (#192): a slim strip over the page, in the page's tone, holding a grabber. A swipe down on it
 * pulls the page with the finger ([pull], px); let go past [ExitPull] and [onExit] runs, short of it and the page goes
 * back. The page itself keeps every touch of its own: only this strip takes the swipe.
 */
@Composable
internal fun PhoneFullScreenGrabber(pull: Animatable<Float, *>, onExit: () -> Unit) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val exitNow by rememberUpdatedState(onExit)
    val exitPx = with(density) { ExitPull.toPx() }
    val softPx = with(density) { PullSoftFrom.toPx() }
    val exitLabel = localized(Str.browser_full_screen_exit)
    Box(
        Modifier
            .fillMaxWidth()
            .height(18.dp)
            .background(MaterialTheme.colorScheme.surface)
            .semantics {
                contentDescription = exitLabel
                onClick(label = exitLabel) { exitNow(); true }
            }
            .testTag("phone-full-screen-grabber")
            .pointerInput(Unit) {
                var travel = 0f
                detectVerticalDragGestures(
                    onDragStart = { travel = 0f },
                    onVerticalDrag = { change, dy ->
                        change.consume()
                        travel = (travel + dy).coerceAtLeast(0f)
                        val shown = if (travel < softPx) travel else softPx + (travel - softPx) * 0.35f
                        scope.launch { pull.snapTo(shown) }
                    },
                    onDragEnd = {
                        val exit = travel > exitPx
                        if (exit) exitNow()
                        scope.launch { pull.animateTo(0f, tween(PaneExpandState.COLLAPSE_MS, easing = ExpandEasing)) }
                    },
                    onDragCancel = { scope.launch { pull.animateTo(0f, tween(PaneExpandState.COLLAPSE_MS, easing = ExpandEasing)) } },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(width = 36.dp, height = 5.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)))
    }
}

/**
 * Over the page while full screen: "Swipe down to exit full screen" for 2.2 s once it opens, and while the page is being
 * pulled, "Release to exit full screen" fading in as the pull nears [ExitPull].
 */
@Composable
internal fun BoxScope.PhoneFullScreenHint(fullScreen: Boolean, pull: Animatable<Float, *>) {
    val density = LocalDensity.current
    var hint by remember { mutableStateOf(false) }
    LaunchedEffect(fullScreen) {
        hint = fullScreen
        if (fullScreen) {
            delay(2_200)
            hint = false
        }
    }
    val pulling = pull.value > 0f
    val exitPx = with(density) { ExitPull.toPx() }
    if (fullScreen && pulling) {
        val past = pull.value > exitPx
        val turn by animateFloatAsState(if (past) 180f else 0f, tween(200), label = "full-screen-pull") // i18n-ok: animation label
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .graphicsLayer { alpha = (pull.value / exitPx).coerceIn(0f, 1f) }
                .background(Brush.verticalGradient(listOf(MaterialTheme.colorScheme.surface, Color.Transparent)))
                .statusBarsPadding()
                .height(64.dp)
                .testTag("phone-full-screen-pull"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            Icon(KitGlyphs.ChevronDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp).rotate(turn))
            Text(localized(Str.browser_full_screen_release), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    AnimatedVisibility(
        visible = hint && !pulling,
        enter = fadeIn(tween(250)) + slideInVertically(tween(250)) { -with(density) { 6.dp.roundToPx() } },
        exit = fadeOut(tween(250)) + slideOutVertically(tween(250)) { -with(density) { 6.dp.roundToPx() } },
        modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 40.dp),
    ) {
        Text(
            localized(Str.browser_full_screen_swipe),
            fontSize = 13.5.sp,
            color = Color.White,
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xDB141614))
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .testTag("phone-full-screen-hint"),
        )
    }
}
