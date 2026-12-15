import { DatabaseSync } from "node:sqlite";
import { randomBytes } from "node:crypto";

const opaque = () => randomBytes(24).toString("base64url");
const day = 86400;

// One private installation per upstream account. The database never contains prompts or responses.
export function wakeStore(file, sender, devices) {
  const db = new DatabaseSync(file);
  db.exec(`
    PRAGMA foreign_keys=ON;
    CREATE TABLE IF NOT EXISTS phones(device TEXT PRIMARY KEY, id TEXT UNIQUE, token TEXT UNIQUE);
    CREATE TABLE IF NOT EXISTS runs(id TEXT PRIMARY KEY, session TEXT, done INTEGER DEFAULT 0, created INTEGER DEFAULT (unixepoch()));
    CREATE TABLE IF NOT EXISTS results(session TEXT, id TEXT, PRIMARY KEY(session,id));
    CREATE TABLE IF NOT EXISTS wakes(id TEXT PRIMARY KEY, device TEXT REFERENCES phones(device) ON DELETE CASCADE,
      session TEXT, kind TEXT, target TEXT, created INTEGER DEFAULT (unixepoch()), sent INTEGER DEFAULT 0,
      UNIQUE(device,session,kind,target));
  `);
  const sql = query => db.prepare(query);
  function publish(session, kind, target) {
    for (const { device } of sql("SELECT device FROM phones").all()) {
      sql("INSERT OR IGNORE INTO wakes(id,device,session,kind,target) VALUES (?,?,?,?,?)")
        .run(opaque(), device, session, kind, target);
    }
  }

  return {
    close: () => db.close(),
    subscribe(device) {
      // A NULL token identifies an enrolled phone receiving wakes directly, never via Firebase.
      sql("INSERT INTO phones VALUES(?,?,NULL) ON CONFLICT(device) DO UPDATE SET token=NULL WHERE token IS NOT NULL")
        .run(device, opaque());
    },
    pending(device) {
      return sql("SELECT id FROM wakes WHERE device=? AND sent=0 AND created>unixepoch()-? ORDER BY rowid LIMIT 1")
        .get(device, day)?.id;
    },
    ack(device, id) {
      sql("UPDATE wakes SET sent=1 WHERE device=? AND id=?").run(device, id);
    },
    register(device, token) {
      // Only a new registration for this authenticated phone can replace its token.
      return sql(`INSERT INTO phones VALUES(?,?,?) ON CONFLICT(device) DO UPDATE SET token=excluded.token
        RETURNING id AS device_id`).get(device, opaque(), token);
    },
    unregister(device, id) {
      sql("DELETE FROM phones WHERE device=? AND id=?").run(device, id);
    },
    lookup(device, id) {
      const row = sql("SELECT session,kind,target FROM wakes WHERE device=? AND id=? AND created>unixepoch()-?").get(device, id, day);
      if (!row) return null;
      const key = row.kind === "reply" ? "run_id" : "result_id";
      return { kind: row.kind, session_id: row.session, [key]: row.target };
    },
    track(run, session) {
      sql("INSERT OR IGNORE INTO runs(id,session) VALUES(?,?)").run(run, session);
    },
    active(session) {
      return sql("SELECT id FROM runs WHERE session=? AND done=0 ORDER BY rowid DESC LIMIT 1").get(session)?.id;
    },
    async poll(get, heartbeat) {
      for (const { device } of sql("SELECT device FROM phones").all()) {
        if (!Object.hasOwn(devices, device)) sql("DELETE FROM phones WHERE device=?").run(device);
      }
      sql("DELETE FROM wakes WHERE created<=unixepoch()-?").run(day);
      sql("DELETE FROM runs WHERE created<unixepoch()-?").run(7 * day);
      for (const { id, session } of sql("SELECT * FROM runs WHERE done=0").all()) {
        const run = await get("/v1/runs/" + id).catch(() => null);
        if (!run || run.run_id !== id || run.session_id !== session) continue;
        if (!["completed", "failed", "cancelled", "interrupted"].includes(run.status)) continue;
        if (run.status === "completed" && (run.output?.trim() || run.attachments?.length)) publish(session, "reply", id);
        sql("UPDATE runs SET done=1 WHERE id=?").run(id);
      }
      if (!heartbeat) return;
      const page = await get("/api/sessions/" + heartbeat + "/messages?order=latest&limit=40");
      if (page.session_id !== heartbeat || !Array.isArray(page.data)) return;
      // The first successful scan is the baseline. A passive result never starts a run.
      const first = !sql("SELECT 1 FROM results WHERE session=? AND id=''").get(heartbeat);
      for (const row of page.data) {
        if (row.display_kind !== "scheduled_result" || row.role !== "assistant") continue;
        if (!(typeof row.id === "string" && row.id) && !Number.isSafeInteger(row.id)) continue;
        if (sql("SELECT 1 FROM results WHERE session=? AND id=?").get(heartbeat, row.id)) continue;
        // node:sqlite binds numbers as REAL. Android matches the wire ID "9", not SQLite's "9.0".
        // Keep the existing results index encoding so upgrades never replay old heartbeats.
        if (!first) publish(heartbeat, "heartbeat", String(row.id));
        sql("INSERT INTO results VALUES(?,?)").run(heartbeat, row.id);
      }
      if (first) sql("INSERT INTO results VALUES(?,'')").run(heartbeat);
    },
    async deliver() {
      if (!sender) return;
      for (const { id } of sql("SELECT w.id FROM wakes w JOIN phones p USING(device) WHERE w.sent=0 AND p.token IS NOT NULL ORDER BY w.created LIMIT 100").all()) {
        const row = sql("SELECT p.device,p.token FROM phones p JOIN wakes w USING(device) WHERE w.id=?").get(id);
        if (!row?.token || !Object.hasOwn(devices, row.device)) continue;
        try {
          const outcome = await sender(row.token, id);
          if (outcome === "revoked") sql("DELETE FROM phones WHERE device=? AND token=?").run(row.device, row.token);
          if (outcome === "sent") sql("UPDATE wakes SET sent=1 WHERE id=?").run(id);
        } catch {
          // A retry sends the same opaque ID, even after an ambiguous provider response.
        }
      }
    },
  };
}
