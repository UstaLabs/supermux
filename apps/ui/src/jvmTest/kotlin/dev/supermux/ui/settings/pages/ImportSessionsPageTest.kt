package dev.supermux.ui.settings.pages

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import dev.supermux.net.ImportResultDto
import dev.supermux.net.ImportableSessionDto
import dev.supermux.net.ImportableSessionsDto
import dev.supermux.ui.chat.setPlatformContent
import dev.supermux.ui.settings.ImportSessionsActions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #169 Settings › Providers & accounts › Import sessions: the machine's conversations by folder, a checkbox each, and
 * one Import button. No options (Ahmet, 2026-11-28): what is picked is imported.
 */
@OptIn(ExperimentalTestApi::class)
class ImportSessionsPageTest {

    private val now = System.currentTimeMillis()
    private fun item(id: String, cwd: String, title: String, live: Boolean = false) =
        ImportableSessionDto(id = id, cwd = cwd, title = title, updatedAt = now - 2 * 60 * 60 * 1000, gitBranch = "main", live = live)

    private val listed = listOf(
        item("a", "/home/u/shop-api", "Fix flaky upload test"),
        item("b", "/home/u/shop-api", "Add webhook retries", live = true),
        item("c", "/home/u/landing", "Hero section"),
    )

    private fun ComposeUiTest.awaitTag(tag: String) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun lists_by_folder_with_when_branch_and_open_in_a_terminal() = runComposeUiTest {
        setPlatformContent { ImportSessionsPage(ImportSessionsActions(list = { _, _ -> ImportableSessionsDto(sessions = listed) })) }
        awaitTag("import_item_a")
        onNodeWithText("Import sessions").assertExists()
        onNodeWithText("/home/u/shop-api").assertExists()
        onNodeWithText("/home/u/landing").assertExists()
        onNodeWithText("2 h ago · main · open in a terminal now").assertExists()
        // Nothing picked: the button can't import yet.
        onNodeWithTag("import_button").performScrollTo().assertIsNotEnabled()
    }

    @Test fun picking_and_importing_sends_the_ids_then_says_how_many_and_lists_again() = runComposeUiTest {
        val imported = CopyOnWriteArrayList<List<String>>()
        var lists = 0
        setPlatformContent {
            ImportSessionsPage(
                ImportSessionsActions(
                    list = { _, _ -> lists++; ImportableSessionsDto(sessions = if (imported.isEmpty()) listed else listed.drop(2)) },
                    import = { _, ids -> imported += ids; ids.map { ImportResultDto(id = it, ok = true, sessionId = "s-$it", name = it) } },
                ),
            )
        }
        awaitTag("import_item_a")
        onNodeWithTag("import_check_a").performClick()
        onNodeWithTag("import_check_b").performClick()
        onNodeWithText("Import 2 sessions").assertExists()
        onNodeWithTag("import_button").performScrollTo().assertIsEnabled().performClick()
        awaitTag("import_done")
        assertEquals(listOf(listOf("a", "b")), imported.toList())
        onNodeWithText("2 sessions imported. They're in your session list, ready to continue.").assertExists()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("import_item_a").fetchSemanticsNodes().isEmpty() }
        assertEquals(2, lists)
    }

    @Test fun select_all_picks_a_folder_and_a_failure_says_which_one_and_why() = runComposeUiTest {
        setPlatformContent {
            ImportSessionsPage(
                ImportSessionsActions(
                    list = { _, _ -> ImportableSessionsDto(sessions = listed) },
                    import = { _, ids -> ids.map { if (it == "a") ImportResultDto(id = it, ok = false, error = "its folder is gone") else ImportResultDto(id = it, ok = true, sessionId = "s") } },
                ),
            )
        }
        awaitTag("import_item_a")
        onAllNodesWithTag("import_select_folder").fetchSemanticsNodes().let { assertEquals(2, it.size) }
        onAllNodesWithTag("import_select_folder")[0].performClick()
        onNodeWithText("Import 2 sessions").assertExists()
        onNodeWithTag("import_button").performScrollTo().performClick()
        awaitTag("import_failed_a")
        onNodeWithText("Fix flaky upload test: its folder is gone").assertExists()
    }

    @Test fun a_failed_list_is_never_an_empty_one_and_show_older_asks_for_every_day() = runComposeUiTest {
        val asked = CopyOnWriteArrayList<Int>()
        var fail = true
        setPlatformContent { ImportSessionsPage(ImportSessionsActions(list = { _, days -> asked += days; if (fail) null else ImportableSessionsDto() })) }
        awaitTag("import_load_error")
        onNodeWithTag("import_empty").assertDoesNotExist()
        fail = false
        onNodeWithTag("import_retry").performClick()
        awaitTag("import_empty")
        onNodeWithText("No conversations from the last 30 days to import.").assertExists()
        onNodeWithTag("import_show_older").performClick()
        waitUntil(timeoutMillis = 5_000) { asked.contains(0) }
        assertEquals(listOf(30, 30, 0), asked.toList())
    }

    @Test fun switching_to_codex_lists_and_imports_codex_and_forgets_what_was_picked() = runComposeUiTest {
        val asked = CopyOnWriteArrayList<String>()
        val imported = CopyOnWriteArrayList<Pair<String, List<String>>>()
        setPlatformContent {
            ImportSessionsPage(
                ImportSessionsActions(
                    list = { agent, _ -> asked += agent; ImportableSessionsDto(agent = agent, sessions = if (agent == "codex") listOf(item("x", "/home/u/ml", "Dataloader")) else listed) },
                    import = { agent, ids -> imported += agent to ids; ids.map { ImportResultDto(id = it, ok = true, sessionId = "s") } },
                ),
            )
        }
        awaitTag("import_item_a")
        onNodeWithText("Claude Code").assertExists()
        onNodeWithTag("import_check_a").performClick()
        onNodeWithTag("import_agent_codex").performClick()
        awaitTag("import_item_x")
        onNodeWithText("Import 0 sessions").assertExists()
        onNodeWithTag("import_check_x").performClick()
        onNodeWithTag("import_button").performScrollTo().performClick()
        awaitTag("import_done")
        assertEquals(listOf("codex" to listOf("x")), imported.toList())
        assertEquals("claude", asked.first())
    }
}
