package dev.supermux.ui.settings.channels

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.setPlatformContent
import dev.supermux.ui.i18n.AppLanguage
import dev.supermux.ui.i18n.ProvideAppLanguage
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.settings.SettingsHub
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Settings ▸ Channels in the real Settings hub, every page, wide and phone, light and dark, English and Turkish: for
 * the side-by-side with the approved prototype. A no-op unless SHOTS_DIR is set:
 *   SHOTS_DIR=/tmp/shots ./gradlew :ui:jvmTest --tests '*ChannelsShots*'
 */
@OptIn(ExperimentalTestApi::class)
class ChannelsShots {
    private class Page(val name: String, val sub: String?, val drive: ComposeUiTest.() -> Unit = {})

    private val pages = listOf(
        Page("1-list", null),
        Page("2-account-own", "account:a_c1"),
        Page("3-account-business", "account:a_c2"),
        Page("4-room-own-number", "room:a_c1:r7"),
        Page("5-room-schedule", "room:a_c1:r2"),
        Page("6-add-service", "add"),
        Page("7-add-how", "add") {
            onNodeWithTag("channels_svc_whatsapp").performClick()
            waitForIdle()
            onNodeWithTag("channels_how_whatsapplinked").performClick()
            waitForIdle()
        },
        Page("8-add-qr", "add") {
            onNodeWithTag("channels_svc_whatsapp").performClick()
            waitForIdle()
            onNodeWithTag("channels_how_whatsapplinked").performClick()
            onNodeWithTag("channels_add_continue").performClick()
            waitForIdle()
        },
        Page("9-add-bot", "add") {
            onNodeWithTag("channels_svc_telegram").performClick()
            waitForIdle()
            onNodeWithTag("channels_how_telegrambot").performClick()
            onNodeWithTag("channels_add_continue").performClick()
            waitForIdle()
        },
        Page("10-pick", "add:a_c6") {
            waitForIdle()
            onNodeWithText("Annem").performClick()
            onNodeWithText("Bisiklet Grubu").performClick()
            waitForIdle()
        },
        Page("11-empty", null),
    )

    @Test fun shots() {
        val dir = System.getenv("SHOTS_DIR")?.let(::File) ?: return
        dir.mkdirs()
        for (lang in listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH)) {
            // Read the catalogs first: the provider otherwise loads them after the first frame, and a shot may come
            // before that.
            kotlinx.coroutines.runBlocking { dev.supermux.ui.i18n.preloadCatalogs(lang) }
            for ((form, theme) in listOf("wide" to AppearanceMode.DARK, "wide" to AppearanceMode.LIGHT, "phone" to AppearanceMode.LIGHT)) {
                for (p in pages) {
                    // The Turkish pick step drives by English names, so only the routes without driving run in Turkish.
                    if (lang == AppLanguage.TURKISH && p.name == "10-pick") continue
                    val phone = form == "phone"
                    runDesktopComposeUiTest(width = if (phone) 400 else 1180, height = if (phone) 1400 else 1250) {
                        val repo = if (p.name == "11-empty") FakeChannelsRepository(dev.supermux.proto.ChannelsSnapshot()) else FakeChannelsRepository(scanAfterSec = 0)
                        var sub by mutableStateOf(p.sub)
                        setPlatformContent(widthClass = if (phone) WindowWidthClass.Compact else WindowWidthClass.Expanded, pointer = !phone) {
                            // Inside the theme: SupermuxTheme provides the stored language (System) itself.
                            SupermuxTheme(appearance = theme) {
                                ProvideAppLanguage(lang) {
                                    Box(Modifier.size(if (phone) 400.dp else 1180.dp, if (phone) 1400.dp else 1250.dp)) {
                                        SettingsHub(
                                            section = SettingsSection.Channels,
                                            sub = sub,
                                            onSectionChange = {},
                                            onBack = {},
                                            onPlaceChange = { _, s -> sub = s },
                                        ) { place, scope ->
                                            ChannelsSettings(
                                                repo, place.sub,
                                                onOpen = { scope.onOpen(SettingsPlace(SettingsSection.Channels, it)) },
                                                onBack = scope.onClose,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        waitForIdle()
                        p.drive(this)
                        mainClock.advanceTimeBy(500)
                        waitForIdle()
                        val img = onRoot().captureToImage().toAwtImage()
                        ImageIO.write(img, "png", File(dir, "${lang.tag ?: "sys"}-$form-${theme.name.lowercase()}-${p.name}.png"))
                    }
                }
            }
        }
    }
}
