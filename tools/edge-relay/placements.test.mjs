import { test } from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { randomBytes } from "node:crypto";
import { relay } from "./server.mjs";
import { enroll } from "./devices.mjs";

async function setup(t, db, apiKey = randomBytes(32).toString("hex")) {
  const devices = {};
  function pair() {
    const { id, hash, code } = enroll("https://chat.example.invalid", apiKey);
    devices[id] = hash;
    return { id, authorization: "Bearer dudan1." + code.split(".").slice(2).join(".") };
  }
  const android = pair(), windows = pair(), excluded = pair();
  const { server } = relay({ apiKey, devices, port: 1, file: ":memory:",
    placements: { file: db, devices: [android.id, windows.id], seedDevice: android.id } });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const stop = async () => {
    if (server.listening) {
      server.close();
      await once(server, "close");
    }
  };
  t.after(stop);
  async function call(device, body, status = 200) {
    const res = await fetch("http://127.0.0.1:" + server.address().port + "/v1/placements", {
      method: body ? "POST" : "GET", headers: { authorization: device.authorization, "content-type": "application/json" },
      body: body ? JSON.stringify(body) : undefined,
    });
    assert.equal(res.status, status);
    if (status === 200) return res.json();
  }
  return { android, windows, excluded, apiKey, call, stop };
}

test("Windows first, Android imports once, independent edits and stale replay across restarts", async t => {
  const dir = await mkdtemp(join(tmpdir(), "dudan-inbox-"));
  const file = join(dir, "inbox.sqlite");
  const { android, windows, call, stop, apiKey } = await setup(t, file);
  assert.deepEqual(await call(windows), { ready: false, rows: {} });
  assert.equal((await call(windows, { seed: {}, changes: { c2: { version: 0 } } })).ready, false);
  const seed = Object.fromEntries(Array.from({ length: 99 }, (_, i) => ["c" + (i + 1), { messageCount: 6 }]));
  await call(android, { seed });
  const first = await call(windows);
  assert.equal(Object.keys(first.rows).length, 99);
  assert.equal(first.rows.c0, undefined);
  const reopen = { changes: { c2: { version: 0 } } };
  await call(windows, reopen);
  assert.equal((await call(android, { seed })).rows.c2.value, null);
  const wakeAt = Date.now() + 600000;
  await call(android, { changes: { c2: { version: 1, value: { wakeAt } } } });
  assert.equal((await call(windows, reopen)).rows.c2.value.wakeAt, wakeAt);
  await call(windows, { changes: { c0: { version: 0, value: {} } } });
  assert.deepEqual((await call(android)).rows.c0.value, {});
  await stop();
  const again = await setup(t, file, apiKey);
  assert.equal((await again.call(again.windows)).rows.c2.version, 2);
  await again.stop();
  const other = await setup(t, file);
  assert.equal((await other.call(other.android)).ready, false);
  await other.stop();
  await rm(dir, { recursive: true });
});

test("only permitted pairings and placement fields, never proxy through to Booper", async t => {
  const { android, excluded, call } = await setup(t, ":memory:");
  await call({ authorization: "Bearer invalid" }, null, 401);
  await call(excluded, null, 404);
  for (const body of [
    { seed: { id: { title: "private" } } }, { changes: { id: { version: -1 } } },
    { seed: { id: { wakeAt: 123, messageCount: 5 } } }, { seed: { "../": {} } },
    { changes: { id: { version: 1, value: { messageCount: -1 } } } },
    { seed: {}, prompt: "text" },
  ]) await call(android, body, 400);
  assert.equal((await call(android)).ready, false);
});
