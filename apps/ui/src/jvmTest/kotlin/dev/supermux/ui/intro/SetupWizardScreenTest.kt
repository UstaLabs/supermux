package dev.supermux.ui.intro

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.supermux.net.AddDeviceResponse
import dev.supermux.net.AgentInstallStatus
import dev.supermux.net.DeviceDto
import dev.supermux.net.ForgeConnectionsResponse
import dev.supermux.ui.adaptive.WindowWidthClass
import dev.supermux.ui.chat.setPlatformContent
import dev.supermux.ui.platform.FakePlatform
import dev.supermux.ui.settings.AgentSettingsActions
import dev.supermux.ui.settings.AgentSettingsScreen
import dev.supermux.ui.settings.DevicesSettingsActions
import dev.supermux.ui.settings.GitHostingActions
import dev.supermux.ui.theme.AppearanceMode
import dev.supermux.ui.theme.SupermuxTheme
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * The first-run [SetupWizardScreen] — the port of the Vue `SetupView` flow.
 *
 * Covers the stepper contract (labels in the header, Back hidden on step 0, Start→Next), the
 * Agents gate, the footer-less Done step and its finish→create handoff including the inline
 * failure. The phone step has its own suite ([SetupPhoneStepTest]); here it is only walked
 * through.
 */
@OptIn(ExperimentalTestApi::class)
class SetupWizardScreenTest {

    private fun agents(statuses: List<AgentInstallStatus>) =
        AgentSettingsActions(agentStatuses = { statuses })

    private fun forges() = GitHostingActions(forgesLoad = { ForgeConnectionsResponse() })

    private fun devices(
        mints: AtomicInteger = AtomicInteger(0),
        revoked: MutableList<String> = CopyOnWriteArrayList(),
    ) = DevicesSettingsActions(
        devicesLoad = { listOf(DeviceDto(name = "phone", last_seen_at = null)) },
        deviceAdd = { name -> AddDeviceResponse(url = "https://broker.test/pair/x", name = name).also { mints.incrementAndGet() } },
        deviceRevoke = { name -> revoked.add(name); true },
    )

    private val authedAgent = listOf(AgentInstallStatus(kind = "claude", installed = true, authed = true))
    private val unauthedAgent = listOf(AgentInstallStatus(kind = "claude", installed = true, authed = false))

    private fun ComposeUiTest.wizard(
        statuses: List<AgentInstallStatus> = authedAgent,
        onFinish: suspend () -> Boolean = { true },
        onCreateFirstSession: () -> Unit = {},
        onImportSessions: (() -> Unit)? = null,
        devicesActions: DevicesSettingsActions = devices(),
        agentsActions: AgentSettingsActions = agents(statuses),
        content: @Composable () -> Unit = {
            SetupWizardScreen(
                agents = agentsActions,
                forges = forges(),
                devices = devicesActions,
                onFinish = onFinish,
                onCreateFirstSession = onCreateFirstSession,
                onImportSessions = onImportSessions,
                // The app scope the host must supply: nothing here cancels it when the wizard goes.
                scope = remember { CoroutineScope(Dispatchers.Unconfined) },
            )
        },
    ) = setPlatformContent(
        platform = FakePlatform(),
        pointer = true,
        widthClass = WindowWidthClass.Expanded,
    ) {
        SupermuxTheme(appearance = AppearanceMode.DARK) { content() }
    }

    private fun ComposeUiTest.eventually(timeoutMillis: Long = 5_000, block: () -> Unit) =
        waitUntil(timeoutMillis = timeoutMillis) {
            try {
                block()
                true
            } catch (_: Throwable) {
                false
            }
        }

    /** Click Next/Start until [step] is on screen (the header is the step's own witness). */
    private fun ComposeUiTest.advanceTo(step: Int) {
        repeat(step) {
            eventually { onNodeWithTag("setup_next").assertIsEnabled() }
            onNodeWithTag("setup_next").performClick()
            waitForIdle()
        }
    }

    @Test fun welcome_starts_the_flow_with_no_back() = runComposeUiTest {
        wizard()
        waitForIdle()
        onNodeWithTag("setup_wizard").assertIsDisplayed()
        onNodeWithText("Step 1 of 5 — Welcome").assertIsDisplayed()
        onNodeWithText("Welcome to supermux").assertIsDisplayed()
        onNodeWithText("Start").assertIsDisplayed()
        onNodeWithTag("setup_back").assertDoesNotExist()
    }

    @Test fun back_returns_from_agents_to_welcome() = runComposeUiTest {
        wizard()
        advanceTo(1)
        eventually { onNodeWithText("Step 2 of 5 — Providers").assertIsDisplayed() }
        onNodeWithTag("setup_back").performClick()
        eventually { onNodeWithText("Step 1 of 5 — Welcome").assertIsDisplayed() }
        onNodeWithTag("setup_back").assertDoesNotExist()
    }

    @Test fun agents_step_blocks_next_until_one_agent_is_authed() = runComposeUiTest {
        wizard(statuses = unauthedAgent)
        advanceTo(1)
        eventually { onNodeWithText("Step 2 of 5 — Providers").assertIsDisplayed() }
        eventually { onNodeWithTag("setup_next").assertIsNotEnabled() }
    }

    @Test fun agents_step_unblocks_next_when_an_agent_is_authed() = runComposeUiTest {
        wizard(statuses = authedAgent)
        advanceTo(1)
        eventually { onNodeWithText("Step 2 of 5 — Providers").assertIsDisplayed() }
        eventually { onNodeWithTag("setup_next").assertIsEnabled() }
    }

    @Test fun a_broker_with_no_agents_keeps_next_disabled() = runComposeUiTest {
        wizard(agentsActions = AgentSettingsActions(agentStatuses = { emptyList() }))
        advanceTo(1)
        eventually { onNodeWithText("Step 2 of 5 — Providers").assertIsDisplayed() }
        eventually { onNodeWithTag("setup_next").assertIsNotEnabled() }
    }

    @Test fun a_failed_status_load_keeps_next_disabled() = runComposeUiTest {
        wizard(agentsActions = AgentSettingsActions(agentStatuses = { null }))
        advanceTo(1)
        eventually { onNodeWithText("Step 2 of 5 — Providers").assertIsDisplayed() }
        eventually { onNodeWithTag("setup_next").assertIsNotEnabled() }
    }

    /**
     * The hoisted callback is the wizard's only view of the statuses, so it must fire ONLY for a
     * list that actually loaded — an Empty or Error load reporting `emptyList()` would un-gate a
     * screen that had legitimately gated.
     */
    @Test fun statuses_are_reported_only_for_a_real_load() = runComposeUiTest {
        val reported = CopyOnWriteArrayList<List<AgentInstallStatus>>()
        setPlatformContent(
            platform = FakePlatform(),
            pointer = true,
            widthClass = WindowWidthClass.Expanded,
        ) {
            SupermuxTheme(appearance = AppearanceMode.DARK) {
                AgentSettingsScreen(
                    actions = AgentSettingsActions(agentStatuses = { emptyList() }),
                    topBarShown = true,
                    onStatusesChanged = { reported.add(it) },
                )
            }
        }
        eventually { onNodeWithTag("agent_settings_screen").assertIsDisplayed() }
        waitForIdle()
        assertTrue(reported.isEmpty(), "empty load must not report statuses")
    }

    @Test fun statuses_are_reported_for_a_non_empty_load() = runComposeUiTest {
        val reported = CopyOnWriteArrayList<List<AgentInstallStatus>>()
        setPlatformContent(
            platform = FakePlatform(),
            pointer = true,
            widthClass = WindowWidthClass.Expanded,
        ) {
            SupermuxTheme(appearance = AppearanceMode.DARK) {
                AgentSettingsScreen(
                    actions = AgentSettingsActions(agentStatuses = { authedAgent }),
                    topBarShown = true,
                    onStatusesChanged = { reported.add(it) },
                )
            }
        }
        eventually { assertTrue(reported.isNotEmpty()) }
        assertEquals(authedAgent, reported.first())
    }

    @Test fun the_free_tier_rule_matches_vues() {
        assertTrue(setupAgentsCanProceed(listOf(AgentInstallStatus("opencode", installed = true))))
        assertFalse(setupAgentsCanProceed(listOf(AgentInstallStatus("opencode", installed = false))))
        assertFalse(setupAgentsCanProceed(listOf(AgentInstallStatus("claude", installed = true))))
        assertTrue(setupAgentsCanProceed(listOf(AgentInstallStatus("claude", installed = true, authed = true))))
        assertFalse(setupAgentsCanProceed(emptyList()))
    }

    @Test fun git_hosting_is_step_three_and_skippable() = runComposeUiTest {
        wizard()
        advanceTo(2)
        eventually { onNodeWithText("Step 3 of 5 — Git Hosting").assertIsDisplayed() }
        onNodeWithTag("setup_next").assertIsEnabled()
    }

    /** #97 restyled Settings; the wizard still embeds the real agents and git-hosting screens and they still work. */
    @Test fun the_agents_step_still_shows_the_agents() = runComposeUiTest {
        wizard()
        advanceTo(1)
        eventually { onNodeWithTag("agent_settings_screen").assertIsDisplayed() }
    }

    @Test fun the_git_hosting_step_still_shows_the_accounts_and_opens_the_add_sheet() = runComposeUiTest {
        wizard()
        advanceTo(2)
        eventually { onNodeWithTag("git_hosting_screen").assertIsDisplayed() }
        eventually { onNodeWithTag("git_hosting_add_account").assertIsDisplayed() }
        onNodeWithTag("git_hosting_add_account").performClick()
        eventually { onNodeWithTag("git_hosting_token").assertIsDisplayed() }
    }

    /** #97 (Task 18): the providers step lists every provider, and an install still starts from it. */
    @Test fun the_providers_step_lists_the_providers_and_an_install_still_starts() = runComposeUiTest {
        val installs = CopyOnWriteArrayList<String>()
        val statuses = listOf(
            AgentInstallStatus(kind = "claude", installed = true, authed = true),
            AgentInstallStatus(kind = "codex", installed = false, authed = false),
            AgentInstallStatus(kind = "opencode", installed = true, authed = false),
        )
        wizard(
            agentsActions = AgentSettingsActions(
                agentStatuses = { statuses },
                agentStartInstall = { kind -> installs += kind; dev.supermux.net.AgentInstallJob(state = "running") },
                // Nothing runs until the click starts it.
                agentPollInstall = { kind -> if (kind in installs) dev.supermux.net.AgentInstallJob(state = "running") else null },
            ),
        )
        advanceTo(1)
        for (kind in listOf("claude", "codex", "opencode")) eventually { onNodeWithTag("agent_row_$kind").assertIsDisplayed() }
        onNodeWithTag("agent_install_start_codex").performClick()
        eventually { assertEquals(listOf("codex"), installs.toList()) }
        eventually { onNodeWithTag("agent_install_running_codex").assertExists() }
    }

    @Test fun a_provider_page_in_the_wizard_has_no_add_a_login() = runComposeUiTest {
        wizard()
        advanceTo(1)
        eventually { onNodeWithTag("agent_row_claude").assertIsDisplayed() }
        onNodeWithTag("agent_row_claude").performClick()
        eventually { onNodeWithTag("provider_login_claude:system").assertExists() }
        onNodeWithText("Add a login").assertDoesNotExist()
    }

    @Test fun the_git_step_offers_to_add_a_github_or_gitlab_account() = runComposeUiTest {
        wizard()
        advanceTo(2)
        eventually { onNodeWithText("Add a GitHub or GitLab account").assertIsDisplayed() }
    }

    @Test fun phone_step_is_step_four_and_skippable() = runComposeUiTest {
        wizard()
        advanceTo(3)
        eventually { onNodeWithText("Step 4 of 5 — Connect Your Phone").assertIsDisplayed() }
        onNodeWithTag("setup_next").assertIsEnabled()
    }

    @Test fun done_drops_the_footer_and_finishes_before_creating_a_session() = runComposeUiTest {
        val order = CopyOnWriteArrayList<String>()
        wizard(
            onFinish = { order.add("finish"); true },
            onCreateFirstSession = { order.add("create") },
        )
        advanceTo(4)
        eventually { onNodeWithText("Step 5 of 5 — Done").assertIsDisplayed() }
        onNodeWithTag("setup_next").assertDoesNotExist()
        onNodeWithTag("setup_back").assertDoesNotExist()
        onNodeWithText("Create your first session").assertIsDisplayed()
        onNodeWithTag("setup_done").performClick()
        eventually { assertTrue(order.size == 2) }
        assertEquals(listOf("finish", "create"), order.toList())
    }

    @Test fun a_failed_finish_stays_on_done_with_an_inline_error() = runComposeUiTest {
        val created = AtomicInteger(0)
        wizard(onFinish = { false }, onCreateFirstSession = { created.incrementAndGet() })
        advanceTo(4)
        eventually { onNodeWithTag("setup_done").assertIsDisplayed() }
        onNodeWithTag("setup_done").performClick()
        eventually { onNodeWithTag("setup_done_error").assertIsDisplayed() }
        onNodeWithText("Step 5 of 5 — Done").assertIsDisplayed()
        assertEquals(0, created.get())
    }

    @Test fun done_offers_bringing_in_existing_sessions_after_finishing() = runComposeUiTest {
        val order = CopyOnWriteArrayList<String>()
        wizard(onFinish = { order.add("finish"); true }, onCreateFirstSession = { order.add("create") }, onImportSessions = { order.add("import") })
        advanceTo(4)
        eventually { onNodeWithText("Bring in sessions you already have").assertIsDisplayed() }
        onNodeWithTag("setup_import_sessions").performClick()
        eventually { assertTrue(order.size == 2) }
        assertEquals(listOf("finish", "import"), order.toList())
    }

    @Test fun no_import_button_without_a_place_to_import() = runComposeUiTest {
        wizard()
        advanceTo(4)
        eventually { onNodeWithTag("setup_done").assertIsDisplayed() }
        onNodeWithTag("setup_import_sessions").assertDoesNotExist()
    }
}
