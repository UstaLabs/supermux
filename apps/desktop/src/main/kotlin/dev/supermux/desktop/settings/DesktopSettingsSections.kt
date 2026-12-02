// Desktop's slot wiring for the shared `SettingsHub` (cluster E1).
//
// The hub itself is `dev.supermux.ui.settings.SettingsHub` — rail + detail here, index + push on a
// compact window. This file is only "which composable is section X on desktop, and how does it
// reach the store": every screen keeps the exact suspend lambdas the old desktop hub handed it, so
// E2–E6 can delete one branch at a time as each screen becomes shared.
package dev.supermux.desktop.settings

import androidx.compose.runtime.Composable
import dev.supermux.state.HostStore
import dev.supermux.ui.accounts.rememberAccountsActions
import dev.supermux.ui.nav.SettingsSection
import dev.supermux.ui.platform.LocalPlatform
import dev.supermux.ui.settings.MachineSub
import dev.supermux.ui.settings.SettingsPlace
import dev.supermux.ui.settings.GLOSSARY_SUB
import dev.supermux.ui.settings.IMPORT_SUB
import dev.supermux.ui.settings.rememberImportSessionsActions
import dev.supermux.ui.settings.pages.ImportSessionsPage
import dev.supermux.ui.settings.pages.NotificationsPage
import dev.supermux.ui.settings.pages.rememberNotificationSettingsActions
import dev.supermux.ui.settings.pages.CodingPage
import dev.supermux.ui.settings.pages.GeneralPage
import dev.supermux.ui.settings.pages.GlossaryPage
import dev.supermux.ui.settings.pages.MachinePage
import dev.supermux.ui.settings.pages.rememberMachineChats
import dev.supermux.ui.settings.kit.LocalSettingsMachines
import dev.supermux.ui.settings.pages.KeyboardShortcutsPage
import dev.supermux.ui.settings.pages.MemoryPage
import dev.supermux.ui.settings.pages.PrivacyLabsPage
import dev.supermux.ui.settings.pages.ProviderDetailPage
import dev.supermux.ui.settings.pages.ProvidersPage
import dev.supermux.ui.settings.pages.rememberProvidersState
import dev.supermux.ui.settings.pages.VoicePage
import dev.supermux.ui.settings.pages.WorktreesPage
import dev.supermux.ui.settings.pages.rememberVoiceSettingsActions
import dev.supermux.ui.settings.rememberAgentSettingsActions
import dev.supermux.ui.settings.pages.rememberCuratorSettingsActions
import dev.supermux.ui.settings.rememberDevicesSettingsActions
import dev.supermux.ui.settings.rememberProxiesSettingsActions
import dev.supermux.ui.settings.rememberCodeIntelligenceActions
import dev.supermux.ui.settings.rememberGitHostingActions
import dev.supermux.ui.settings.rememberSystemSettingsActions
import dev.supermux.ui.settings.rememberWorktreesSettingsActions
import dev.supermux.ui.settings.SettingsSlotScope
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.usage.rememberUsageActions

/**
 * Renders [place]'s desktop screen against [host]. Called from the hub's `content` slot.
 *
 * #97, the same mapping as `FleetSettingsSection`: every section is its page, the machine page carries the
 * machine's own parts; accounts live on each provider's page, and Git hosting is Coding's `github` anchor.
 */
@Composable
fun DesktopSettingsSection(
    place: SettingsPlace,
    scope: SettingsSlotScope,
    host: HostStore,
) {
    when (place.section) {
        SettingsSection.General -> GeneralPage(
            // Desktop opens dark when nobody has chosen — the same fallback `Main.kt` applies (spec §10.6).
            defaultAppearance = AppearanceMode.DARK,
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.Notifications -> NotificationsPage(
            actions = rememberNotificationSettingsActions(host),
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.Channels -> dev.supermux.ui.settings.channels.ChannelsSettings(
            repo = dev.supermux.ui.settings.channels.rememberChannelsRepository(host, dev.supermux.ui.settings.kit.currentMachineName()),
            sub = place.sub,
            onOpen = { scope.onOpen(SettingsPlace(SettingsSection.Channels, it)) },
            onBack = scope.onClose,
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.KeyboardShortcuts -> KeyboardShortcutsPage(
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.Providers -> {
            val agents = rememberAgentSettingsActions(host)
            val accounts = rememberAccountsActions(host)
            // Above the list and the provider pages, so a login or an install keeps going between them.
            val providers = rememberProvidersState(agents)
            when (val agent = place.sub) {
                null -> ProvidersPage(
                    providers,
                    accounts,
                    onOpenProvider = { scope.onOpen(SettingsPlace(SettingsSection.Providers, it)) },
                    anchor = place.anchor,
                    onAnchorShown = scope.onAnchorShown,
                    onOpenImport = { scope.onOpen(SettingsPlace(SettingsSection.Providers, IMPORT_SUB)) },
                )
                IMPORT_SUB -> ImportSessionsPage(rememberImportSessionsActions(host), onBack = scope.onClose)
                else -> ProviderDetailPage(agent, providers, agents, accounts, onBack = scope.onClose)
            }
        }
        SettingsSection.Voice -> {
            val voice = rememberVoiceSettingsActions(host)
            if (place.sub == GLOSSARY_SUB) {
                GlossaryPage(voice, onBack = scope.onClose)
            } else {
                VoicePage(
                    actions = voice,
                    anchor = place.anchor,
                    onAnchorShown = scope.onAnchorShown,
                    onOpenSub = { scope.onOpen(SettingsPlace(SettingsSection.Voice, it)) },
                )
            }
        }
        SettingsSection.Coding -> CodingPage(
            forges = rememberGitHostingActions(host),
            lsp = rememberCodeIntelligenceActions(host),
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.Memory -> MemoryPage(
            actions = rememberCuratorSettingsActions(host),
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        SettingsSection.PrivacyLabs -> PrivacyLabsPage(
            system = rememberSystemSettingsActions(host),
            anchor = place.anchor,
            onAnchorShown = scope.onAnchorShown,
        )
        // `Machine/computer` (the "This computer" card) and the machine page itself: this computer's own page
        // carries its hosting under While you're away; another machine's page has one line there instead.
        SettingsSection.Machine -> {
            val hosting = if (
                LocalPlatform.current.caps.localBroker &&
                (place.sub == MachineSub.COMPUTER || LocalSettingsMachines.current?.current?.local != false)
            ) {
                rememberThisComputerHosting()
            } else {
                null
            }
            if (place.sub == MachineSub.WORKTREES) {
                // The machine's Worktrees page: on this computer, quiet while it isn't hosting.
                WorktreesPage(rememberWorktreesSettingsActions(host), onBack = scope.onClose, hosting = hosting)
            } else {
                MachinePage(
                    system = rememberSystemSettingsActions(host),
                    chats = rememberMachineChats(host),
                    hosting = hosting,
                    devices = rememberDevicesSettingsActions(host),
                    links = rememberProxiesSettingsActions(host),
                    worktrees = rememberWorktreesSettingsActions(host),
                    usage = rememberUsageActions(host),
                    onOpenUsage = scope.onOpenUsage,
                    onOpenWorktrees = { scope.onOpen(SettingsPlace(SettingsSection.Machine, MachineSub.WORKTREES)) },
                    anchor = place.anchor,
                    onAnchorShown = scope.onAnchorShown,
                )
            }
        }
    }
}
