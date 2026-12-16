import type { Migration } from "../db"

// Migrations are imported as text so they are inlined into the production bundle
// (mux-head-bundle.js). Reading them from the filesystem via import.meta.dir works
// in dev but crashes the bundled broker — the bundle has no sibling migrations dir.
//
// When adding a migration: drop the NNN_*.sql file in this directory AND add a line
// here. The migrations-embedded test fails if the manifest drifts from disk.
import m001 from "./001_init.sql" with { type: "text" }
import m002 from "./002_push_subscriptions.sql" with { type: "text" }
import m003 from "./003_sessions.sql" with { type: "text" }
import m004 from "./004_base_commit.sql" with { type: "text" }
import m006 from "./006_base_commits.sql" with { type: "text" }
import m007 from "./007_session_roles.sql" with { type: "text" }
import m008 from "./008_proxies.sql" with { type: "text" }
import m009 from "./009_settings.sql" with { type: "text" }
import m010 from "./010_reasoning_level.sql" with { type: "text" }
import m011 from "./011_device_push_tokens.sql" with { type: "text" }
import m012 from "./012_proxies_is_public.sql" with { type: "text" }
import m013 from "./013_opencode_agent.sql" with { type: "text" }
import m014 from "./014_tmux_window_id.sql" with { type: "text" }
import m015 from "./015_worktree_session.sql" with { type: "text" }
import m016 from "./016_review_comments.sql" with { type: "text" }
import m017 from "./017_read_status_drafts.sql" with { type: "text" }
import m018 from "./018_forge_connections.sql" with { type: "text" }
import m019 from "./019_finish_job.sql" with { type: "text" }
import m020 from "./020_internal_session.sql" with { type: "text" }
import m021 from "./021_device_push_routing.sql" with { type: "text" }
import m022 from "./022_memory_search.sql" with { type: "text" }
import m023 from "./023_pending_uploads.sql" with { type: "text" }
import m024 from "./024_grok_agent.sql" with { type: "text" }
import m025 from "./025_self_renamed.sql" with { type: "text" }
import m026 from "./026_user_status.sql" with { type: "text" }
import m027 from "./027_workspaces.sql" with { type: "text" }
import m028 from "./028_message_error.sql" with { type: "text" }
import m029 from "./029_walkthroughs.sql" with { type: "text" }
import m030 from "./030_projects.sql" with { type: "text" }
import m031 from "./031_prompts.sql" with { type: "text" }
import m032 from "./032_core.sql" with { type: "text" }
import m033 from "./033_permission_mode.sql" with { type: "text" }
import m034 from "./034_message_subagent.sql" with { type: "text" }
import m035 from "./035_session_account.sql" with { type: "text" }
import m036 from "./036_antigravity_agent.sql" with { type: "text" }
import m037 from "./037_session_fast_mode.sql" with { type: "text" }
import m038 from "./038_telemetry_outbox.sql" with { type: "text" }
import m039 from "./039_inbox.sql" with { type: "text" }
import m040 from "./040_session_parent.sql" with { type: "text" }
import m041 from "./041_council.sql" with { type: "text" }
import m042 from "./042_message_sender.sql" with { type: "text" }
import m043 from "./043_council_end.sql" with { type: "text" }
import m044 from "./044_council_member_removed.sql" with { type: "text" }
import m045 from "./045_attachment_media_meta.sql" with { type: "text" }
import m046 from "./046_agent_commands.sql" with { type: "text" }
import m047 from "./047_browser_view.sql" with { type: "text" }
import m048 from "./048_new_tab_view.sql" with { type: "text" }
import m049 from "./049_message_cards.sql" with { type: "text" }
import m050 from "./050_browser_comments.sql" with { type: "text" }
import m051 from "./051_message_compaction.sql" with { type: "text" }
import m052 from "./052_push_subscription_lang.sql" with { type: "text" }
import m053 from "./053_session_source.sql" with { type: "text" }
import m054 from "./054_applets.sql" with { type: "text" }
import m055 from "./055_notifications.sql" with { type: "text" }
import m056 from "./056_session_imports.sql" with { type: "text" }
import m057 from "./057_session_agent_ids.sql" with { type: "text" }
import m058 from "./058_channels.sql" with { type: "text" }
import m059 from "./059_message_room_card.sql" with { type: "text" }
import m060 from "./060_channel_message_sender.sql" with { type: "text" }
import m061 from "./061_channel_room_self_chat.sql" with { type: "text" }
import m062 from "./062_channel_message_sender_id.sql" with { type: "text" }

export const MIGRATIONS: Migration[] = [
  { version: 1, name: "001_init", sql: m001 },
  { version: 2, name: "002_push_subscriptions", sql: m002 },
  { version: 3, name: "003_sessions", sql: m003 },
  { version: 4, name: "004_base_commit", sql: m004 },
  { version: 6, name: "006_base_commits", sql: m006 },
  { version: 7, name: "007_session_roles", sql: m007 },
  { version: 8, name: "008_proxies", sql: m008 },
  { version: 9, name: "009_settings", sql: m009 },
  { version: 10, name: "010_reasoning_level", sql: m010 },
  { version: 11, name: "011_device_push_tokens", sql: m011 },
  { version: 12, name: "012_proxies_is_public", sql: m012 },
  { version: 13, name: "013_opencode_agent", sql: m013 },
  { version: 14, name: "014_tmux_window_id", sql: m014 },
  { version: 15, name: "015_worktree_session", sql: m015 },
  { version: 16, name: "016_review_comments", sql: m016 },
  { version: 17, name: "017_read_status_drafts", sql: m017 },
  { version: 18, name: "018_forge_connections", sql: m018 },
  { version: 19, name: "019_finish_job", sql: m019 },
  { version: 20, name: "020_internal_session", sql: m020 },
  { version: 21, name: "021_device_push_routing", sql: m021 },
  { version: 22, name: "022_memory_search", sql: m022 },
  { version: 23, name: "023_pending_uploads", sql: m023 },
  { version: 24, name: "024_grok_agent", sql: m024 },
  { version: 25, name: "025_self_renamed", sql: m025 },
  { version: 26, name: "026_user_status", sql: m026 },
  { version: 27, name: "027_workspaces", sql: m027 },
  { version: 28, name: "028_message_error", sql: m028 },
  { version: 29, name: "029_walkthroughs", sql: m029 },
  { version: 30, name: "030_projects", sql: m030 },
  { version: 31, name: "031_prompts", sql: m031 },
  { version: 32, name: "032_core", sql: m032 },
  { version: 33, name: "033_permission_mode", sql: m033 },
  { version: 34, name: "034_message_subagent", sql: m034 },
  { version: 35, name: "035_session_account", sql: m035 },
  { version: 36, name: "036_antigravity_agent", sql: m036 },
  { version: 37, name: "037_session_fast_mode", sql: m037 },
  { version: 38, name: "038_telemetry_outbox", sql: m038 },
  { version: 39, name: "039_inbox", sql: m039 },
  { version: 40, name: "040_session_parent", sql: m040 },
  { version: 41, name: "041_council", sql: m041 },
  { version: 42, name: "042_message_sender", sql: m042 },
  { version: 43, name: "043_council_end", sql: m043 },
  { version: 44, name: "044_council_member_removed", sql: m044 },
  { version: 45, name: "045_attachment_media_meta", sql: m045 },
  { version: 46, name: "046_agent_commands", sql: m046 },
  { version: 47, name: "047_browser_view", sql: m047 },
  { version: 48, name: "048_new_tab_view", sql: m048 },
  { version: 49, name: "049_message_cards", sql: m049 },
  { version: 50, name: "050_browser_comments", sql: m050 },
  { version: 51, name: "051_message_compaction", sql: m051 },
  { version: 52, name: "052_push_subscription_lang", sql: m052 },
  { version: 53, name: "053_session_source", sql: m053 },
  { version: 54, name: "054_applets", sql: m054 },
  { version: 55, name: "055_notifications", sql: m055 },
  { version: 56, name: "056_session_imports", sql: m056 },
  { version: 57, name: "057_session_agent_ids", sql: m057 },
  { version: 58, name: "058_channels", sql: m058 },
  { version: 59, name: "059_message_room_card", sql: m059 },
  { version: 60, name: "060_channel_message_sender", sql: m060 },
  { version: 61, name: "061_channel_room_self_chat", sql: m061 },
  { version: 62, name: "062_channel_message_sender_id", sql: m062 },
].sort((a, b) => a.version - b.version)
