import type { SessionRole } from "./policy"
import { AgentKind } from "../../shared/agents"
import type { FinishJob } from "../worktree/finish-job"

export type SessionStatus = "active" | "suspended" | "archived"
export type { AgentKind }
export type { SessionRole }

export type UserStatus = "draft" | "in_progress" | "settled"

export type DraftAttachment = {
  file_id: string
  name?: string
  mime?: string
  size?: number
}

export type DraftPayload = {
  text?: string
  attachments?: DraftAttachment[]
}

export type SessionRecord = {
  id: string
  name: string
  status: SessionStatus
  agent: AgentKind
  workdir: string
  model?: string
  reasoningLevel?: string
  /** Fast mode asked for; applies only on a model that supports it (see resolveSessionFast). */
  fastMode: boolean
  mute: boolean
  can_orchestrate: boolean
  role: SessionRole
  is_default: boolean
  internal: boolean
  tmux_target: string
  /** Legacy storage name: contains an opaque persistent runtime target ID, not necessarily tmux. */
  tmux_window_id?: string
  agent_session_id?: string
  agent_home?: string
  created_at: string
  killed_at?: string
  base_commit?: string
  base_commits?: Record<string, string>
  repo_root?: string
  base_branch?: string
  session_branch?: string
  finish_job?: FinishJob
  self_renamed?: boolean
  /** Opt-in permission prompts (legacy; unused after 033). */
  prompts: boolean
  /** Catalog id from permission-modes.ts; undefined/null = agent default. */
  permissionMode?: string | null
  /** Account id (supermux-core accounts); undefined = the agent's system account. */
  account?: string
  /** 1 = Core-backed worker (no tmux/hooks/tailer). */
  core: boolean
  user_status: UserStatus
  sort_order: number
  draft_payload?: DraftPayload
  /** The session that created this one (delegate / council); undefined for a top-level session. */
  parent_session_id?: string
  /** #152: where its work comes from; undefined = made before #152 (a new mux/ branch, or the folder itself). */
  source_kind?: SessionSourceKind
  /** #152: the pull/merge request it works on, and the remote its pushes go to (a fork's own). */
  pr_forge?: "github" | "gitlab"
  pr_number?: number
  pr_url?: string
  push_remote?: string
  /** #152: who asked for it, as JSON ({"kind":"device","name":…}). */
  created_by?: string
}

export type SessionSourceKind = "new" | "existing" | "pr" | "local" | "reuse" | "imported"

export type TmuxRef = {
  tmux_target?: string
  tmux_window_id?: string
}

export type SessionRow = {
  id: string
  name: string
  status: string
  agent: string
  workdir: string
  model: string | null
  reasoning_level: string | null
  fast_mode?: number
  mute: number
  can_orchestrate: number
  role: string
  is_default: number
  internal: number
  tmux_target: string | null
  tmux_window_id: string | null
  agent_session_id: string | null
  agent_home: string | null
  created_at: string
  killed_at: string | null
  base_commit: string | null
  base_commits: string | null
  repo_root: string | null
  base_branch: string | null
  session_branch: string | null
  finish_job: string | null
  self_renamed: number
  prompts: number
  permission_mode: string | null
  account?: string | null
  core: number
  user_status?: string
  sort_order?: number
  draft_payload?: string | null
  parent_session_id?: string | null
  source_kind?: string | null
  pr_forge?: string | null
  pr_number?: number | null
  pr_url?: string | null
  push_remote?: string | null
  created_by?: string | null
}

export type Session = SessionRecord & {
  pid: number
  connected: boolean
  last_pong_at?: number
}

export type ChatState = {
  active_session_id?: string
  history: string[]
}

export function rowToRecord(row: SessionRow): SessionRecord {
  return {
    id: row.id,
    name: row.name,
    status: row.status as SessionStatus,
    agent: row.agent as AgentKind,
    workdir: row.workdir,
    model: row.model ?? undefined,
    reasoningLevel: row.reasoning_level ?? undefined,
    fastMode: row.fast_mode === 1,
    mute: row.mute === 1,
    can_orchestrate: row.can_orchestrate === 1,
    role: (row.role as SessionRole) ?? "worker",
    is_default: row.is_default === 1,
    internal: row.internal === 1,
    tmux_target: row.tmux_target ?? "",
    tmux_window_id: row.tmux_window_id ?? undefined,
    agent_session_id: row.agent_session_id ?? undefined,
    agent_home: row.agent_home ?? undefined,
    created_at: row.created_at,
    killed_at: row.killed_at ?? undefined,
    base_commit: row.base_commit ?? undefined,
    base_commits: row.base_commits ? JSON.parse(row.base_commits) : undefined,
    repo_root: row.repo_root ?? undefined,
    base_branch: row.base_branch ?? undefined,
    session_branch: row.session_branch ?? undefined,
    finish_job: row.finish_job ? JSON.parse(row.finish_job) : undefined,
    self_renamed: row.self_renamed === 1,
    prompts: row.prompts === 1,
    permissionMode: row.permission_mode ?? undefined,
    account: row.account ?? undefined,
    core: row.core === 1,
    user_status: (row.user_status as UserStatus) ?? "in_progress",
    sort_order: row.sort_order ?? 0,
    draft_payload: row.draft_payload ? JSON.parse(row.draft_payload) : undefined,
    parent_session_id: row.parent_session_id ?? undefined,
    source_kind: (row.source_kind as SessionSourceKind | null) ?? undefined,
    pr_forge: (row.pr_forge as "github" | "gitlab" | null) ?? undefined,
    pr_number: row.pr_number ?? undefined,
    pr_url: row.pr_url ?? undefined,
    push_remote: row.push_remote ?? undefined,
    created_by: row.created_by ?? undefined,
  }
}

export function isPersistentRuntimeSession(session: Pick<SessionRecord, "agent"> & { core?: boolean }): boolean {
  return session.agent === AgentKind.Claude && !session.core
}
