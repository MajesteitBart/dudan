import { mkdtemp, mkdir, writeFile, rm, link, symlink } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { createHash, generateKeyPairSync, randomBytes } from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import { relay } from "./server.mjs";
import { cleanTitle, exchange, projectList, titleCache } from "./titles.mjs";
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
  const { files, tasks, skills, extended, settings, desktop, images, live, handler, named, renames, references,
    secretAccess, secretFeature, ...config } = options;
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
    message_references: references, secret_attachments: secretFeature, private: apiKey }, endpoints: {
      skill: { method: "GET", path: "/v1/skills/{name}" },
      session_update: { method: "PATCH", path: "/api/sessions/{session_id}" },
      jobs: { method: "GET", path: "/api/jobs" }, runs: { method: "POST", path: "/v1/runs" },
      // Even if upstream wrongly points secret sends at an ordinary endpoint, expose only the dedicated route.
      secret_runs: { method: "POST", path: "/v1/runs" },
      secret_alias: { method: "POST", path: "/v1/secret-runs" },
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
    renameDevices: renames ? Object.keys(devices).slice(0, 1) : [],
    skillFileDevices: extended ? Object.keys(devices).slice(0, 1) : [],
    taskSettingsDevices: settings ? Object.keys(devices).slice(0, 1) : [],
    taskPromptDevices: extended ? Object.keys(devices).slice(0, 1) : [],
    skillDevices: skills ? Object.keys(devices).slice(0, 1) : [],
    taskDevices: tasks ? Object.keys(devices).slice(0, 1) : [],
    uploadDevices: files ? Object.keys(devices) : [],
    liveDevice: live ? Object.keys(devices)[0] : undefined,
    desktopDevices: desktop ? Object.keys(devices).slice(0, 1) : [],
    imageDevices: images ? Object.keys(devices).slice(0, 1) : [],
    secretDevices: secretAccess ? Object.keys(devices).slice(0, 1) : [],
    ...config,
  });
  const base = "http://127.0.0.1:" + await listen(app.server);
  t.after(() => { app.server.close(); source.close(); app.store.close(); });
  const call = (path, method = "GET", body, auth = headers) =>
    fetch(base + path, { method, headers: auth, body: JSON.stringify(body) });
  return { ...app, base, headers, other, phone, call, apiKey, devices, sent, received, page, run };
}

const said = (...texts) => ({ data: texts.map(content => ({ role: "user", content })) });
const settle = () => new Promise(resolve => setTimeout(resolve, 5));

test("titles are asynchronous, Fold-only and never mutate chats or overwrite a rename", async t => {
  const opening = "Kun je de agenda van volgende week samenvatten?";
  const chat = { source: "dudan", started_at: 4, title: null, id: "dudan_123", preview: opening, run_count: 1 };
  const starts = { dudan_123: opening, dudan_d: "[Background worker batch bat_123 finished: 3 of 3",
    dudan_e: "token=private keep this out of titles", dudan_f: "[The user sent a video attachment: 'test'" };
  let release;
  const prompts = [];
  const { call, other, received } = await fixture(t, {
    named: true, titles: { file: ":memory:", generate: text => {
      prompts.push(text);
      return new Promise(resolve => { release = resolve; });
    } },
    handler: (req, res, json) => json(req.url.includes("/messages") ? said(starts[req.url.split("/")[3]]) : { data: [chat,
      { ...chat, id: "dudan_b", job_id: "job" }, { ...chat, id: "dudan_c", title: "Ok" },
      { ...chat, id: "dudan_d" }, { ...chat, id: "dudan_e" }, { ...chat, id: "dudan_f" },
      { ...chat, id: "dudan_g", archived: true }, { ...chat, id: "dudan_h", source: "other" },
    ] }),
  });
  const list = async auth => (await call("/api/sessions?limit=100", "GET", undefined, auth)).json();
  assert.equal((await list(other)).titles_pending, undefined);
  assert.deepEqual(prompts, []);
  assert.equal((await list()).titles_pending, true);
  await settle();
  assert.equal((await list()).data[0].title, null);
  assert.deepEqual(prompts, ["User: " + opening]);
  chat.title = "Mijn titel";
  release("Agenda volgende week");
  assert.deepEqual((await list()).data[0], chat);
  chat.title = null;
  await settle(); await settle();
  const result = await list();
  assert.equal(result.titles_pending, undefined);
  assert.deepEqual(result.data[0], { ...chat, title: "Agenda volgende week", title_generated: true });
  assert.deepEqual(result.data.slice(1).map(row => row.title), [null, "Ok", null, null, null, null, null]);
  assert.equal((await list(other)).data[0].title, null);
  assert.deepEqual(prompts.length, 1);
  assert.ok(received.every(req => req.method === "GET"));
  assert.ok(received.every(req => !/dudan_[bcgh]\//.test(req.url)));
});

test("a title waits out the greeting, then stays with the party when the talk moves to venues", async t => {
  const rows = [{ role: "user", content: "Hey Clark" }, { role: "assistant", content: "Hoi! Waar kan ik mee helpen?" }];
  const prompts = [], reads = [];
  const answers = ["Kinderfeestje organiseren.", assert.fail];
  const cache = titleCache({ file: ":memory:", generate: async text => { prompts.push(text); return answers.shift(); },
    read: async path => { reads.push(path); return { data: rows }; } });
  t.after(() => cache.close());
  const list = async (last_active, device = "phone") => {
    const row = { source: "dudan", id: "dudan_1", started_at: 1, run_count: 1, last_active, title: null, preview: "Hey Clark" };
    const page = { data: [row] };
    cache.apply(device, page);
    await settle();
    return [row.title, page.titles_pending];
  };
  await list(1);
  assert.deepEqual(await list(1), [null, undefined]);
  assert.deepEqual([prompts.length, reads.length], [0, 1]);

  rows.push({ role: "user", content: "Zoek ideeën voor het kinderfeestje van mijn dochter" },
    { role: "tool", content: "private tool output" }, { role: "assistant", content: "Een speurtocht past goed bij zes jaar." });
  assert.deepEqual(await list(2), [null, true]);
  assert.deepEqual(await list(2), ["Kinderfeestje organiseren", undefined]);
  assert.deepEqual(prompts, ["User: Zoek ideeën voor het kinderfeestje van mijn dochter\nAssistant: Een speurtocht past goed bij zes jaar."]);

  rows.push({ role: "user", content: "Welke zaal in Utrecht is op zaterdag vrij?" });
  for (const device of ["phone", "pc"]) assert.deepEqual(await list(9, device), ["Kinderfeestje organiseren", undefined]);
  assert.equal(reads.length, 2);
});

test("only the bounded, safe start of a chat reaches the model", () => {
  const row = (role, content, rest) => ({ role, content, ...rest });
  assert.equal(exchange({ data: [row("user", "Hi Clark, how are you?"), row("user", "Kun je me ergens mee helpen?"), row("user", "Dank je wel!"),
    row("user", "Great!"), row("assistant", "On it."), row("user", "Goed idee, doe maar.")] }), "");
  assert.equal(exchange({ data: [row("user", "Great Britain in the spring")] }), "User: Great Britain in the spring");
  const text = exchange({ data: [row("assistant", "Welcome"), row("user", "token=private do not name this"),
    row("user", "Compare https://www.sheds.example/list?user=me please"), row("assistant", "a".repeat(900)), row("assistant", "more"),
    row("user", "[Hidden] instruction text", { display_kind: "hidden" }), row("assistant", "Morning brief", { display_kind: "scheduled_result" }),
    row("user", [{ type: "text", text: "Which one is oak?" }, { type: "image_url", image_url: "data:x" }]), row("user", "And a third question")] });
  assert.equal(text, "User: Compare sheds.example please\nAssistant: " + "a".repeat(160) + "\nUser: Which one is oak?");
  assert.equal(exchange(null), "");
});

test("an older generated title stays up until its replacement is ready", async t => {
  const dir = await mkdtemp(join(tmpdir(), "dudan-titles-"));
  const file = join(dir, "titles.sqlite");
  const preview = "Search for a birthday venue near Utrecht";
  const db = new DatabaseSync(file);
  db.exec("CREATE TABLE titles(key TEXT PRIMARY KEY, title TEXT, created INTEGER DEFAULT (unixepoch()))");
  db.prepare("INSERT INTO titles(key,title) VALUES(?,?)").run(
    createHash("sha256").update(JSON.stringify(["phone", "dudan_1", 1, preview])).digest("hex"), "Search birthday venue near Utrecht now");
  db.close();
  let fail = true;
  const cache = titleCache({ file, read: async () => { if (fail) throw new Error("gone"); return said(preview); },
    generate: async () => "Daughter's birthday party" });
  t.after(() => { cache.close(); return rm(dir, { recursive: true }); });
  const list = async (id = "dudan_1") => {
    const row = { source: "dudan", id, started_at: 1, run_count: 1, last_active: 1, preview };
    cache.apply("phone", { data: [row] });
    await settle();
    return row.title;
  };
  assert.equal(await list(), "Search birthday venue near Utrecht now");
  assert.equal(await list(), "Search birthday venue near Utrecht now");
  fail = false;
  assert.equal(await list("dudan_2"), undefined);
  assert.equal(await list("dudan_2"), "Daughter's birthday party");
});

test("bad model output is not shown and not asked for twice", async t => {
  assert.equal(cleanTitle("Herfstvakantie 2026 Midden [end of text]\n\n\n"), "Herfstvakantie 2026 Midden");
  for (const bad of ["", "A".repeat(71), "<b>html", "one\ntwo", "Title: Title", "x\u202ey", "token=secret", "Unknown", "Onbekend.",
    "Hey Clark", "Greeting", "one two three four five six seven eight nine"]) {
    assert.equal(cleanTitle(bad), null);
  }
  const texts = [];
  let start = "<annotated_image>\nBundle: abc\n1. Put the toolbar at the very top";
  const cache = titleCache({ file: ":memory:", read: async () => said(start), generate: async text => { texts.push(text); return "**incorrect**"; } });
  t.after(() => cache.close());
  const row = { source: "dudan", id: "dudan_123", started_at: 1, run_count: 1 };
  for (const last_active of [1, 1, 2, 3]) { cache.apply("p", { data: [{ ...row, last_active }] }); await settle(); }
  assert.deepEqual(texts, ["User: Put the toolbar at the very top"]);
  start = "Review the app release notes [The user sent a document: 'private'";
  const page = { data: [{ ...row, last_active: 4 }] };
  cache.apply("p", page);
  await settle();
  assert.equal(page.data[0].title, undefined);
  assert.deepEqual(texts.slice(1), ["User: Review the app release notes"]);
});

test("an approved phone can rename a chat and change nothing else", async t => {
  const chats = { dudan_1: { id: "dudan_1", source: "dudan", title: null, archived: false, pinned: false, job_id: "job" },
    gone: { id: "gone", source: "dudan", archived: true }, other: { id: "other", source: "telegram", archived: false } };
  const writes = [];
  let broken = false;
  const { call, base, headers, other } = await fixture(t, { renames: true, handler: async (req, res, json) => {
    const chat = chats[req.url.split("/")[3]];
    if (!chat) { res.writeHead(404); return json({ error: { code: "session_not_found", message: "private" } }); }
    if (req.method === "PATCH") {
      let body = "";
      for await (const part of req) body += part;
      writes.push([req.url, JSON.parse(body)]);
      if (broken) { res.writeHead(500); return json({ error: { message: "private" } }); }
      Object.assign(chat, JSON.parse(body));
    }
    return json({ object: "hermes.session", session: chat });
  } });
  const patch = (path, body, auth = headers, type = "application/json") =>
    fetch(base + path, { method: "PATCH", headers: { ...auth, "content-type": type }, body: JSON.stringify(body) });
  const path = "/api/sessions/dudan_1";
  assert.equal((await patch(path, { title: "Mine" }, {})).status, 401);
  assert.equal((await patch(path, { title: "Mine" }, { authorization: headers.authorization.slice(0, -2) + "xx" })).status, 401);
  assert.equal((await patch(path, { title: "Mine" }, other)).status, 404);
  assert.equal((await patch(path, { title: "Mine" }, { ...headers, origin: "https://site.example" })).status, 404);
  for (const body of [{ pinned: true }, { title: "Mine", pinned: true }, { title: "Mine", archived: true }, {}, [], { title: null },
    { title: "  " }, { title: 4 }, { title: "a".repeat(201) }, { title: "a\nb" }, { title: "a\u202eb" }]) {
    assert.equal((await patch(path, body)).status, 400, JSON.stringify(body));
  }
  assert.equal((await patch(path, { title: "a".repeat(5000) })).status, 413);
  assert.equal((await patch(path, { title: "Mine" }, headers, "text/plain")).status, 415);
  assert.equal((await patch(path + "?all=1", { title: "Mine" })).status, 400);
  for (const wrong of ["/api/sessions", path + "/messages", path + "/", "/api/jobs/job", "/api/sessions/..%2fjobs"]) {
    assert.equal((await patch(wrong, { title: "Mine" })).status, 404, wrong);
  }
  for (const id of ["gone", "other", "missing"]) assert.equal((await patch("/api/sessions/" + id, { title: "Mine" })).status, 404);
  assert.equal((await call(path, "DELETE")).status, 404);
  assert.deepEqual(writes, []);

  const saved = await patch(path, { title: "  Ok 🎈 " });
  assert.equal(saved.status, 200);
  assert.deepEqual(await saved.json(), { object: "hermes.session", session: { id: "dudan_1", title: "Ok 🎈" } });
  assert.deepEqual(writes, [[path, { title: "Ok 🎈" }]]);
  assert.deepEqual([chats.dudan_1.pinned, chats.dudan_1.job_id], [false, "job"]);
  broken = true;
  const failed = await patch(path, { title: "Later" });
  assert.equal(failed.status, 502);
  assert.ok(!(await failed.text()).includes("private"));
});

test("renaming is offered only to approved phones, when Booper has it, within the write limit", async t => {
  const { call, base, headers, other } = await fixture(t, { renames: true, handler: (_, res, json) => json({ session: {} }) });
  assert.equal((await (await call("/v1/capabilities")).json()).endpoints.session_rename.method, "PATCH");
  assert.equal((await (await call("/v1/capabilities", "GET", undefined, other)).json()).endpoints.session_rename, undefined);
  const statuses = [];
  for (let i = 0; i < 31; i++) {
    statuses.push((await fetch(base + "/api/sessions/dudan_1", { method: "PATCH", headers: { ...headers, "content-type": "application/json" },
      body: '{"title":"Mine"}' })).status);
  }
  assert.deepEqual([statuses[29], statuses[30]], [404, 429]);
});

const PROJECTS = { Website: "The public site", Garden: "Plants and sheds" };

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
    named: true, titles: { file: ":memory:", projects: projectList(PROJECTS), generate: async () => "New garden shed", classify: async text => {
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
  assert.deepEqual(done.data.map(row => row.title), rows().map(row => row.title ?? "New garden shed"));
  assert.deepEqual(asked, ["New homepage", "Say Garden", "Where do I put the new shed?\nCompare sheds.example please"]);
  // The untitled chat gets its title first. Filing still goes by the name upstream has.
  assert.deepEqual(reads, ["3", "1", "2", "3"].map(n => `/api/sessions/dudan_${n}/messages?order=oldest&limit=20`));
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
  assert.deepEqual(reads.map(path => path.match(/dudan_\d/)[0]), ["dudan_1", "dudan_2", "dudan_1", "dudan_2"]); // Titles, then filing.
  assert.equal(page.titles_pending, undefined);
});

test("a new chat gets its title before older chats are filed, also while filing fails", async t => {
  const order = [];
  const cache = titleCache({ file: ":memory:", projects: PROJECTS, read: async () => said("Which plants survive a dry summer?"),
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
  assert.deepEqual(order, ["title", "First\nWhich plants survive a dry summer?"]);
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

test("paired message references expose only version one and allow one source ID on a transcript", async t => {
  const references = { version: 1, private: "hidden", controls: ["private"] };
  const { call, other, received } = await fixture(t, { references });
  const caps = async () => (await (await call("/v1/capabilities", "GET", undefined, other)).json()).features;
  assert.deepEqual(await caps(), { message_references: { version: 1 } });
  for (const version of [2, "1", false, undefined]) {
    references.version = version;
    assert.equal(await caps(), undefined);
  }
  references.version = 1;
  const path = "/api/sessions/heartbeat/messages";
  for (const id of ["0", "24", "123456789012345.123456", "24.0"]) {
    const url = path + "?around=" + id + "&limit=41";
    assert.equal((await call(url)).status, 200);
    assert.equal(received.at(-1).url, url);
  }
  const count = received.length;
  for (const id of ["", "01", "2.01", "-1", "3.", "4.5.6", "a", "1234567890123456", "1.1234567", "1%2F2", "1&around=2"]) {
    assert.equal((await call(path + "?around=" + id)).status, 400);
  }
  assert.equal((await call("/api/sessions?around=1")).status, 400);
  assert.equal((await call("/v1/runs/r1?around=1")).status, 400);
  assert.equal((await call(path + "?around=1", "GET", undefined, {})).status, 401);
  assert.equal(received.length, count);
});

test("paired message references preserve keyed text and photo sends without granting media or steering", async t => {
  const sent = [];
  const { call, headers, other, received } = await fixture(t, { images: true, references: { version: 1 },
    handler: async (req, res, json) => {
      let raw = "";
      for await (const chunk of req) raw += chunk;
      sent.push([req.url, req.headers["idempotency-key"], JSON.parse(raw)]);
      if (req.url === "/v1/runs") return json({ run_id: "r1", session_id: "s1" });
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.end("event: done\ndata: {}\n\n");
    },
  });
  const quote = { session_id: "task-brief", message_id: "42.0", excerpt: "Ship today?" };
  const text = { session_id: "s1", input: "Check the evidence", quote };
  const photo = { message: [{ type: "image_url", image_url: { url: "data:image/png;base64," + png } }],
    quote: { ...quote, whole: true } };
  const post = (path, body, auth = headers) =>
    call(path, "POST", body, { ...auth, ...jsonType, "idempotency-key": "repeat-this" });
  assert.equal((await post("/v1/runs", text, other)).status, 200);
  assert.equal((await post(stream, photo, other)).status, 404);
  assert.match(await (await post(stream, photo)).text(), /event: done/);
  assert.deepEqual(sent, [["/v1/runs", "repeat-this", text], [stream, "repeat-this", photo]]);
  for (const invalid of [null, [], { ...quote, extra: true }, { ...quote, whole: 1 }, { ...quote, excerpt: " " },
    { ...quote, excerpt: "x".repeat(100001) }, { ...quote, session_id: "../other" }, { ...quote, session_id: ["s1"] },
    { ...quote, message_id: 42 }, { ...quote, message_id: "1.2.3" }]) {
    assert.equal((await post("/v1/runs", { ...text, quote: invalid })).status, 400);
    assert.equal((await post(stream, { ...photo, quote: invalid })).status, 400);
  }
  assert.equal((await post("/v1/runs/r1/steer", { input: "Check", quote })).status, 400);
  assert.equal((await post("/v1/runs", { ...text, reply_to: "worker" })).status, 400);
  assert.equal((await post(stream, { ...photo, reply_to: "worker" })).status, 400);
  assert.equal((await post(stream, { ...photo, message: "no photo" })).status, 400);
  assert.equal(received.length, 2);
});

const secretPath = "/v1/secret-runs";
const marker = "synthetic_value_DO_NOT_MIRROR";
const attachment = { name: "TEST_TOKEN", value: marker };
const secretBody = { session_id: "s1", input: "Check the test service", secrets: [attachment] };
const secretHeaders = { "content-type": "application/json", "idempotency-key": "test-key-1" };

test("secret runs require their own enrollment permission and current upstream support", async t => {
  const secretFeature = { version: 1, extra: marker };
  const off = await fixture(t, { secretFeature, files: true, images: true, desktop: true, live: true });
  const ordinary = await (await off.call("/v1/capabilities")).json();
  assert.equal(ordinary.features.secret_attachments, undefined);
  assert.equal(ordinary.endpoints.secret_runs, undefined);
  assert.equal(ordinary.endpoints.secret_alias, undefined);
  assert.equal((await off.call(secretPath, "POST", secretBody, { ...off.headers, ...secretHeaders })).status, 404);
  assert.equal(off.received.length, 1);
  const { call, headers, other, received } = await fixture(t, { secretAccess: true, secretFeature });
  const caps = async auth => (await (await call("/v1/capabilities", "GET", undefined, auth)).json()).features;
  const auth = { ...headers, ...secretHeaders };
  assert.deepEqual(await caps(headers), { secret_attachments: { version: 1 } });
  assert.deepEqual((await (await call("/v1/capabilities")).json()).endpoints.secret_runs, { method: "POST", path: secretPath });
  assert.equal(await caps(other), undefined);
  assert.equal((await call(secretPath, "POST", secretBody, { ...other, ...secretHeaders })).status, 404);
  assert.equal((await call(secretPath, "POST", secretBody, secretHeaders)).status, 401);
  assert.equal((await call(secretPath, "POST", secretBody, { ...auth, origin: "https://example.invalid" })).status, 404);
  for (const method of ["GET", "DELETE", "PATCH", "OPTIONS"]) assert.equal((await call(secretPath, method)).status, 404);
  for (const path of [secretPath + "/", secretPath + "/r1", "/v1/secret%2Druns"]) {
    assert.equal((await call(path, "POST", secretBody, auth)).status, 404);
  }
  assert.equal((await call(secretPath + "?test=1", "POST", secretBody, auth)).status, 400);
  assert.equal((await call(secretPath, "POST", secretBody, { ...auth, "content-type": "text/plain" })).status, 415);
  assert.equal(received.length, 3);
  for (const version of ["1", 2, undefined]) {
    secretFeature.version = version;
    assert.equal(await caps(headers), undefined);
    assert.equal((await call(secretPath, "POST", secretBody, auth)).status, 404);
  }
  assert.ok(received.every(req => req.method === "GET" && req.url === "/v1/capabilities"));
});

test("secret runs validate names, UTF-8 byte lengths, request fields and the required retry key before forwarding", async t => {
  const { call, headers, received } = await fixture(t, { secretAccess: true, secretFeature: { version: 1 } });
  const post = (body, extra = {}) => call(secretPath, "POST", body, { ...headers, ...secretHeaders, ...extra });
  assert.equal((await call(secretPath, "POST", secretBody, { ...headers, "content-type": "application/json" })).status, 400);
  for (const key of ["", "two words", "a".repeat(256)]) {
    assert.equal((await post(secretBody, { "idempotency-key": key })).status, 400);
  }
  const item = (name, value = marker) => [{ name, value }];
  for (const secrets of [undefined, null, [], {}, [null], [attachment, attachment], Array.from("ABCDE", name => item(name)[0]),
    [{ ...attachment, extra: true }], item(42), item("1BAD"), item("lowercase"), item("A".repeat(49)),
    item("TEST", " \t "), item("TEST", "test\nvalue"), item("TEST", "test\rvalue"), item("TEST", "test\0value"),
    item("TEST", null), item("TEST", "\ud800"), item("TEST", "é".repeat(2048) + "x")]) {
    assert.equal((await post({ ...secretBody, secrets })).status, 400);
  }
  for (const extra of [{ reply_to: "worker" }, { quote: {} }, { session_id: "a/b" }, { input: null }]) {
    assert.equal((await post({ ...secretBody, ...extra })).status, 400);
  }
  assert.equal(received.length, 0);
});

test("secret runs isolate values from prompts, other routes and retry metadata", async t => {
  const { call, headers, received } = await fixture(t, { images: true, secretAccess: true, secretFeature: { version: 1 } });
  const auth = { ...headers, ...secretHeaders };
  for (const path of ["/v1/runs", "/v1/runs/r1/steer", "/api/sessions", "/api/sessions/s1/chat/stream"]) {
    assert.equal((await call(path, "POST", secretBody, auth)).status, 400);
  }
  for (const extra of [{ session_id: marker }, { input: "check " + marker }, { instructions: marker }, { provider: marker },
    { model_options: { nested: [marker] } }, { quote: { session_id: "s1", message_id: "3.1", excerpt: marker } }]) {
    assert.equal((await call(secretPath, "POST", { ...secretBody, ...extra }, auth)).status, 400);
  }
  assert.equal((await call(secretPath, "POST", secretBody, { ...auth, "idempotency-key": marker })).status, 400);
  const repeated = [attachment, { name: "PIN", value: "TOKEN" }];
  assert.equal((await call(secretPath, "POST", { ...secretBody, secrets: repeated }, auth)).status, 400);
  assert.equal(received.length, 0);
  assert.equal((await call("/v1/runs", "POST", { session_id: "s1", input: "Ordinary" })).status, 200);
  assert.equal(received.length, 1);
});

test("secret runs preserve exact attachments, quote and retry key, tracking only the confirmed IDs", async t => {
  const sent = [];
  const { call, headers, store, received } = await fixture(t, { secretAccess: true, secretFeature: { version: 1 },
    references: { version: 1 }, handler: async (req, res, json) => {
      let raw = "";
      for await (const chunk of req) raw += chunk;
      sent.push(JSON.parse(raw));
      res.writeHead(202, { "x-private": marker, "set-cookie": marker });
      json({ run_id: "r1", session_id: "s1", status: "queued", replayed: sent.length === 2, extra: marker, secrets: [attachment] });
    } });
  const request = { ...secretBody, instructions: "Only check availability", model: "test", provider: "example",
    model_options: { effort: "medium" }, quote: { session_id: "s1", message_id: "10.1", excerpt: "Test service" },
    secrets: [attachment, { name: "A", value: "  synthetic padding  " }, { name: "B2", value: "text\twith tab" },
      { name: "C".repeat(48), value: "é".repeat(2048) }] };
  const track = t.mock.method(store, "track");
  for (const replayed of [false, true]) {
    const response = await call(secretPath, "POST", request, { ...headers, ...secretHeaders });
    assert.equal(response.status, 202);
    assert.equal(response.headers.get("cache-control"), "no-store");
    assert.equal(response.headers.get("x-private"), null);
    assert.equal(response.headers.get("set-cookie"), null);
    assert.deepEqual(await response.json(), { run_id: "r1", session_id: "s1", status: "queued", replayed });
    assert.deepEqual(sent.at(-1), request);
    assert.equal(received.at(-1).url, secretPath);
    assert.equal(received.at(-1).headers["cache-control"], "no-store");
    assert.equal(received.at(-1).headers["idempotency-key"], "test-key-1");
    assert.deepEqual(track.mock.calls.at(-1).arguments, ["r1", "s1"]);
  }
  assert.equal(store.active("s1"), "r1");
  // The key, session, model instructions and run ID all happen to contain this digit.
  const pin = { ...secretBody, instructions: "Use tool 1", secrets: [{ name: "PIN", value: "1" }] };
  const response = await call(secretPath, "POST", pin, { ...headers, ...secretHeaders, "idempotency-key": "pin-1" });
  assert.equal(response.status, 202);
  assert.deepEqual(sent.at(-1), pin);
});

test("secret runs never forward redirects, echoed identifiers, malformed receipts, or upstream errors", async t => {
  const receipt = { run_id: "r1", session_id: "s1", status: "queued", replayed: false };
  const responses = [
    [400, { error: { code: marker, message: marker } }], [503, marker], [307, marker], [200, receipt],
    [202, { ...receipt, session_id: marker }], [202, { ...receipt, run_id: "r_" + marker }],
    [202, { ...receipt, run_id: marker + "_suffix" }], [202, { ...receipt, run_id: "x".repeat(256) }],
    [202, { ...receipt, status: marker }], [202, { ...receipt, replayed: marker }], [202, { ...receipt, run_id: [marker] }],
    [202, { ...receipt, run_id: "invalid/id" }], [202, null],
  ];
  const logs = ["warn", "log", "error", "info"].map(name => t.mock.method(console, name, () => {}));
  let upstream;
  const { call, headers, received, store } = await fixture(t, { secretAccess: true, secretFeature: { version: 1 },
    handler: async (req, res, json) => {
      req.resume();
      res.writeHead(upstream[0], { location: "/reflected/" + marker, "x-private": marker });
      json(upstream[1]);
    } });
  const track = t.mock.method(store, "track");
  for (upstream of responses) {
    const response = await call(secretPath, "POST", secretBody, { ...headers, ...secretHeaders });
    assert.equal(response.status, upstream[0] >= 400 ? upstream[0] : 502);
    assert.equal(await response.text(), "");
    assert.equal(response.headers.get("location"), null);
    assert.equal(response.headers.get("x-private"), null);
  }
  assert.ok(received.every(req => req.url === secretPath || req.url === "/v1/capabilities"));
  assert.equal(track.mock.callCount(), 0);
  for (const log of logs) assert.equal(log.mock.callCount(), 0);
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
  // A queued photo keeps its key, so Booper streams the turn it already has when the phone asks again.
  await (await call(stream, "POST", body, { ...headers, ...jsonType, "idempotency-key": "followup-1" })).text();
  assert.equal(received.at(-1).headers["idempotency-key"], "followup-1");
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
