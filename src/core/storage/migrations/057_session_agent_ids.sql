-- #169: every agent conversation id a session ever had, not only its current one. sessions.agent_session_id is
-- overwritten when the agent starts a new conversation for the session (a reset, a resume that could not reopen
-- the old one, an OpenCode session made again on wake), and the old id was lost: the import list then offered
-- supermux's own conversation as a person's. The triggers record each id as it is written, whatever code writes it;
-- a row is never removed (a deleted session's conversations were still supermux's).
CREATE TABLE session_agent_ids (
  agent_session_id TEXT NOT NULL,
  session_id       TEXT NOT NULL,
  agent            TEXT NOT NULL,
  recorded_at      TEXT NOT NULL,
  -- 'session' (written by the session), 'backfill' (matched later from the agent's own files)
  how              TEXT NOT NULL DEFAULT 'session',
  PRIMARY KEY (agent_session_id, session_id)
);
CREATE INDEX session_agent_ids_session ON session_agent_ids (session_id);

INSERT OR IGNORE INTO session_agent_ids (agent_session_id, session_id, agent, recorded_at)
  SELECT agent_session_id, id, agent, COALESCE(created_at, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
  FROM sessions WHERE agent_session_id IS NOT NULL AND agent_session_id != '';

CREATE TRIGGER session_agent_ids_on_insert AFTER INSERT ON sessions
  WHEN NEW.agent_session_id IS NOT NULL AND NEW.agent_session_id != ''
BEGIN
  INSERT OR IGNORE INTO session_agent_ids (agent_session_id, session_id, agent, recorded_at)
    VALUES (NEW.agent_session_id, NEW.id, NEW.agent, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));
END;

CREATE TRIGGER session_agent_ids_on_update AFTER UPDATE OF agent_session_id ON sessions
  WHEN NEW.agent_session_id IS NOT NULL AND NEW.agent_session_id != ''
BEGIN
  INSERT OR IGNORE INTO session_agent_ids (agent_session_id, session_id, agent, recorded_at)
    VALUES (NEW.agent_session_id, NEW.id, NEW.agent, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));
END;
