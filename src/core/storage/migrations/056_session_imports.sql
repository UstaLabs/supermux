-- #169: a conversation brought in from an agent's own files on this computer. One row per import: the session it became,
-- which agent, the agent's id of the ORIGINAL (the session itself resumes a copy, made at import, so the original is
-- the terminal's to go on with), the file it was read from, and who imported it (the actor, the team rule). The list
-- of what can be imported leaves out every source_id here, so nothing is offered twice.
CREATE TABLE session_imports (
  session_id  TEXT PRIMARY KEY,
  agent       TEXT NOT NULL,
  source_id   TEXT NOT NULL,
  source_path TEXT,
  imported_at TEXT NOT NULL,
  imported_by TEXT
);
CREATE INDEX session_imports_source ON session_imports (agent, source_id);
