CREATE TABLE IF NOT EXISTS signal_log (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  room TEXT NOT NULL, side TEXT NOT NULL, uid TEXT NOT NULL,
  kind TEXT NOT NULL, payload TEXT NOT NULL, sent INTEGER NOT NULL,
  UNIQUE(room,side,uid)
);
--> statement-breakpoint
CREATE INDEX IF NOT EXISTS signal_cursor ON signal_log(room,side,seq);
--> statement-breakpoint
CREATE TABLE IF NOT EXISTS signal_grants (
  digest TEXT PRIMARY KEY, room TEXT NOT NULL, rights TEXT NOT NULL,
  until_ms INTEGER NOT NULL, label TEXT NOT NULL
);

--> statement-breakpoint
CREATE TABLE IF NOT EXISTS signal_claims (
  room TEXT NOT NULL, seq INTEGER NOT NULL, claim_id TEXT NOT NULL,
  outcome TEXT, claim_reported INTEGER NOT NULL DEFAULT 0, finish_reported INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(room,seq)
);
