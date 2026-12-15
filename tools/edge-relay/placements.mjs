import { DatabaseSync } from "node:sqlite";
import { createHash } from "node:crypto";

const record = value => value !== null && typeof value === "object" && !Array.isArray(value);
const only = (obj, allowed) => record(obj) && Object.keys(obj).every(k => allowed.includes(k));
const validId = id => /^[a-zA-Z0-9_-]{1,256}$/.test(id);
const natural = n => Number.isSafeInteger(n) && n >= 0;
const valid = value => only(value, ["wakeAt", "messageCount"]) &&
  (value.wakeAt === undefined || natural(value.wakeAt)) &&
  (value.messageCount === undefined || natural(value.messageCount)) &&
  !(value.wakeAt !== undefined && value.messageCount !== undefined);
const entries = (obj, check) => record(obj) && Object.entries(obj).every(([id, v]) => validId(id) && check(v));

// One private profile per relay. Pairings share a profile, never a credential or a client-supplied namespace.
export function placementStore({ file, seedDevice, devices }, apiKey) {
  if (!file || !devices.includes(seedDevice) || !devices.every(id => /^[a-f0-9]{32}$/.test(id))) {
    throw new Error("Invalid placement device configuration");
  }
  const allowed = new Set(devices);
  const scope = createHash("sha256").update("dudan-placements-v1\0").update(apiKey).digest("hex");
  const db = new DatabaseSync(file);
  db.exec("CREATE TABLE IF NOT EXISTS inbox(scope TEXT PRIMARY KEY, rows TEXT NOT NULL)");
  const load = db.prepare("SELECT rows FROM inbox WHERE scope=?");
  const save = db.prepare("INSERT OR REPLACE INTO inbox(scope, rows) VALUES(?, ?)");
  return {
    close: () => db.close(),
    handle(device, body, send) {
      if (!allowed.has(device)) return send(404);
      if (body && (!only(body, ["seed", "changes"]) ||
          (body.seed !== undefined && !entries(body.seed, valid)) ||
          (body.changes !== undefined && !entries(body.changes, row =>
            only(row, ["version", "value"]) && natural(row.version) &&
            (row.value == null || valid(row.value)))))) return send(400);
      // Synchronous transaction. A lost response or two simultaneous first launches cannot reseed.
      db.exec("BEGIN IMMEDIATE");
      let answer;
      try {
        const previous = load.get(scope);
        const ready = !!previous || (device === seedDevice && !!body?.seed);
        const rows = new Map(previous ? Object.entries(JSON.parse(previous.rows)) : []);
        let dirty = false;
        if (ready && !previous) {
          for (const [id, value] of Object.entries(body.seed)) rows.set(id, { version: 0, value });
          dirty = true;
        }
        if (ready) {
          for (const [id, { version, value }] of Object.entries(body?.changes ?? {})) {
            if ((rows.get(id)?.version ?? 0) !== version) continue;
            // Keep reopens as tombstones so a stale client cannot silently settle again.
            rows.set(id, { version: version + 1, value: value ?? null });
            dirty = true;
          }
        }
        answer = { ready, rows: Object.fromEntries(rows) };
        if (dirty) save.run(scope, JSON.stringify(answer.rows));
        db.exec("COMMIT");
      } catch (error) {
        db.exec("ROLLBACK");
        throw error;
      }
      return send(200, answer);
    },
  };
}
