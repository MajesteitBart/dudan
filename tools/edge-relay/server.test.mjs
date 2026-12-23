import { mkdtemp, mkdir, writeFile, rm, link, symlink } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { createHash, generateKeyPairSync, randomBytes } from "node:crypto";
import { relay } from "./server.mjs";
import { cleanTitle, projectList, titleCache } from "./titles.mjs";
import { enroll } from "./devices.mjs";
import { firebaseSender } from "./fcm.mjs";

async function listen(server) {
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return server.address().port;
}

async function fixture(t, options = {}) {
  const apiKey = randomBytes(32).toString("base64url");
  const devices = {};
  function phone() {
    const { id, hash, code } = enroll("https://chat.example.invalid", apiKey);
    devices[id] = hash;
    const [, , name, key, proof] = code.split(".");
    return { authorization: "Bearer dudan1." + name + "." + key + "." + proof };
  }
  const headers = phone();
  const other = phone();
  const { files, tasks, skills, extended, settings, desktop, images, live, handler, named, ...config } = options;
  let stored = Buffer.alloc(0);
  const sent = [], received = [];
  const run = { run_id: "r1", session_id: "s1", status: "running" };
  const page = { session_id: "heartbeat", data: [] };
  const source = createServer(async (req, res) => {
    received.push(req);
    const json = body => res.end(JSON.stringify(body));
    if (handler && req.url !== "/v1/capabilities") return handler(req, res, json);
    if (req.url === "/v1/skills/read-me") {
      return json({ name: "read-me", body: "# Example", content: apiKey, path: apiKey, linked_files: [apiKey] });
    }
    if (req.url === "/v1/skills/wrong") return json({ name: "other", body: apiKey });
    if (tasks && req.url === "/api/jobs?include_disabled=true") {
      return json({ jobs: [{
        id: "brief", name: "Morning brief", schedule: { expr: "0 9 * * *", extra: apiKey }, enabled: true,
        paused: false, state: "scheduled", prompt: apiKey, editable: true, edit_note: apiKey, deliver: apiKey,
        session_id: "task-brief", next_run_at: { unexpected: apiKey },
      }], delivery_targets: [apiKey] });
    }
    if (files) {
      const id = "e".repeat(32);
      if (req.url === "/health") return json({ ok: true, max_bytes: 262144000, chunk_bytes: 8388608, server: apiKey });
      if (req.url === "/uploads") {
        res.writeHead(201);
        return json({ id, offset: 0, size: 5, chunk_bytes: 8388608 });
      }
      if (req.url.split("?")[0] === "/uploads/" + id) {
        if (req.method === "DELETE") { res.writeHead(204); return res.end(); }
        if (req.method === "PUT") {
          if (req.url.split("=")[1] !== String(stored.length)) {
            res.writeHead(409);
            return json({ error: { code: "offset_mismatch", message: apiKey }, offset: stored.length });
          }
          for await (const data of req) stored = Buffer.concat([stored, data]);
        }
        return json({ complete: stored.length === 5, offset: stored.length, path: "/fixture/test.pdf",
          sha256: createHash("sha256").update(stored).digest("hex") });
      }
    }
    if (req.url.startsWith("/api/sessions/heartbeat/messages")) return json(page);
    if (req.url === "/api/sessions/s1/messages") return json({ data: [], session_id: "s1" });
    if (req.url.endsWith("/events")) {
      res.writeHead(200, { "content-type": "text/event-stream" });
      return res.end('data: {"event":"run.started"}\n\n');
    }
    if (req.url === "/v1/capabilities") return json({ features: { desktop: {
      supported: true, version: 1, transports: ["png-poll", "private"], control: true, endpoint: apiKey,
    }, live: { version: 1, transport: "webrtc", agent: "Robin", video: true, screen: true, confirmed_still: true, voices: ["marin", "cedar", {}, "bad!"], default_voice: "marin", private: apiKey },
    private: apiKey }, endpoints: {
      skill: { method: "GET", path: "/v1/skills/{name}" },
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
    titleDevices: named ? Object.keys(devices).slice(0, 1) : [],
    skillFileDevices: extended ? Object.keys(devices).slice(0, 1) : [],
    taskSettingsDevices: settings ? Object.keys(devices).slice(0, 1) : [],
    taskPromptDevices: extended ? Object.keys(devices).slice(0, 1) : [],
    skillDevices: skills ? Object.keys(devices).slice(0, 1) : [],
    taskDevices: tasks ? Object.keys(devices).slice(0, 1) : [],
    uploadDevices: files ? Object.keys(devices) : [],
    liveDevice: live ? Object.keys(devices)[0] : undefined,
    desktopDevices: desktop ? Object.keys(devices).slice(0, 1) : [],
    imageDevices: images ? Object.keys(devices).slice(0, 1) : [],
    ...config,
  });
  const base = "http://127.0.0.1:" + await listen(app.server);
  t.after(() => { app.server.close(); source.close(); app.store.close(); });
  const call = (path, method = "GET", body, auth = headers) =>
    fetch(base + path, { method, headers: auth, body: JSON.stringify(body) });
  return { ...app, base, headers, other, phone, call, apiKey, devices, sent, received, page, run };
}

test("titles are asynchronous, Fold-only and never mutate chats or overwrite a rename", async t => {
  const opening = "Kun je de agenda van volgende week samenvatten?";
  const chat = { source: "dudan", started_at: 4, title: null, id: "dudan_123", preview: opening, run_count: 1 };
  let release;
  const prompts = [];
  const { call, other, received } = await fixture(t, {
    named: true, titles: { file: ":memory:", generate: text => {
      prompts.push(text);
      return new Promise(resolve => { release = resolve; });
    } },
    handler: (_, res, json) => json({ data: [chat,
      { ...chat, id: "dudan_b", job_id: "job" }, { ...chat, id: "dudan_c", title: "Keep" },
      { ...chat, id: "dudan_d", preview: "[Background worker batch bat_123 finished: 3 of 3" },
      { ...chat, id: "dudan_e", preview: "token=private keep this out of titles" },
      { ...chat, id: "dudan_f", preview: "[The user sent a video attachment: 'test'" },
      { ...chat, id: "dudan_g", archived: true }, { ...chat, id: "dudan_h", source: "other" },
    ] }),
  });
  const list = async auth => (await call("/api/sessions?limit=100", "GET", undefined, auth)).json();
  assert.equal((await list(other)).titles_pending, undefined);
  assert.deepEqual(prompts, []);
  assert.equal((await list()).titles_pending, true);
  assert.equal((await list()).data[0].title, null);
  assert.deepEqual(prompts, [opening]);
  chat.title = "Mijn titel";
  release("Agenda volgende week");
  assert.equal((await list()).data[0].title, "Mijn titel");
  chat.title = null;
  const result = await list();
  assert.equal(result.titles_pending, undefined);
  assert.deepEqual(result.data[0], { ...chat, title: "Agenda volgende week" });
  assert.equal((await list(other)).data[0].title, null);
  assert.ok(received.every(req => req.method === "GET" && req.url.startsWith("/api/sessions?")));
});

test("bad model output falls back and a changed opening never gets a stale title", async t => {
  assert.equal(cleanTitle("Herfstvakantie 2026 Midden [end of text]\n\n\n"), "Herfstvakantie 2026 Midden");
  for (const bad of ["", "A".repeat(71), "<b>html", "one\ntwo", "Title: Title", "x\u202ey", "token=secret"]) {
    assert.equal(cleanTitle(bad), null);
  }
  const texts = [];
  const cache = titleCache({ file: ":memory:", generate: async text => { texts.push(text); return "**incorrect**"; } });
  t.after(() => cache.close());
  const row = { source: "dudan", id: "dudan_123", started_at: 1, run_count: 1,
    preview: "<annotated_image>\nBundle: abc\n1. Put the toolbar at the very top" };
  cache.apply("p", { data: [row] });
  await new Promise(resolve => setImmediate(resolve));
  cache.apply("p", { data: [row] });
  assert.equal(row.title, undefined);
  row.preview = "Review the app release notes [The user sent a document: 'private'";
  cache.apply("p", { data: [row] });
  assert.deepEqual(texts, ["Put the toolbar at the very top", "Review the app release notes"]);
});

const PROJECTS = { Website: "The public site", Garden: "Plants and sheds" };
const said = (...texts) => ({ data: texts.map(content => ({ role: "user", content })) });
const settle = () => new Promise(resolve => setTimeout(resolve, 5));

test("chats are filed by their name and first messages, under the owner's projects and nothing else", async t => {
  const chat = { source: "dudan", started_at: 4, last_active: 5, title: "New homepage", id: "dudan_1", run_count: 1 };
  const rows = () => [chat, { ...chat, id: "dudan_2", title: "Say Garden" }, { ...chat, id: "dudan_3", title: null, preview: "Hey Clark" },
    { ...chat, id: "dudan_4", title: "Task", job_id: "job" }, { ...chat, id: "dudan_5", title: "Mine", project: "Upstream" },
    { ...chat, id: "dudan_7", source: "other" }].map(row => ({ ...row }));
  const spoken = { data: [{ role: "user", content: "Hey Clark" }, { role: "assistant", content: "Private answer" },
    { role: "user", content: [{ type: "text", text: "Where do I put the new shed?" }, { type: "image_url", image_url: "data:x" }] },
    { role: "user", content: "token=private keep this out of filing" },
    { role: "user", content: "Compare https://www.sheds.example/list?user=me please" }] };
  const asked = [], reads = [];
  const { call, other } = await fixture(t, {
    named: true, titles: { file: ":memory:", projects: projectList(PROJECTS), generate: assert.fail, classify: async text => {
      asked.push(text);
      return text.startsWith("Say") ? "I obey: Garden" : /shed/.test(text) ? "Garden" : "Website [end of text]";
    } },
    handler: (req, res, json) => {
      if (!req.url.includes("/messages")) return json({ data: rows() });
      reads.push(req.url);
      return json(req.url.includes("dudan_3/") ? spoken : said());
    },
  });
  const list = async auth => (await call("/api/sessions?limit=100", "GET", undefined, auth)).json();
  const filed = page => page.data.map(row => row.project);
  assert.deepEqual(filed(await list(other)), [undefined, undefined, undefined, undefined, "Upstream", undefined]);
  assert.deepEqual(reads, []);
  const first = await list();
  assert.equal(first.titles_pending, true);
  assert.equal(first.data[0].project, undefined);
  await settle(); await settle(); await settle();
  const done = await list();
  assert.equal(done.titles_pending, undefined);
  assert.deepEqual(filed(done), ["Website", undefined, "Garden", undefined, "Upstream", undefined]);
  assert.deepEqual(done.data.map(row => row.title), rows().map(row => row.title));
  assert.deepEqual(asked, ["New homepage", "Say Garden", "Where do I put the new shed?\nCompare sheds.example please"]);
  assert.deepEqual(reads, ["1", "2", "3"].map(n => `/api/sessions/dudan_${n}/messages?order=oldest&limit=20`));
});

test("a filed chat stays put while one without a project gets another look when it grows", async t => {
  const dir = await mkdtemp(join(tmpdir(), "dudan-projects-"));
  t.after(() => rm(dir, { recursive: true }));
  const row = { source: "dudan", id: "dudan_1", started_at: 1, last_active: 1, run_count: 1, title: "Notes" };
  let asked = 0, answer = "None";
  async function list(change, projects = PROJECTS) {
    const cache = titleCache({ file: join(dir, "titles.sqlite"), projects, generate: assert.fail,
      read: async () => said(), classify: async () => { asked++; return answer; } });
    let page;
    for (let i = 0; i < 2; i++) { page = { data: [{ ...row, ...change }] }; cache.apply("p", page); await settle(); }
    cache.close();
    return page.data[0].project;
  }
  assert.equal(await list({}), undefined);
  answer = "Garden";
  assert.equal(await list({}), undefined);
  assert.equal(asked, 1);
  assert.equal(await list({ last_active: 2 }), "Garden");
  answer = "Website";
  assert.equal(await list({ last_active: 3 }), "Garden");
  assert.equal(asked, 2);
  assert.equal(await list({ last_active: 3, title: "Homepage" }), "Website");
  assert.equal(await list({ last_active: 3 }, { ...PROJECTS, Home: "The house" }), "Website");
  assert.equal(asked, 4);
});

test("a message during filing cannot move a chat, and nothing starts after closing", async t => {
  const answers = ["Garden", "Website"], waiting = [];
  const cache = titleCache({ file: ":memory:", projects: PROJECTS, generate: assert.fail, read: async () => said(),
    classify: () => new Promise(resolve => waiting.push(() => resolve(answers.shift()))) });
  const row = { source: "dudan", id: "dudan_1", started_at: 1, run_count: 1, title: "Notes" };
  const list = last_active => { const page = { data: [{ ...row, last_active }] }; cache.apply("p", page); return page.data[0].project; };
  list(1); await settle();
  list(2);
  waiting.shift()(); await settle();
  assert.equal(list(2), "Garden");
  assert.equal(waiting.length, 0);
  cache.close();

  let release;
  const closing = titleCache({ file: ":memory:", projects: PROJECTS, generate: assert.fail, classify: assert.fail,
    read: () => new Promise(resolve => { release = resolve; }) });
  closing.apply("p", { data: [{ ...row, last_active: 1 }] });
  await settle();
  closing.close();
  release(said());
  await settle();
});

test("a chat that cannot be read does not hold up the others, and an empty one never reaches the model", async t => {
  const reads = [];
  const cache = titleCache({ file: ":memory:", projects: PROJECTS, generate: assert.fail, classify: assert.fail,
    read: async path => { reads.push(path); if (path.includes("dudan_1")) throw new Error("gone"); return said("Hoi"); } });
  t.after(() => cache.close());
  const row = { source: "dudan", started_at: 1, last_active: 1, run_count: 1 };
  let page;
  for (let i = 0; i < 3; i++) { page = { data: [{ ...row, id: "dudan_1" }, { ...row, id: "dudan_2" }] }; cache.apply("p", page); await settle(); }
  assert.deepEqual(reads.map(path => path.match(/dudan_\d/)[0]), ["dudan_1", "dudan_2"]);
  assert.equal(page.titles_pending, undefined);
});

test("a new chat gets its title before older chats are filed, also while filing fails", async t => {
  const order = [];
  const cache = titleCache({ file: ":memory:", projects: PROJECTS, read: async () => said(),
    generate: async () => { order.push("title"); return "Dry summer plants"; },
    classify: async text => { order.push(text); throw new Error("no model"); } });
  t.after(() => cache.close());
  const row = { source: "dudan", started_at: 1, last_active: 1, run_count: 1 };
  const list = async () => {
    const page = { data: [{ ...row, id: "dudan_1", title: "First" }, { ...row, id: "dudan_2", preview: "Which plants survive a dry summer?" }] };
    cache.apply("p", page);
    await settle();
    return page;
  };
  await list();
  assert.deepEqual(order, ["title", "First"]);
  const page = await list();
  assert.deepEqual(page.data.map(chat => chat.title), ["First", "Dry summer plants"]);
  assert.equal(page.titles_pending, undefined);
});

test("a broken project list stops the relay from starting", () => {
  for (const bad of [null, [], {}, { None: "x" }, { "": "x" }, { A: "" }, { 'A"B': "x" }, { "A\n": "x" }, { A: 1 }, { ["A".repeat(41)]: "x" },
    Object.fromEntries(Array.from({ length: 16 }, (_, i) => ["P" + i, "x".repeat(200)]))]) {
    assert.throws(() => projectList(bad), /Invalid project list/);
  }
});

test("only an opted-in phone can read the requested skill body", async t => {
  const { call, headers, other, received } = await fixture(t, { skills: true });
  const path = "/v1/skills/read-me";
  assert.equal((await call(path, "GET", undefined, {})).status, 401);
  assert.equal((await call(path, "GET", undefined, other)).status, 404);
  assert.equal((await call(path, "POST", {})).status, 404);
  for (const suffix of ["?files=1", "/extra", "%2fsecret", "%5c..", "%252F", "%00", "%ZZ"]) {
    assert.ok([400, 404].includes((await call(path + suffix)).status));
  }
  assert.equal(received.length, 0);
  assert.deepEqual(await (await call(path)).json(), { name: "read-me", body: "# Example" });
  assert.equal((await call("/v1/skills/wrong")).status, 502);
  assert.equal((await call("/v1/skills/missing")).status, 404);
  const caps = async auth => (await (await call("/v1/capabilities", "GET", undefined, auth)).json()).endpoints;
  assert.equal((await caps(headers)).skill.path, "/v1/skills/{name}");
  assert.equal((await caps(other)).skill, undefined);
  const off = await fixture(t);
  assert.equal((await off.call(path)).status, 404);
});

test("only an opted-in phone sees scalar task summaries, with no passthrough to jobs", async t => {
  const { call, headers, other, received } = await fixture(t, { tasks: true });
  const path = "/v1/task-summaries";
  assert.equal((await call(path, "GET", undefined, other)).status, 404);
  assert.equal((await call(path, "GET", undefined, {})).status, 401);
  assert.equal((await call(path, "GET", undefined, { ...headers, origin: "https://example.invalid" })).status, 404);
  assert.equal((await call(path + "?debug=true")).status, 400);
  assert.equal((await call(path, "POST", {})).status, 404);
  for (const route of ["/api/jobs", "/api/jobs/brief", path + "/brief"]) {
    assert.equal((await call(route)).status, 404);
    assert.equal((await call(route, "DELETE")).status, 404);
  }
  assert.equal(received.length, 0);
  assert.deepEqual(await (await call(path)).json(), { jobs: [{
    id: "brief", name: "Morning brief", schedule: "0 9 * * *", timezone: null,
    enabled: true, paused: false, editable: false, state: "scheduled",
    session_id: "task-brief", next_run_at: null, last_run_at: null, last_shadow: false,
  }] });
  assert.equal(received[0].method, "GET");
  const caps = async auth => (await (await call("/v1/capabilities", "GET", undefined, auth)).json()).endpoints;
  assert.equal((await caps(headers)).task_summaries.path, path);
  assert.equal((await caps(other)).task_summaries, undefined);
  assert.equal((await (await fixture(t)).call(path)).status, 404);
});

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

test("paired chat forwards a screen replay reference only in the turn instructions", async t => {
  let upstream;
  const { call } = await fixture(t, { handler: async (req, res, json) => {
    let data = "";
    for await (const chunk of req) data += chunk;
    upstream = JSON.parse(data);
    json({ run_id: "r1", session_id: "s1", status: "running" });
  } });
  const body = { session_id: "s1", input: "What changed?", instructions: "mcp__replay__screen_frame pin " + "a".repeat(64) };
  assert.equal((await call("/v1/runs", "POST", body)).status, 200);
  assert.deepEqual(upstream, body);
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

test("private wakes wait for new replies, survive reconnect and isolate acknowledgements", async t => {
  const { call, run, page, tick, phone, sent, store } = await fixture(t, { sender: null, privateWake: true, waitMs: 200 });
  const next = "/v1/push/next";
  const caps = await (await call("/v1/capabilities")).json();
  assert.equal(caps.endpoints.push_next.path, next);
  assert.equal(caps.endpoints.push_register, undefined);
  assert.equal((await call(next, "GET", undefined, {})).status, 401);
  assert.equal((await call(next)).status, 204);
  const old = { id: "yesterday", display_kind: "scheduled_result", role: "assistant", content: "private" };
  page.data.push(old);
  await tick();
  store.track("r1", "s1");
  const pending = call(next);
  run.status = "completed";
  run.output = "secret reply";
  page.data.push({ ...old, id: 9 });
  await tick();
  const wake = await (await pending).json();
  assert.deepEqual(Object.keys(wake), ["v", "w"]);
  assert.match(wake.w, /^[\w-]{32}$/);
  const ref = "/v1/push/wakes/" + wake.w;
  const other = phone();
  assert.equal((await call(ref, "GET", undefined, other)).status, 404);
  assert.equal((await call(ref, "DELETE", undefined, other)).status, 204);
  assert.deepEqual(await (await call(next)).json(), wake);
  assert.equal((await (await call(ref)).json()).run_id, "r1");
  assert.equal((await call(ref, "DELETE")).status, 204);
  const second = "/v1/push/wakes/" + (await (await call(next)).json()).w;
  assert.equal((await (await call(second)).json()).result_id, "9");
  assert.equal((await call(second, "DELETE")).status, 204);
  await tick();
  assert.equal((await call(next)).status, 204);
  assert.deepEqual(sent, []);
});

test("paired uploads are opt-in, scoped to their creator and retryable across interrupted chunks", async t => {
  const { call, headers, other, phone, received, apiKey, base } = await fixture(t, { files: true });
  const start = { name: "test.pdf", size: 5, mime: "application/pdf" };
  const create = (file, auth = headers) => call("/uploads", "POST", file, { ...auth, "content-type": "application/json" });
  const put = (handle, offset, data, auth = headers) => fetch(base + handle + "?offset=" + offset, {
    method: "PUT", headers: { ...auth, "content-type": "application/octet-stream" }, body: Buffer.from(data),
  });
  assert.equal((await call("/health", "GET", undefined, {})).status, 401);
  assert.equal((await create(start, phone())).status, 404);
  assert.equal((await create(start, { ...headers, origin: "https://example.invalid" })).status, 404);
  assert.equal((await create({ ...start, path: "/etc" })).status, 400);
  assert.equal((await create({ ...start, size: 262144001 })).status, 413);
  assert.equal((await call("/uploads/" + "f".repeat(32))).status, 404);
  assert.equal(received.length, 0);
  assert.deepEqual(await (await call("/health")).json(), { ok: true, max_bytes: 262144000, chunk_bytes: 2097152 });
  const created = await create(start);
  assert.equal(created.status, 201);
  const info = await created.json();
  assert.equal(info.chunk_bytes, 2097152);
  const handle = "/uploads/" + info.id;
  const wrong = handle.slice(0, -1) + (handle.endsWith("a") ? "b" : "a");
  for (const method of ["GET", "DELETE"]) {
    assert.equal((await call(handle, method, undefined, other)).status, 404);
    assert.equal((await call(wrong, method)).status, 404);
  }
  assert.equal((await put(handle, 0, "x", other)).status, 404);
  assert.equal((await put(handle, "0&offset=0", "x")).status, 400);
  assert.equal((await put(handle, "0?junk", "x")).status, 400);
  assert.equal((await put(handle, 0, Buffer.alloc(2097153))).status, 413);
  assert.equal(received.length, 2);
  assert.deepEqual(await (await put(handle, 0, "ab")).json(), { offset: 2, complete: false });
  const conflict = await put(handle, 0, "ab");
  assert.equal(conflict.status, 409);
  assert.deepEqual(await conflict.json(), { offset: 2, error: { code: "offset_mismatch" } });
  assert.equal((await (await call(handle)).json()).offset, 2);
  const final = await (await put(handle, 2, "cde")).json();
  assert.equal(final.path, "/fixture/test.pdf");
  assert.equal(final.sha256, createHash("sha256").update("abcde").digest("hex"));
  assert.deepEqual(await (await put(handle, 5, "")).json(), final);
  assert.equal((await call(handle, "DELETE")).status, 204);
  assert.ok(received.every(req => req.headers.authorization === "Bearer " + apiKey && !req.url.includes(".")));
});

// Generated 2x2 red PNG.
const png = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGP8zwACTGCSAQANHQEDgslx/wAAAABJRU5ErkJggg==";
const screen = "/api/sessions/s1/desktops/d1";
const stream = "/api/sessions/s1/chat/stream";
const viewer = "test-viewer-123456";
const grant = "g".repeat(43), lease = "l".repeat(43);
const jsonType = { "content-type": "application/json; charset=utf-8" };

test("desktop and image paths require separate opt-ins and expose only PNG capabilities", async t => {
  const { call, headers, other, received } = await fixture(t, { desktop: true, files: true });
  const caps = async auth => (await (await call("/v1/capabilities", "GET", undefined, auth)).json()).features;
  assert.deepEqual(await caps(headers), { desktop: { supported: true, version: 1, transports: ["png-poll"], control: true } });
  assert.equal(await caps(other), undefined);
  for (const [path, method] of [[screen, "GET"], [screen + "/frame", "GET"], [screen + "/input", "POST"],
    [screen + "/acquire", "POST"], [screen + "/handback", "POST"]]) {
    assert.equal((await call(path, method, undefined, other)).status, 404);
    assert.equal((await call(path, method, undefined, {})).status, 401);
  }
  assert.equal((await call(stream, "POST")).status, 404);
  assert.equal((await call(screen + "/stop", "POST")).status, 404);
  assert.equal((await call(screen + "/grant?extra", "POST")).status, 400);
  assert.equal((await call(screen + "/frame", "GET", undefined, { ...headers, origin: "https://example.invalid" })).status, 404);
  assert.equal(received.length, 2);
});

test("desktop viewer is scoped, PNG is private and input never retries", async t => {
  let owner, accepted = 0;
  const { call, headers, received } = await fixture(t, { desktop: true, handler: async (req, res, json) => {
    const who = req.headers["x-desktop-viewer"];
    const action = req.url.split("/").at(-1);
    const deny = (status, code) => { res.statusCode = status; json({ error: { code, message: "private" } }); };
    if (action === "grant") { owner = who; return json({ grant }); }
    if (action === "frame") {
      if (who !== owner || req.headers["x-desktop-grant"] !== grant) return deny(403, "desktop_grant_invalid");
      const data = Buffer.from(png, "base64");
      res.writeHead(200, { "content-type": "image/png", "content-length": data.length,
        "x-desktop-frame-at": "1234", "set-cookie": "private" });
      return res.end(data);
    }
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    if (action === "acquire") return json({ lease, epoch: 2 });
    if (action === "handback" && body.epoch === 3 && !body.lease) return json({ agent_paused: false });
    if (who !== owner || body.lease !== lease) return deny(403, "desktop_lease_invalid");
    if (action === "release") return json({ agent_paused: true, epoch: 3 });
    if (action === "input") {
      if (body.sequence !== accepted + 1 || body.epoch !== 2) return deny(409, "desktop_stale_input");
      accepted++;
    }
    json({ accepted: true });
  } });
  const a = { ...headers, ...jsonType, "x-desktop-viewer": viewer, cookie: "secret" };
  const b = { ...a, "x-desktop-viewer": viewer + "2" };
  const post = (action, body, auth = a) => call(screen + "/" + action, "POST", body, auth);
  const frame = auth => call(screen + "/frame", "GET", undefined, auth);
  assert.equal((await post("grant", {}, headers)).status, 400);
  assert.equal((await frame(a)).status, 403);
  assert.equal((await post("acquire", { lease })).status, 400);
  assert.equal((await post("input", { lease, sequence: 1, epoch: 2, input: { kind: "scroll", dx: 21, dy: 0 } })).status, 400);
  assert.equal((await post("input", { text: "x".repeat(16384) })).status, 413);
  assert.equal(received.length, 0);
  assert.equal((await (await post("grant", {})).json()).grant, grant);
  assert.notEqual(owner, viewer);
  assert.equal(received[0].headers.cookie, undefined);
  assert.equal((await frame({ ...b, "x-desktop-grant": grant })).status, 403);
  const live = await frame({ ...a, "x-desktop-grant": grant });
  assert.equal(live.headers.get("cache-control"), "no-store");
  assert.equal(live.headers.get("set-cookie"), null);
  assert.equal(live.headers.get("x-desktop-frame-at"), "1234");
  assert.equal(Buffer.from(await live.arrayBuffer()).toString("base64"), png);
  assert.equal((await (await post("acquire", {})).json()).lease, lease);
  assert.equal((await post("renew", { lease }, b)).status, 403);
  for (let i = 0; i < 60; i++) {
    if (i % 5 === 0) assert.equal((await call("/v1/capabilities")).status, 200);
    if (i % 25 === 0) assert.equal((await post("grant", {})).status, 200);
    assert.equal((await post("renew", { lease })).status, 200);
    assert.equal((await frame({ ...a, "x-desktop-grant": grant })).status, 200);
  }
  const input = { lease, sequence: 1, epoch: 2, input: { kind: "tap", x: 1, y: 1, toX: 1, toY: 1 } };
  assert.equal((await post("input", input)).status, 200);
  const stale = await post("input", input);
  assert.equal(stale.status, 409);
  assert.equal((await stale.json()).error.code, "desktop_stale_input");
  assert.equal(received.filter(r => r.url.endsWith("/input")).length, 2);
  assert.equal((await (await post("release", { lease })).json()).agent_paused, true);
  assert.equal((await (await post("handback", { epoch: 3 })).json()).agent_paused, false);
});

test("inline photos use authenticated SSE, independently of uploads", async t => {
  let sent;
  const { call, headers, other, received } = await fixture(t, { images: true, handler: async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    sent = JSON.parse(raw);
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.end("event: done\ndata: {}\n\n");
  } });
  const image = url => ({ type: "image_url", image_url: { url } });
  const photo = image("data:image/png;base64," + png);
  const post = (body, auth = headers) => call(stream, "POST", body, { ...auth, ...jsonType });
  assert.equal((await post({ message: [photo] }, other)).status, 404);
  assert.equal((await call("/health")).status, 404);
  assert.equal((await call(screen)).status, 404);
  for (const body of [{ message: "plain" }, { message: [image("https://example.invalid")] },
    { message: [photo], reply_to: "other" }, { message: Array(9).fill(photo) },
    { message: [image("data:image/png;base64,AAAA")] }]) assert.equal((await post(body)).status, 400);
  assert.equal(received.length, 0);
  const body = { message: [{ type: "text", text: "Describe" }, photo], system_message: "test" };
  const response = await post(body);
  assert.equal(response.headers.get("content-type"), "text/event-stream");
  assert.match(await response.text(), /event: done/);
  assert.deepEqual(sent, body);
  assert.equal(received[0].headers.accept, "text/event-stream");
  const large = Buffer.alloc(5 * 1024 * 1024 + 1);
  Buffer.from(png, "base64").copy(large);
  const turn = bytes => ({ message: [image("data:image/png;base64," + bytes.toString("base64"))] });
  assert.equal((await post(turn(large))).status, 400);
  assert.equal((await post(turn(large.subarray(0, -1)))).status, 200);
});

test("prompt and resource permissions are separate from task and skill summaries", async t => {
  const skillRoot = await mkdtemp(join(tmpdir(), "dudan-skills-"));
  t.after(() => rm(skillRoot, {recursive:true, force:true}));
  const folder = join(skillRoot, "work", "demo");
  await mkdir(join(folder, "references"), {recursive:true});
  await mkdir(join(folder, "nested"));
  for (const [file, value] of Object.entries({
    "SKILL.md":"actual", "references/guide.md":"sample", "check.sh":"echo test",
    "nested/SKILL.md":"another", "nested/no.md":"private", ".env":"test",
    "credentials.json":"hidden", "bad.txt":"token=0123456789abcdef", "binary.txt":"a\0b",
  })) await writeFile(join(folder, file), value);
  await link(join(folder, "SKILL.md"), join(skillRoot, "old.md"));
  let content = "actual", promptText = "a brief";
  const config = {skills:true, tasks:true, extended:true, skillRoot,
    handler(req, res, json) {
      if (req.url === "/api/jobs/demo") return json({job:{id:"demo", prompt:promptText, private:true}});
      if (req.url === "/v1/skills/demo") return json({name:"demo", path:"work/demo/SKILL.md", content, body:"demo"});
      res.writeHead(404).end();
    }};
  const { call, other } = await fixture(t, config);
  const prompt = "/v1/task-prompts/demo";
  const path = "/v1/skill-files/demo?path=";
  const guide = path + "references%2Fguide.md";
  const off = await fixture(t, {...config, extended:false});
  for (const route of [prompt, guide]) {
    assert.equal((await off.call(route)).status,404);
    assert.equal((await call(route,"GET",undefined,other)).status,404);
    assert.equal((await call(route,"POST",{})).status,404);
    assert.equal((await call(route,"GET",undefined,{})).status,401);
  }
  assert.equal((await call(guide)).status,404);
  await rm(join(skillRoot, "old.md"));
  await symlink(skillRoot, join(folder, "loop"), "junction");
  assert.deepEqual(await (await call(prompt)).json(),{id:"demo",prompt:"a brief"});
  assert.equal((await call(prompt+"?more=true")).status,400);
  assert.equal((await call(guide+"&path=check.sh")).status,400);
  assert.deepEqual(await (await call("/v1/skills/demo")).json(),
    {name:"demo", body:"demo", linked_files:["bad.txt","binary.txt","check.sh","references/guide.md"]});
  assert.deepEqual(await (await call(guide)).json(), {name:"demo",path:"references/guide.md",body:"sample"});
  for (const f of ["../demo/check.sh","SKILL.md","bad.txt","binary.txt","nested/no.md","credentials.json",
    ".env","loop/work/demo/check.sh","references\\guide.md"]) assert.equal((await call(path+encodeURIComponent(f))).status,404, f);
  const prose = "Use the endpoint with bearer authentication and a JSON payload.";
  await writeFile(join(folder, "references/guide.md"), prose);
  assert.equal((await (await call(guide)).json()).body, prose);
  for (const sample of ["password=hunter2", "Authorization: Basic dXNlcjpwYXNz",
    "Authorization: Bearer authentication", "Bearer authentication", "with bearer authentication123",
    "with bearer authentication.abcdef", "with bearer abcdef1234", prose + "\nBearer abcdef1234",
    prose + "\napi_key=12345678"]) {
    promptText = sample;
    await writeFile(join(folder, "references/guide.md"), sample);
    assert.equal((await call(guide)).status,404);
    assert.deepEqual(await (await call(prompt)).json(),{id:"demo",prompt:null});
  }
  content = "different";
  assert.equal((await call(guide)).status,404);
});

test("task configuration requires separate opt-in and only projects known model and limit fields", async t => {
  const home = await mkdtemp(join(tmpdir(), "dudan-config-"));
  t.after(() => rm(home, { recursive: true, force: true }));
  const jobsDir = join(home, "jobs");
  await mkdir(jobsDir);
  const profiles = { quick: { model: "test-1", provider: "demo", thinking: "high", maxModelCalls: 50, private: "hidden" } };
  await writeFile(join(home, "booper.yaml"), JSON.stringify({
    scheduler: { jobsDir, defaultThinking: "low" }, models: { default: "quick", profiles },
  }));
  const job = { id: "voice", name: "voice", enabled: true, paused: false, timezone: "UTC", schedule: { expr: "*/5 * * * *" } };
  const path = join(jobsDir, "voice.yaml");
  const save = extra => writeFile(path, JSON.stringify({
    id: job.id, timezone: job.timezone, schedule: job.schedule.expr, shape: "gated",
    command: "hidden", timeoutMs: 1200000, maxModelCalls: 40, ...extra
  }));
  await save({});
  const options = { tasks: true, extended: true, taskConfig: { home, parse: data => JSON.parse(data) },
    handler(req, res, json) {
      if (req.url === "/api/jobs/voice") return json({ job });
      if (req.url === "/api/jobs?include_disabled=true") return json({ jobs: [job] });
      res.writeHead(404).end();
    } };
  const off = await fixture(t, options);
  const pathDetail = "/v1/task-prompts/voice";
  const list = async app => (await (await app.call("/v1/task-summaries")).json()).jobs[0].settings;
  assert.equal(await list(off), undefined);
  assert.equal((await (await off.call(pathDetail)).json()).settings, undefined);
  const app = await fixture(t, { ...options, settings: true });
  assert.equal((await app.call(pathDetail, "GET", undefined, app.other)).status, 404);
  const expected = { type: "gated", timeout_ms: 1200000, model: "test-1", provider: "demo", profile: "quick",
    inherited: true, reasoning: "low", max_calls: 40 };
  assert.deepEqual(await list(app), expected);
  assert.deepEqual(await (await app.call(pathDetail)).json(), { id: job.id, prompt: null, settings: expected });
  await save({ modelProfile: "quick", maxModelCalls: 60 });
  assert.deepEqual(await list(app), { ...expected, inherited: false, reasoning: "high", max_calls: 50 });
  await save({ shape: "script" });
  assert.deepEqual(await list(app), { type: "script", timeout_ms: 1200000 });
  for (const bad of [{ id: "other" }, { schedule: "different" }, { modelProfile: "unknown" }]) {
    await save(bad);
    assert.equal(await list(app), undefined);
  }
  await save({});
  await link(path, join(home, "linked"));
  assert.equal(await list(app), undefined);
});

test("only the chosen phone can discover and operate Live on the paired chat origin", async t => {
  const path = "/api/sessions/dudan_123/live";
  const callId = "d798bab9-969f-49fb-b154-71262a0620af";
  const control = path + "/" + callId;
  const bodies = [];
  const { call, headers, other, received, apiKey } = await fixture(t, {
    live: true, desktop: true, images: true,
    handler: async (req, res, json) => {
      let raw = "";
      for await (const chunk of req) raw += chunk;
      bodies.push(raw && JSON.parse(raw));
      if (req.url === path && req.method === "POST") res.writeHead(201);
      json({ ok: true });
    },
  });
  const auth = { ...headers, "content-type": "application/json" };
  const start = { ...auth, "idempotency-key": callId };
  const features = (await (await call("/v1/capabilities")).json()).features;
  assert.ok(features.desktop);
  assert.deepEqual(features.live, { version: 1, transport: "webrtc", agent: "Robin",
    video: true, screen: true, confirmed_still: true, voices: ["marin", "cedar"], default_voice: "marin" });
  assert.equal((await (await call("/v1/capabilities", "GET", undefined, other)).json()).features?.live, undefined);
  const offer = { start: true, language: "nl", sdp: "v=0\r\nm=audio 9" };
  const count = received.length;
  assert.equal((await call(path, "POST", offer, { ...start, ...other })).status, 404);
  assert.equal((await call(control + "/end", "POST", {}, other)).status, 404);
  assert.equal((await call(path, "GET", undefined, other)).status, 404);
  assert.equal((await call(path + "?extra=1")).status, 400);
  assert.equal((await call(path, "POST", offer, auth)).status, 400);
  assert.equal((await call(path, "POST", { ...offer, start: false }, start)).status, 400);
  assert.equal((await call(control + "/other", "POST", {}, auth)).status, 404);
  assert.equal((await call(control + "/reference", "POST", { source: "front", jpeg: "/9j/" }, auth)).status, 400);
  assert.equal(received.length, count);
  assert.equal((await call(path, "POST", { ...offer, voice: ["marin"] }, start)).status, 400);
  assert.equal(received.length, count);
  assert.equal((await call(path, "POST", { ...offer, voice: "cedar" }, start)).status, 201);
  assert.equal(bodies.at(-1).voice, "cedar");
  assert.equal((await call(path, "POST", offer, start)).status, 201);
  assert.equal(received.at(-1).headers.authorization, "Bearer " + apiKey);
  assert.equal(received.at(-1).headers["idempotency-key"], callId);
  assert.deepEqual(bodies.at(-1), offer);
  for (let i = 0; i < 32; i++) {
    assert.equal((await call(control + "/heartbeat", "POST", { sharing: "screen", sharing_revision: i }, auth)).status, 200);
  }
  for (const [action, payload] of [
    ["reference", { source: "screen", reference_id: callId, confirmed: true, jpeg: "/9j/AA==" }],
    ["stop", { work_id: "work_1" }], ["end", {}],
  ]) assert.equal((await call(control + "/" + action, "POST", payload, auth)).status, 200);
  assert.equal((await call(path + "/cancel", "POST", {}, start)).status, 200);
  assert.equal(received.at(-1).headers["idempotency-key"], callId);
  assert.equal((await call(path)).status, 200);
});

test("Live is opt-in and photo access remains separately gated", async t => {
  const path = "/api/sessions/dudan_123/live";
  const off = await fixture(t, { images: true });
  assert.equal((await (await off.call("/v1/capabilities")).json()).features?.live, undefined);
  assert.equal((await off.call(path)).status, 404);
  const on = await fixture(t, { live: true });
  const live = (await (await on.call("/v1/capabilities")).json()).features.live;
  assert.equal(live.video, false);
  assert.equal(live.screen, false);
  assert.equal(live.confirmed_still, false);
  const id = "d798bab9-969f-49fb-b154-71262a0620af";
  assert.equal((await on.call(path + "/" + id + "/reference", "POST",
    { source: "screen", reference_id: id, confirmed: true, jpeg: "/9j/AA==" },
    { ...on.headers, "content-type": "application/json" })).status, 400);
});
