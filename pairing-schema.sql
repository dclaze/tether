CREATE TABLE IF NOT EXISTS signal_pair_requests (
  id TEXT PRIMARY KEY, resource TEXT NOT NULL,
  requester_key TEXT NOT NULL, requester_issuer TEXT NOT NULL,
  requester_label TEXT NOT NULL, requester_kind TEXT NOT NULL,
  rights TEXT NOT NULL, challenge TEXT NOT NULL, sender_jkt TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('pending','approved','denied','redeemed','revoked')),
  request_until INTEGER NOT NULL, grant_ttl INTEGER NOT NULL,
  owner_key TEXT, room TEXT, label TEXT, approved_rights TEXT,
  grant_until INTEGER, redeem_digest TEXT
);
--> statement-breakpoint
CREATE TRIGGER IF NOT EXISTS signal_pair_redeem
AFTER UPDATE OF status ON signal_pair_requests
WHEN OLD.status='approved' AND NEW.status='redeemed'
BEGIN
  INSERT INTO signal_grants (digest,room,rights,until_ms,label)
  VALUES (NEW.redeem_digest,NEW.room,NEW.approved_rights,NEW.grant_until,NEW.label);
END;
--> statement-breakpoint
CREATE TRIGGER IF NOT EXISTS signal_pair_revoke
AFTER UPDATE OF status ON signal_pair_requests
WHEN NEW.status='revoked'
BEGIN
  DELETE FROM signal_grants WHERE room=OLD.room AND label=OLD.label;
END;

--> statement-breakpoint
CREATE UNIQUE INDEX IF NOT EXISTS signal_pair_digest ON signal_pair_requests(redeem_digest);
--> statement-breakpoint
CREATE TABLE IF NOT EXISTS signal_dpop_replays (
  jkt TEXT NOT NULL, jti TEXT NOT NULL, expires INTEGER NOT NULL,
  PRIMARY KEY(jkt,jti)
);
--> statement-breakpoint
CREATE INDEX IF NOT EXISTS signal_dpop_expiry ON signal_dpop_replays(expires);
