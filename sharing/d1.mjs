import { HOST_INACTIVITY_MS } from './core.mjs';
// Cloudflare D1 adapter. The state/version and frame are in the same database row,
// so frame replacement, authorization changes and event cursors commit atomically.
export function createD1Store(db) {
  return {
    async create(session, maxSessions, now) {
      await db.prepare('DELETE FROM shared_sessions WHERE expires_at <= ? OR inactive_at <= ?').bind(now, now).run();
      const { frame, ...metadata } = session;
      const result = await db.prepare(`
        INSERT INTO shared_sessions (id, version, expires_at, inactive_at, metadata, frame)
        SELECT ?, 0, ?, ?, ?, NULL
        WHERE (SELECT COUNT(*) FROM shared_sessions) < ?
      `).bind(session.id, session.expiresAt, session.frameAt + HOST_INACTIVITY_MS, JSON.stringify(metadata), maxSessions).run();
      return result.meta.changes === 1;
    },
    async get(id) {
      const row = await db.prepare('SELECT version, metadata, frame FROM shared_sessions WHERE id = ?').bind(id).first();
      return row && { version: row.version, session: { ...JSON.parse(row.metadata), frame: row.frame ? JSON.parse(row.frame) : null } };
    },
    async replace(id, version, session, previousFrameSequence) {
      let statement;
      if (!session) {
        statement = db.prepare('DELETE FROM shared_sessions WHERE id = ? AND version = ?').bind(id, version);
      } else {
        const { frame, ...metadata } = session;
        if ((frame?.sequence || 0) === previousFrameSequence) {
          statement = db.prepare('UPDATE shared_sessions SET metadata = ?, version = version + 1 WHERE id = ? AND version = ?')
            .bind(JSON.stringify(metadata), id, version);
        } else {
          statement = db.prepare('UPDATE shared_sessions SET metadata = ?, frame = ?, inactive_at = ?, version = version + 1 WHERE id = ? AND version = ?')
            .bind(JSON.stringify(metadata), JSON.stringify(frame), session.frameAt + HOST_INACTIVITY_MS, id, version);
        }
      }
      const result = await statement.run();
      return result.meta.changes === 1;
    },
    async cleanup(now) {
      await db.prepare('DELETE FROM shared_sessions WHERE expires_at <= ? OR inactive_at <= ?').bind(now, now).run();
    }
  };
}
