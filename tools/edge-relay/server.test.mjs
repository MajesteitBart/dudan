import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { generateKeyPairSync, randomBytes } from "node:crypto";
import { relay } from "./server.mjs";
import { enroll } from "./devices.mjs";
import { firebaseSender } from "./fcm.mjs";

async function listen(server) {
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return server.address().port;
}

async function fixture(t) {
  const apiKey = randomBytes(32).toString("base64url");
  const devices = {};
  function phone() {
    const { id, hash, code } = enroll("https://chat.example.invalid", apiKey);
    devices[id] = hash;
    const [, , name, key, proof] = code.split(".");
    return { authorization: "Bearer dudan1." + name + "." + key + "." + proof };
  }
  const headers = phone();
  const sent = [], received = [];
  const run = { run_id: "r1", session_id: "s1", status: "running" };
  const page = { session_id: "heartbeat", data: [] };
  const source = createServer((req, res) => {
    received.push(req);
    const json = body => res.end(JSON.stringify(body));
    if (req.url.startsWith("/api/sessions/heartbeat/messages")) return json(page);
    if (req.url === "/api/sessions/s1/messages") return json({ data: [], session_id: "s1" });
    if (req.url.endsWith("/events")) {
      res.writeHead(200, { "content-type": "text/event-stream" });
      return res.end('data: {"event":"run.started"}\n\n');
    }
    if (req.url === "/v1/capabilities") return json({ features: { desktop: true }, endpoints: {
      jobs: { method: "GET", path: "/api/jobs" }, runs: { method: "POST", path: "/v1/runs" },
    } });
    if (req.url === "/v1/runs" || req.url === "/v1/runs/r1") return json(run);
    if (req.url === "/v1/runs/r1/steer") return json({ run_id: "r1", accepted: true });
    res.writeHead(404);
    json({ error: { code: "missing", message: apiKey } });
  });
  const app = relay({
    apiKey, devices, port: await listen(source), file: ":memory:", heartbeat: "heartbeat",
    sender: async (token, w) => { sent.push({ token, w }); return "sent"; },
  });
  const base = "http://127.0.0.1:" + await listen(app.server);
  t.after(() => { app.server.close(); source.close(); app.store.close(); });
  const call = (path, method = "GET", body, auth = headers) =>
    fetch(base + path, { method, headers: auth, body: JSON.stringify(body) });
  return { ...app, headers, phone, call, apiKey, devices, sent, received, page, run };
}

test("both credentials, one origin, strict methods and paths, device limits and sanitized errors", async t => {
  const { call, headers, apiKey, received } = await fixture(t);
  const parts = headers.authorization.split(".");
  for (const auth of [{}, { authorization: "Bearer " + apiKey },
    { authorization: parts.with(2, "x".repeat(43)).join(".") },
    { authorization: parts.with(3, "y".repeat(43)).join(".") }]) {
    assert.equal((await call("/v1/capabilities", "GET", undefined, auth)).status, 401);
  }
  for (const [path, method] of [["/api/jobs"], ["/v1/runs/r1/stop"], ["/api/sessions/s1", "DELETE"],
    ["/api/sessions/s1/desktops"], ["/v1/admin"], ["/uploads", "POST"], ["/mcp"], ["/v1/runs/evil%2Fmore"],
    ["/v1/runs/r1/steer", "GET"], ["/api/sessions/s1/chat/stream", "POST"], ["/owner"]]) {
    assert.equal((await call(path, method)).status, 404);
  }
  assert.equal((await call("/v1/models", "GET", undefined, { ...headers, origin: "https://example.invalid" })).status, 404);
  assert.equal(received.length, 0);
  const capabilities = await (await call("/v1/capabilities")).json();
  assert.deepEqual(Object.keys(capabilities.endpoints), ["runs", "push_register"]);
  assert.equal(received[0].headers.authorization, "Bearer " + apiKey);
  assert.equal(received[0].headers["x-dudan-device"], undefined);
  assert.equal((await (await call("/v1/models")).text()).includes(apiKey), false);
  for (let i = 0; i < 30; i++) assert.equal((await call("/v1/runs/r1/steer", "POST", { input: "hi" })).status, 200);
  assert.equal((await call("/v1/runs/r1/steer", "POST", { input: "hi" })).status, 429);
});

test("messages preserve a run started through another connection", async t => {
  const { call, page } = await fixture(t);
  page.active_run_id = "external-run";
  const messages = await (await call("/api/sessions/heartbeat/messages")).json();
  assert.equal(messages.active_run_id, "external-run");
});

test("mobile chat, SSE, idempotency, completion, passive heartbeat, token refresh, revocation and wake ownership", async t => {
  const { call, phone, sent, received, tick, run, page } = await fixture(t);
  const register = token => call("/v1/push/devices", "POST", { token, platform: "android", instance: "test" });
  const first = await (await register("first-test-token-123")).json();
  const fresh = await (await register("fresh-test-token-123")).json();
  assert.equal(first.device_id, fresh.device_id);
  const old = { id: "yesterday", display_kind: "scheduled_result", role: "assistant", content: "private" };
  page.data.push(old);
  await tick();
  const body = { session_id: "s1", input: "synthetic" };
  const info = await (await call("/v1/runs", "POST", body)).json();
  assert.equal(info.run_id, "r1");
  const messages = async () => (await call("/api/sessions/s1/messages")).json();
  assert.equal((await messages()).active_run_id, "r1");
  assert.match(await (await call("/v1/runs/r1/events")).text(), /run.started/);
  const second = phone();
  await call("/v1/runs/r1/steer", "POST", { input: "now" }, { ...second, "idempotency-key": "repeat-this" });
  assert.equal(received.at(-1).headers["idempotency-key"], "repeat-this");
  await tick();
  assert.deepEqual(sent, []);
  run.status = "completed";
  run.output = "private answer";
  page.data.push({ ...old, id: "today" }, { ...old, id: "chat", display_kind: "ordinary" });
  await tick();
  await tick();
  assert.equal((await messages()).active_run_id, null);
  assert.equal(sent.length, 2);
  assert.ok(sent.every(i => i.token === "fresh-test-token-123" && /^[\w-]{32}$/.test(i.w)));
  const lookup = (index, auth) => call("/v1/push/wakes/" + sent[index].w, "GET", undefined, auth);
  assert.deepEqual(await (await lookup(0)).json(), { kind: "reply", session_id: "s1", run_id: "r1" });
  assert.deepEqual(await (await lookup(1)).json(), { kind: "heartbeat", session_id: "heartbeat", result_id: "today" });
  assert.equal((await lookup(0, second)).status, 404);
  const remove = "/v1/push/devices/" + fresh.device_id;
  await call(remove, "DELETE", undefined, second);
  assert.equal((await lookup(0)).status, 200);
  assert.equal((await call(remove, "DELETE")).status, 204);
  assert.equal((await lookup(0)).status, 404);
});

test("FCM HTTP v1 contains only an opaque wake, refreshes authorization and retires dead tokens", async () => {
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const requests = [];
  const send = firebaseSender({ project_id: "demo-app", client_email: "service@example.invalid", private_key: privateKey },
    async (url, options) => {
      requests.push({ url, options });
      if (url.includes("oauth2")) return Response.json({ access_token: "mock", expires_in: 3600 });
      if (requests.length === 2) return Response.json({ name: "sent" });
      return Response.json({ error: { details: [{ errorCode: "UNREGISTERED" }] } }, { status: 404 });
    });
  const wake = randomBytes(24).toString("base64url");
  assert.equal(await send("synthetic", wake), "sent");
  const message = JSON.parse(requests[1].options.body).message;
  assert.deepEqual(message.data, { v: "1", w: wake });
  assert.equal(message.notification, undefined);
  assert.equal(await send("expired", wake), "revoked");
  assert.equal(requests.length, 3);
});
