CREATE TABLE IF NOT EXISTS rendezvous_rooms (
  id TEXT PRIMARY KEY,
  version INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  state TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS rendezvous_rooms_expiry ON rendezvous_rooms(expires_at);
CREATE TABLE IF NOT EXISTS rendezvous_rates (
  bucket TEXT PRIMARY KEY,
  expires_at INTEGER NOT NULL,
  count INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS rendezvous_rates_expiry ON rendezvous_rates(expires_at);
CREATE TABLE IF NOT EXISTS rendezvous_maintenance (
  id TEXT PRIMARY KEY,
  completed_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS rendezvous_pairs (
  slot TEXT PRIMARY KEY,
  id TEXT NOT NULL,
  version INTEGER NOT NULL,
  expires_at INTEGER,
  state TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS rendezvous_pairs_expiry ON rendezvous_pairs(expires_at);
CREATE TABLE IF NOT EXISTS rendezvous_enrollments (
  slot INTEGER PRIMARY KEY CHECK (slot BETWEEN 0 AND 15),
  id TEXT NOT NULL,
  public_key TEXT NOT NULL
);
