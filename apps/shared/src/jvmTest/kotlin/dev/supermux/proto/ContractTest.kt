package dev.supermux.proto

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContractTest {
    // ignoreUnknownKeys = false → strict decode throws if the broker emits a
    // field the Kotlin type doesn't know. That strict direction is the drift guard.
    private val json = Json { ignoreUnknownKeys = false; classDiscriminator = "type" }

    private fun load(name: String): String =
        (this::class.java.getResourceAsStream("/frames/$name.json")
            ?: error("fixture $name.json not found in test resources")).readBytes().decodeToString()

    @Test fun every_broker_fixture_parses_into_a_ServerFrame() {
        val names = listOf(
            "snapshot", "session_added", "session_added_pr", "session_removed", "session_renamed", "session_state",
            "agent_state", "agent_error", "message_append", "activity_append", "bg_tasks",
            "commands_changed", "context_usage", "compaction", "compact_advice", "finish_job", "session_git", "session_git_remote",
            "sessions_reordered", "session_read",
            "walkthrough_updated", "review_comment", "browser_comment",
            "request_open", "request_closed", "error",
            "worktree_sizes", "worktrees_removed", "agent_models_changed", "host_requirements", "keep_awake", "telemetry",
            "subagent_update", "subagents_cleared", "activity_append_subagent", "activity_append_subagent_message",
            "request_open_subagent", "message_append_subagent", "council_update",
            "fs_dir", "fs_gone", "fs_err",
            "accounts_changed", "account_login_state", "agents_changed", "accounts_settings", "session_state_account", "limit_wait",
            "reply_stream", "reply_stream_thinking", "reply_stream_end", "message_append_live", "activity_append_live", "snapshot_live",
            "proxy_created", "proxy_updated", "proxy_removed", "applets_changed", "notifications_cleared", "applet_notice",
            "notification_prefs", "message_append_alert",
            "channels_account", "channels_account_removed", "channels_room", "channels_room_removed", "channels_request", "channels_login",
            "channels_message", "channels_draft", "message_append_room_card",
            "browser_cmd",
        )
        for (n in names) {
            val frame = json.decodeFromString<ServerFrame>(load(n))
            // Exhaustive when (no else): adding a new ServerFrame subtype will
            // fail to compile here until it's handled, forcing a matching fixture.
            when (frame) {
                is ServerFrame.Snapshot -> {}
                is ServerFrame.ChannelsAccountChanged -> assertEquals(900L, frame.capabilities?.edit?.window_sec)
                is ServerFrame.ChannelsAccountRemoved -> {}
                is ServerFrame.AppletNotice -> {
                    assertEquals("/a/issues/#card/164", frame.open)
                    assertEquals(listOf(false, true), frame.actions.map { it.confirm })
                }
                is ServerFrame.ChannelsRoomChanged -> assertEquals("Miso", frame.room.agent_name)
                is ServerFrame.ChannelsRoomRemoved -> {}
                is ServerFrame.ChannelsRequestChanged -> assertEquals(true, frame.request.lands?.new_direct)
                is ServerFrame.ChannelsLogin -> assertEquals("qr", frame.step)
                is ServerFrame.SessionAdded -> {}
                is ServerFrame.SessionRemoved -> {}
                is ServerFrame.SessionRenamed -> {}
                is ServerFrame.SessionsReordered -> {}
                is ServerFrame.WorkspaceAdded -> {}
                is ServerFrame.WorkspaceRemoved -> {}
                is ServerFrame.WorkspaceChanged -> {}
                is ServerFrame.WorkspacesReordered -> {}
                is ServerFrame.ViewAdded -> {}
                is ServerFrame.ViewRemoved -> {}
                is ServerFrame.ViewChanged -> {}
                is ServerFrame.ViewMoved -> {}
                is ServerFrame.SessionState -> {}
                is ServerFrame.LimitWait -> assertEquals("Work Max", frame.wait?.accountLabel)
                is ServerFrame.AgentState -> {}
                is ServerFrame.AgentError -> {}
                is ServerFrame.MessageAppend -> {}
                is ServerFrame.SessionRead -> {}
                is ServerFrame.ActivityAppend -> {}
                is ServerFrame.BgTasks -> {}
                is ServerFrame.SubagentUpdate -> assertEquals("collab-9f21", frame.subagent.parentCallId)
                is ServerFrame.SubagentsCleared -> {}
                is ServerFrame.CouncilUpdate -> {
                    assertEquals("toolu_council_1", frame.council.callId)
                    assertEquals(listOf("reported", "working", "failed"), frame.council.members.map { it.status })
                    assertEquals("background noise", frame.council.rounds[1].focus)
                    assertEquals("2026-10-30T12:36:00.000Z", frame.council.rounds[0].completedAt)
                }
                is ServerFrame.CommandsChanged -> {}
                is ServerFrame.ContextUsage -> {}
                is ServerFrame.Compaction -> {}
                is ServerFrame.CompactAdvice -> {}
                is ServerFrame.FsChanged -> {}
                is ServerFrame.WalkthroughUpdated -> {}
                is ServerFrame.ReviewCommentFrame -> {}
                is ServerFrame.BrowserCommentFrame -> {}
                is ServerFrame.LspStatus -> {}
                is ServerFrame.LspReady -> {}
                is ServerFrame.LspError -> {}
                is ServerFrame.LspRpcIn -> {}
                is ServerFrame.LspExit -> {}
                is ServerFrame.LspInstallProgress -> {}
                is ServerFrame.LspInstallDone -> {}
                is ServerFrame.DisplayAdded -> {}
                is ServerFrame.DisplayRemoved -> {}
                is ServerFrame.UsageUpdated -> {}
                is ServerFrame.FinishJobFrame -> {}
                is ServerFrame.SessionGit -> {}
                is ServerFrame.ProjectsChanged -> {}
                ServerFrame.AgentModelsChanged -> {}
                ServerFrame.AccountsChanged -> {}
                ServerFrame.AgentsChanged -> {}
                is ServerFrame.ProxyCreated -> {}
                is ServerFrame.ProxyUpdated -> {}
                is ServerFrame.ProxyRemoved -> assertEquals("p-5173", frame.domain)
                ServerFrame.AppletsChanged -> {}
                is ServerFrame.NotificationsCleared -> assertEquals(listOf("chat:s1", "request:r1"), frame.keys)
                is ServerFrame.ChannelsMessage -> assertEquals("woke", frame.message.state)
                is ServerFrame.ChannelsDraft -> assertEquals("d_7f2", frame.draft.id)
                is ServerFrame.AgentAvatarChanged -> {}
                is ServerFrame.AccountLoginState -> {}
                is ServerFrame.AccountsSettings -> assertEquals(true, frame.autoResume)
                is ServerFrame.HostRequirementsChanged -> {}
                is ServerFrame.KeepAwakeChanged -> {}
                is ServerFrame.TelemetryChanged -> {}
                is ServerFrame.WalkthroughUpdated -> {}
                is ServerFrame.ReviewCommentFrame -> {}
                is ServerFrame.BrowserCommentFrame -> {}
                is ServerFrame.RequestOpen -> {}
                // The chosen answer has to survive the wire — the transcript line quotes it.
                is ServerFrame.RequestClosed -> assertEquals("Allow always", frame.answerLabel)
                is ServerFrame.Error -> {}
                is ServerFrame.BrowserCmd -> {
                    assertEquals("click", frame.verb)
                    assertEquals("Miso", frame.session.name)
                    assertEquals("e12", frame.args["ref"]?.toString()?.trim('"'))
                }
                is ServerFrame.WorktreeSizes -> {}
                is ServerFrame.WorktreesRemoved -> {}
                is ServerFrame.FsDir -> {}
                is ServerFrame.FsGone -> {}
                is ServerFrame.FsErr -> {}
                is ServerFrame.ReplyStream -> {}
                is ServerFrame.ReplyStreamEnd -> {}
                is ServerFrame.NotificationPrefsChanged -> assertEquals(NotifyLevel.Off, frame.prefs.overrides.session.values.single())
            }
        }
    }

    // Card #76: live text, and the stored rows that take its place, keep their stream through a strict decode.
    @Test fun live_text_frames_keep_their_stream_ids() {
        val reply = json.decodeFromString<ServerFrame>(load("reply_stream")) as ServerFrame.ReplyStream
        assertEquals("reply", reply.kind)
        val thinking = json.decodeFromString<ServerFrame>(load("reply_stream_thinking")) as ServerFrame.ReplyStream
        assertEquals("thinking", thinking.kind)
        assertEquals(12, thinking.at)
        val stored = json.decodeFromString<ServerFrame>(load("message_append_live")) as ServerFrame.MessageAppend
        assertEquals(reply.stream, stored.entry.stream)
        val row = json.decodeFromString<ServerFrame>(load("activity_append_live")) as ServerFrame.ActivityAppend
        assertEquals(thinking.stream, row.event.stream)
        val snapshot = json.decodeFromString<ServerFrame>(load("snapshot_live")) as ServerFrame.Snapshot
        assertEquals(listOf(reply.stream), snapshot.streams.values.single().map { it.stream })
    }

    // #143: the agent's own reason for asking reaches the card.
    @Test fun request_reason_survives_the_wire() {
        val ask = json.decodeFromString<ServerFrame>(load("request_open")) as ServerFrame.RequestOpen
        assertEquals("Dangerous rm operation on possibly-empty variable path", ask.request.reason)
    }

    @Test fun subagent_fields_survive_the_wire() {
        val row = json.decodeFromString<ServerFrame>(load("activity_append_subagent")) as ServerFrame.ActivityAppend
        assertEquals("af3c70a348a6a6b7a", row.event.subagentId)
        val ask = json.decodeFromString<ServerFrame>(load("request_open_subagent")) as ServerFrame.RequestOpen
        assertEquals("a2b3c4", ask.request.subagentId)
        assertEquals("Write the report", ask.request.subagentDescription)
        val line = json.decodeFromString<ServerFrame>(load("message_append_subagent")) as ServerFrame.MessageAppend
        assertEquals("af3c70a348a6a6b7a", line.entry.subagent_id)
        val snap = json.decodeFromString<ServerFrame>(load("snapshot")) as ServerFrame.Snapshot
        assertEquals("t1", snap.subagents["editor"]!!.first().id)
        val update = json.decodeFromString<ServerFrame>(load("subagent_update")) as ServerFrame.SubagentUpdate
        assertEquals(4, update.subagent.stats.toolCalls)
        assertEquals("cancelled", update.subagent.status)
    }

    @Test fun subagent_actions_and_messages_survive_the_wire() {
        val u = (json.decodeFromString<ServerFrame>(load("subagent_update")) as ServerFrame.SubagentUpdate).subagent
        assertEquals("Anscombe", u.name)
        assertEquals("cancelled", u.status)
        assertEquals("parent", u.endedBy)
        assertEquals(true, u.canMessage)
        assertEquals(false, u.canStop)
        assertEquals("native", u.actionsSource)
        assertEquals("It isn't running", u.cannotStopReason)
        assertEquals(3, u.replies)
        assertEquals(3, u.unreadReplies(0))
        assertEquals(0, u.unreadReplies(5))
        val row = (json.decodeFromString<ServerFrame>(load("activity_append_subagent_message")) as ServerFrame.ActivityAppend).event
        assertEquals("subagent_message", row.kind)
        assertEquals("from", row.direction)
        assertEquals(12, row.seq)
        assertEquals("01a10304-7c2e-7d41-9b0a-5e3f2c1d8a90", row.subagentId)
        assertTrue(row.text!!.contains("\n"))
        val snap = json.decodeFromString<ServerFrame>(load("snapshot")) as ServerFrame.Snapshot
        val t2 = snap.subagents["editor"]!!.single { it.id == "t2" }
        assertEquals(false, t2.canMessage)
        assertEquals("Stopped by you \u2014 Claude can't resume it", t2.cannotMessageReason)
        assertEquals(true, t2.canStop)
        val to = snap.activity["editor"]!!.single()
        assertEquals("to", to.direction)
        assertEquals("parent", to.sender)
        assertEquals(true, to.truncated)
        // older-broker fixture entry (no flags) falls back to messaging / running
        val t1 = snap.subagents["editor"]!!.single { it.id == "t1" }
        assertTrue(t1.canMessage)
        assertTrue(t1.canStop)
    }

    @Test fun client_prompt_frames_round_trip() {
        val set = json.decodeFromString<ClientFrame>(load("set_permission_mode"))
        assertTrue(set is ClientFrame.SetPermissionMode)
        assertEquals("s1", (set as ClientFrame.SetPermissionMode).session)
        assertEquals("ask", set.mode)
        val respond = json.decodeFromString<ClientFrame>(load("request_respond"))
        assertTrue(respond is ClientFrame.RequestRespond)
        assertEquals("r1", (respond as ClientFrame.RequestRespond).requestId)
        assertTrue(respond.answer["optionId"].toString().contains("allow_once"))
    }

    @Test fun fs_dir_unchanged_and_client_fs_frames_round_trip() {
        val f = json.decodeFromString<ServerFrame>("""{"type":"fs_dir","path":"/a","version":"x:1","unchanged":true}""")
        kotlin.test.assertEquals(ServerFrame.FsDir(path = "/a", version = "x:1", unchanged = true), f)
        val out = json.encodeToString(ClientFrame.serializer(), ClientFrame.FsSub("/a", since = "x:1"))
        kotlin.test.assertEquals("""{"type":"fs_sub","path":"/a","since":"x:1"}""", out)
        val un = json.encodeToString(ClientFrame.serializer(), ClientFrame.FsUnsub("/a"))
        kotlin.test.assertEquals("""{"type":"fs_unsub","path":"/a"}""", un)
    }

    @Test fun telemetry_fixture_parses() {
        val f = json.decodeFromString<ServerFrame>(load("telemetry")) as ServerFrame.TelemetryChanged
        assertEquals(false, f.enabled)
        assertEquals("setting", f.source)
    }

    @Test fun keep_awake_fixture_carries_the_denied_reason() {
        val f = json.decodeFromString<ServerFrame>(load("keep_awake")) as ServerFrame.KeepAwakeChanged
        kotlin.test.assertEquals(dev.supermux.net.KeepAwakeState.REASON_DENIED, f.keepAwake.reasonCode)
        kotlin.test.assertEquals(false, f.keepAwake.active)
        kotlin.test.assertEquals(true, f.keepAwake.retrying)
    }

    @Test fun fs_dir_carries_real() {
        val f = json.decodeFromString<ServerFrame>(load("fs_dir")) as ServerFrame.FsDir
        kotlin.test.assertEquals("/home/u/p/src", f.real)
    }
}
