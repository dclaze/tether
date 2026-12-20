CREATE TABLE IF NOT EXISTS shared_sessions (
  id TEXT PRIMARY KEY,
  version INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  inactive_at INTEGER NOT NULL,
  metadata TEXT NOT NULL,
  frame TEXT
);
CREATE INDEX IF NOT EXISTS shared_sessions_expiry ON shared_sessions(expires_at);
CREATE INDEX IF NOT EXISTS shared_sessions_inactivity ON shared_sessions(inactive_at);
