import { liveAction, liveFeature, validLive } from "./live.mjs";
import { placementStore } from "./placements.mjs";
import { skillFiles, credentialText } from "./skill-files.mjs";
import { titleCache, localProjectModel, localTitleModel, projectList } from "./titles.mjs";
import { taskSettings } from "./task-settings.mjs";
import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { authenticate } from "./devices.mjs";
import { desktopAction, desktopFeature, desktopHeaders, imageRoute, validAction, validImages } from "./media.mjs";
import { firebaseSender } from "./fcm.mjs";
import { uploadHandler, uploadRoute } from "./uploads.mjs";
import { wakeStore } from "./wakes.mjs";

const identifier = /^[a-zA-Z0-9_-]{1,256}$/;
// Booper transcript IDs are an entry number and, for a multi-row entry, a row index.
const messageId = value => typeof value === "string" && /^(?:0|[1-9]\d{0,14})(?:\.(?:0|[1-9]\d{0,5}))?$/.test(value);
function validQuote(quote) {
  return quote && typeof quote === "object" && !Array.isArray(quote) &&
    Object.keys(quote).every(key => ["session_id", "message_id", "excerpt", "whole"].includes(key)) &&
    typeof quote.session_id === "string" && identifier.test(quote.session_id) && messageId(quote.message_id) &&
    typeof quote.excerpt === "string" && quote.excerpt.length <= 100000 && quote.excerpt.trim().length > 0 &&
    (quote.whole === undefined || typeof quote.whole === "boolean");
}
const runFields = new Set(["session_id", "input", "instructions", "provider", "model", "model_options", "quote"]);

// A PIN can occur by chance inside an opaque ID or generated instructions. In metadata,
// check short values for exact copies. Public text below gets substring checks at any length.
function mirrorsSecret(value, secrets) {
  if (typeof value === "string") return secrets.some(item => value === item.value ||
    (item.value.length >= 8 && value.includes(item.value)));
  if (!value || typeof value !== "object") return false;
  return Object.values(value).some(child => mirrorsSecret(child, secrets));
}

function validSecrets({ secrets, ...fields }, key) {
  if (!Array.isArray(secrets) || secrets.length < 1 || secrets.length > 4) return false;
  const names = new Set();
  for (const item of secrets) {
    if (!item || typeof item !== "object" || Object.keys(item).length !== 2 ||
        typeof item.name !== "string" || !/^[A-Z][A-Z0-9_]{0,47}$/.test(item.name) || names.has(item.name) ||
        typeof item.value !== "string" || !item.value.trim() || /[\r\n\0]/.test(item.value) ||
        !item.value.isWellFormed() || Buffer.byteLength(item.value) > 4096) return false;
    names.add(item.name);
  }
  const visible = [fields.input, fields.quote?.excerpt ?? "", ...names];
  return !secrets.some(({ value }) => visible.some(text => text.includes(value))) &&
    !mirrorsSecret(key, secrets) && !mirrorsSecret(fields, secrets);
}

/** Project only a recognized receipt. Do not copy upstream headers, errors, or arbitrary identifiers into wakes. */
async function secretReceipt(reply, body, res, store) {
  if (reply.status !== 202) {
    await reply.body?.cancel();
    return send(res, reply.status >= 400 && reply.status <= 599 ? reply.status : 502);
  }
  const result = await reply.json();
  if (typeof result?.run_id !== "string" || !identifier.test(result.run_id) || result.run_id.length > 255 ||
      result.session_id !== body.session_id ||
      !["queued", "running", "waiting", "completed", "failed", "cancelled"].includes(result.status) ||
      typeof result.replayed !== "boolean" || mirrorsSecret(result.run_id, body.secrets)) return send(res, 502);
  store.track(result.run_id, body.session_id);
  return send(res, 202, {
    run_id: result.run_id, session_id: body.session_id, status: result.status, replayed: result.replayed,
  });
}

const routes = {
  GET: /^\/(?:v1\/(?:capabilities|models|skills|runs\/[\w-]+(?:\/events)?|push\/wakes\/[\w-]+)|api\/(?:model\/options|sessions(?:\/[\w-]+\/(?:messages|attachments\/[\w-]+\/\d+))?))$/,
  POST: /^\/(?:api\/sessions|v1\/(?:runs(?:\/[\w-]+\/(?:steer|stop|approval))?|push\/devices))$/,
  DELETE: /^\/v1\/push\/devices\/[\w-]+$/,
};

function send(res, status, value) {
  res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" });
  res.end(JSON.stringify(value));
}

/** The only session change a phone may ask for. Pinning, archiving and deleting stay on the private host. */
function newTitle(body) {
  if (Object.keys(body).join() !== "title" || typeof body.title !== "string") return;
  const title = body.title.trim();
  // Booper cuts a longer name at 200. Refuse it here, so the phone never shows a name that was not saved.
  if (title && title.length <= 200 && !/[\p{Cc}\p{Cs}\u202a-\u202e\u2066-\u2069]/u.test(title)) return title;
}

function limiter() {
  const counts = new Map();
  let until = 0;
  return (key, max) => {
    if (Date.now() >= until) {
      counts.clear();
      until = Date.now() + 60000;
    }
    if (counts.size > 10000 && !counts.has(key)) return false;
    const count = (counts.get(key) ?? 0) + 1;
    counts.set(key, count);
    return count <= max;
  };
}

export function relay({ apiKey, devices, port, file, sender, heartbeat, privateWake = false, waitMs = 45000,
  placements, titleDevices = [], renameDevices = [], titles, skillRoot, skillFileDevices = [], taskPromptDevices = [], taskSettingsDevices = [], taskConfig,
  liveDevice, uploadDevices = [], taskDevices = [], skillDevices = [], desktopDevices = [], imageDevices = [], secretDevices = [] }) {
  if (sender && privateWake) throw new Error("Choose one notification transport");
  if (!apiKey || !Number.isInteger(port) || port < 1 || port > 65535 ||
      (heartbeat && !identifier.test(heartbeat))) throw new Error("Invalid relay configuration");
  const inbox = placements && placementStore(placements, apiKey);
  const store = wakeStore(file, sender, devices);
  const titleReaders = new Set(titleDevices);
  const renameAllowed = new Set(renameDevices);
  // One outstanding request per paired phone. Reconnects see the same ID until acknowledged.
  const waiting = new Map();
  function next(device, res) {
    waiting.get(device)?.(true);
    store.subscribe(device);
    const finish = (timeout = false) => {
      const wake = timeout ? null : store.pending(device);
      if (!timeout && !wake) return;
      clearTimeout(timer);
      waiting.delete(device);
      if (!res.destroyed) send(res, wake ? 200 : 204, wake ? { v: "1", w: wake } : undefined);
    };
    const timer = setTimeout(() => finish(true), waitMs);
    waiting.set(device, finish);
    res.once("close", () => { if (waiting.get(device) === finish) finish(true); });
    finish();
  }
  const allow = limiter();
  const upstream = (path, options = {}) => fetch("http://127.0.0.1:" + port + path, {
    redirect: "error", ...options,
    headers: { authorization: "Bearer " + apiKey, ...options.headers },
  });
  const fileReaders = new Set(skillRoot ? skillFileDevices.filter(id => skillDevices.includes(id)) : []);
  const promptReaders = new Set(taskPromptDevices.filter(id => taskDevices.includes(id)));
  const settingsReaders = new Set(taskConfig ? taskSettingsDevices.filter(id => taskDevices.includes(id)) : []);
  const skillAllowed = new Set(skillDevices);
  const taskAllowed = new Set(taskDevices);
  const uploadAllowed = new Set(uploadDevices);
  const desktopAllowed = new Set(desktopDevices);
  const imageAllowed = new Set(imageDevices);
  const secretAllowed = new Set(secretDevices);
  const upload = uploadHandler(apiKey, upstream, send);
  const read = async (path, max = Infinity) => {
    const response = await upstream(path, { signal: AbortSignal.timeout(10000) });
    if (!response.ok) throw new Error("Upstream unavailable");
    const chunks = [];
    let size = 0;
    for await (const chunk of response.body) {
      if ((size += chunk.length) > max) throw new Error("Upstream response too large");
      chunks.push(chunk);
    }
    return JSON.parse(Buffer.concat(chunks));
  };
  const labels = titles && titleReaders.size ? titleCache({ ...titles, read }) : null;
  async function handle(req, res) {
    const { method, headers } = req;
    const [path, query, extra] = req.url.split("?");
    if (extra !== undefined) return send(res, 400);
    // Caddy replaces this header with the socket peer. Only the private reverse tunnel can reach us.
    if (!allow("ip:" + (headers["x-dudan-peer"] || req.socket.remoteAddress), 240)) return send(res, 429);
    const live = liveDevice && liveAction(method, path);
    const placement = inbox && path === "/v1/placements" && query === undefined && (method === "GET" || method === "POST");
    const listen = privateWake && method === "GET" && path === "/v1/push/next";
    const ack = privateWake && method === "DELETE" && /^\/v1\/push\/wakes\/[\w-]{32}$/.test(path);
    const fileRoute = uploadAllowed.size > 0 && uploadRoute(method, path);
    const desktop = desktopAllowed.size > 0 && desktopAction(method, path);
    const image = imageAllowed.size > 0 && method === "POST" && imageRoute.test(path);
    const secretRun = secretAllowed.size > 0 && method === "POST" && path === "/v1/secret-runs";
    const summaries = taskAllowed.size > 0 && method === "GET" && path === "/v1/task-summaries";
    const prompt = promptReaders.size && method === "GET" && /^\/v1\/task-prompts\/([\w-]{1,256})$/.exec(path);
    const resource = fileReaders.size && method === "GET" && /^\/v1\/skill-files\/([^/]{1,1800})$/.exec(path);
    const skill = resource || skillAllowed.size > 0 && method === "GET" && /^\/v1\/skills\/([^/]{1,1800})$/.exec(path);
    const rename = renameAllowed.size > 0 && method === "PATCH" && /^\/api\/sessions\/([\w-]{1,256})$/.exec(path);
    if ("origin" in headers || !(live || rename || placement || desktop || image || secretRun || skill || prompt || summaries || fileRoute || listen || ack ||
        (Object.hasOwn(routes, method) && routes[method].test(path)))) return send(res, 404);
    const device = authenticate(headers, apiKey, devices);
    if (!device) return send(res, 401);
    if ((live && device !== liveDevice) || (desktop && !desktopAllowed.has(device)) || (image && !imageAllowed.has(device)) ||
        (rename && !renameAllowed.has(device)) || (secretRun && !secretAllowed.has(device))) return send(res, 404);
    if ((live || desktop || image || rename || secretRun) && query !== undefined) return send(res, 400);
    // Expanded Android viewers request detail, renew and a frame each second.
    if (live === "heartbeat" || live === "end" || live === "cancel") {
      // A heartbeat every 2.5 seconds must never consume the chat or hangup quota.
      if (!allow(live + ":" + device, live === "heartbeat" ? 90 : 30)) return send(res, 429);
    } else if (desktop) {
      if (!allow("desktop:" + device, 230)) return send(res, 429);
    } else if (!allow("phone:" + device, 180) || ((method === "POST" || rename) && !allow("write:" + device, 30))) return send(res, 429);
    if (prompt) {
      if (!promptReaders.has(device)) return send(res, 404);
      if (query !== undefined) return send(res, 400);
      const { job } = await read("/api/jobs/" + prompt[1]);
      if (job?.id !== prompt[1]) return send(res, 502);
      const settings = settingsReaders.has(device) ? (await taskSettings(taskConfig, [job])).get(job.id) : undefined;
      return send(res, 200, { id: job.id, settings, prompt: typeof job.prompt === "string" &&
        !credentialText(job.prompt) ? job.prompt : null });
    }
    if (skill) {
      if (!skillAllowed.has(device)) return send(res, 404);
      if (resource && !fileReaders.has(device)) return send(res, 404);
      const params = new URLSearchParams(query);
      const requested = params.get("path");
      if (resource ? params.size !== 1 || !requested || requested.length > 1200 : query !== undefined)
        return send(res, 400);
      let name;
      try { name = decodeURIComponent(skill[1]); } catch { return send(res, 400); }
      if (!/^[\p{L}\p{N}_. -]{1,200}$/u.test(name) || name.trim() !== name ||
          name === "." || name.includes("..")) return send(res, 400);
      // The catalog resolves the name. Keep frontmatter and server paths private.
      const reply = await upstream("/v1/skills/" + encodeURIComponent(name), { signal: AbortSignal.timeout(10000) });
      if (!reply.ok) {
        await reply.body?.cancel();
        return send(res, reply.status === 404 ? 404 : 502);
      }
      const result = await reply.json();
      if (result.name !== name || typeof result.body !== "string") return send(res, 502);
      if (fileReaders.has(device)) {
        const value = await skillFiles(skillRoot, result, requested);
        if (resource) return typeof value === "string" ?
          send(res, 200, { name, path: requested, body: value }) : send(res, 404);
        return send(res, 200, { name, body: result.body, linked_files: value ?? [] });
      }
      return send(res, 200, { name, body: result.body });
    }
    if (summaries) {
      if (!taskAllowed.has(device)) return send(res, 404);
      if (query !== undefined) return send(res, 400);
      // Fixed read, separate from job management. Never forward upstream errors, prompts,
      // delivery targets, filenames, or even an unexpected nested field in a schedule.
      const { jobs } = await read("/api/jobs?include_disabled=true");
      if (!Array.isArray(jobs)) return send(res, 502);
      const settings = settingsReaders.has(device) ? await taskSettings(taskConfig, jobs) : null;
      const text = value => typeof value === "string" ? value : null;
      return send(res, 200, { jobs: jobs.map(job => {
        if (!text(job.id) || !text(job.name) || typeof job.enabled !== "boolean" ||
            typeof job.paused !== "boolean") throw new Error("Invalid task");
        return {
          id: job.id, name: job.name, enabled: job.enabled, paused: job.paused, editable: false,
          settings: settings?.get(job.id),
          schedule: text(job.schedule?.expr), timezone: text(job.timezone),
          next_run_at: text(job.next_run_at), last_run_at: text(job.last_run_at),
          last_shadow: job.last_shadow === true,
          state: ["running", "scheduled", "paused", "disabled"].includes(job.state) ? job.state : null,
          session_id: text(job.session_id) && identifier.test(job.session_id) ? job.session_id : null,
        };
      }) });
    }
    if (fileRoute) {
      if (!uploadAllowed.has(device)) return send(res, 404);
      return upload(req, res, device, path, query);
    }
    const search = new URLSearchParams(query);
    const listing = path === "/api/sessions" || path.endsWith("/messages");
    for (const [key, value] of search) {
      if (key === "around" && method === "GET" && path.endsWith("/messages") &&
          search.getAll("around").length === 1 && messageId(value)) continue;
      if (!listing || !["order", "limit", "offset", "source"].includes(key) ||
          !/^[a-zA-Z0-9_]{1,20}$/.test(value)) return send(res, 400);
    }
    const mediaHeaders = desktop ? desktopHeaders(apiKey, device, desktop, headers) : {};
    if (!mediaHeaders) return send(res, desktop === "frame" ? 403 : 400);
    let body;
    if (method === "POST" || rename) {
      const limit = rename ? 4096 : live ? (live === "reference" ? 2 * 1024 * 1024 : 131072) : desktop ? 16384 : image ? 8 * 1024 * 1024 : 1024 * 1024;
      if ((live || desktop || image || rename || secretRun) && headers["content-type"]?.split(";")[0].trim().toLowerCase() !== "application/json") return send(res, 415);
      if (secretRun && (req.headersDistinct["idempotency-key"]?.length !== 1 ||
          !/^[\x21-\x7e]{1,255}$/.test(headers["idempotency-key"]))) return send(res, 400);
      const chunks = [];
      let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        if (size > limit) return send(res, 413);
        chunks.push(chunk);
      }
      try {
        const bytes = Buffer.concat(chunks);
        body = JSON.parse(secretRun ? new TextDecoder("utf-8", { fatal: true }).decode(bytes) : bytes.toString());
      } catch { return send(res, 400); }
      if (!body || typeof body !== "object" || Array.isArray(body)) return send(res, 400);
      if (live && !validLive(live, body, headers["idempotency-key"], imageAllowed.has(device))) return send(res, 400);
      if (body.quote !== undefined && ((!image && !secretRun && path !== "/v1/runs") || !validQuote(body.quote))) return send(res, 400);
      if (!secretRun && body.secrets !== undefined) return send(res, 400);
      if (desktop && !validAction(desktop, body)) return send(res, 400);
      if (image) {
        // The quote was checked separately. Retain every existing image and field restriction.
        const { quote, ...media } = body;
        if (!validImages(media)) return send(res, 400);
      }
    }
    if (rename) {
      const title = newTitle(body);
      if (!title) return send(res, 400);
      const id = rename[1];
      const found = await upstream(path, { signal: AbortSignal.timeout(10000) });
      const { session } = found.ok ? await found.json() : (await found.body?.cancel(), {});
      if (!found.ok && found.status !== 404) return send(res, 502);
      // Only a chat this phone can already see in its list.
      if (session?.id !== id || session.source !== "dudan" || session.archived) return send(res, 404);
      const reply = await upstream(path, { method: "PATCH", headers: { "content-type": "application/json" },
        body: JSON.stringify({ title }), signal: AbortSignal.timeout(10000) });
      const saved = reply.ok ? (await reply.json()).session : await reply.body?.cancel();
      if (saved?.id !== id || saved.title !== title) return send(res, reply.status === 404 ? 404 : 502);
      return send(res, 200, { object: "hermes.session", session: { id, title } });
    }
    if (placement) return inbox.handle(device, body, (status, data) => send(res, status, data));
    if (path.startsWith("/v1/push/")) {
      const id = path.split("/").at(-1);
      if (listen) return next(device, res);
      if (ack) {
        store.ack(device, id);
        return send(res, 204);
      }
      if (!sender && !(privateWake && method === "GET")) return send(res, 404);
      if (method === "GET") {
        const wake = store.lookup(device, id);
        return wake ? send(res, 200, wake) : send(res, 404);
      }
      if (method === "DELETE") {
        store.unregister(device, id);
        return send(res, 204);
      }
      if (body.platform !== "android" || typeof body.token !== "string" ||
          !/^[\w.:-]{16,4096}$/.test(body.token)) return send(res, 400);
      return send(res, 200, store.register(device, body.token));
    }

    if ((path === "/v1/runs" || secretRun) && (typeof body.session_id !== "string" || !identifier.test(body.session_id) ||
        typeof body.input !== "string" || Object.keys(body).some(k => !runFields.has(k) &&
          !(secretRun && k === "secrets")))) return send(res, 400);
    if (secretRun) {
      if (!validSecrets(body, headers["idempotency-key"])) return send(res, 400);
      // Recheck on each send. A cached capability may predate a rollback or operator opt-out.
      const caps = await read("/v1/capabilities", 1024 * 1024);
      if (caps?.features?.secret_attachments?.version !== 1) return send(res, 404);
    }
    const events = image || path.endsWith("/events");
    const forward = { accept: events ? "text/event-stream" : "application/json", ...mediaHeaders };
    if (body) forward["content-type"] = "application/json";
    if (secretRun) forward["cache-control"] = "no-store";
    if (!desktop && headers["idempotency-key"]) forward["idempotency-key"] = headers["idempotency-key"];
    const controller = new AbortController();
    const starting = live === "start";
    if (events || starting) res.once("close", () => controller.abort());
    const reply = await upstream(path + (search.size ? "?" + search : ""), {
      method, headers: forward, body: JSON.stringify(body),
      signal: events ? controller.signal : starting ? AbortSignal.any([controller.signal, AbortSignal.timeout(28000)]) : AbortSignal.timeout(60000),
    });
    if (secretRun) return secretReceipt(reply, body, res, store);
    if (reply.ok && desktop === "frame") {
      const at = reply.headers.get("x-desktop-frame-at");
      const size = Number(reply.headers.get("content-length"));
      if (reply.headers.get("content-type") !== "image/png" || !/^\d{1,16}$/.test(at) ||
          !Number.isSafeInteger(size) || size < 8 || size > 8388608 || reply.headers.has("content-encoding")) {
        await reply.body?.cancel();
        return send(res, 502);
      }
      res.writeHead(200, { "content-type": "image/png", "cache-control": "no-store",
        "x-content-type-options": "nosniff", "x-desktop-frame-at": at, "content-length": size });
      return pipeline(Readable.fromWeb(reply.body), res);
    }
    if (reply.ok && image && reply.headers.get("content-type")?.split(";")[0] !== "text/event-stream") {
      await reply.body?.cancel();
      return send(res, 502);
    }
    if (reply.ok && (events || path.includes("/attachments/"))) {
      res.writeHead(reply.status, {
        "content-type": events ? "text/event-stream" : "application/octet-stream", "cache-control": "no-store",
      });
      return pipeline(Readable.fromWeb(reply.body), res);
    }
    const result = await reply.json();
    if (!reply.ok) {
      const code = result?.error?.code;
      return send(res, reply.status, { error: {
        code: typeof code === "string" && identifier.test(code) ? code : "request_failed",
        message: "Chat request failed",
      } });
    }
    if (path === "/v1/runs") {
      if (!identifier.test(result.run_id ?? "") || (result.session_id && result.session_id !== body.session_id)) return send(res, 502);
      store.track(result.run_id, body.session_id);
    }
    if (path.endsWith("/messages")) result.active_run_id ??= store.active(path.split("/")[3]) ?? null;
    if (path === "/v1/capabilities") {
      const endpoints = Object.fromEntries(Object.entries(result.endpoints ?? {}).filter(([name, spec]) =>
        name !== "secret_runs" && Object.hasOwn(routes, spec.method) && routes[spec.method].test(spec.path?.replace(/\{[^}]+\}/g, "1"))));
      const detail = result.endpoints?.skill;
      if (skillAllowed.has(device) && detail?.method === "GET" && detail.path === "/v1/skills/{name}") {
        if (fileReaders.has(device)) endpoints.skill_file = { method: "GET", path: "/v1/skill-files/{name}" };
        endpoints.skill = { method: "GET", path: "/v1/skills/{name}" };
      }
      if (renameAllowed.has(device) && Object.values(result.endpoints ?? {}).some(spec =>
        spec.method === "PATCH" && /^\/api\/sessions\/\{\w+\}$/.test(spec.path))) {
        endpoints.session_rename = { method: "PATCH", path: "/api/sessions/{session_id}" };
      }
      if (promptReaders.has(device)) endpoints.task_prompt = { method: "GET", path: "/v1/task-prompts/{id}" };
      if (taskAllowed.has(device)) endpoints.task_summaries = { method: "GET", path: "/v1/task-summaries" };
      if (privateWake) endpoints.push_next = { method: "GET", path: "/v1/push/next" };
      if (sender) endpoints.push_register = { method: "POST", path: "/v1/push/devices" };
      let features = desktopAllowed.has(device) ? desktopFeature(result.features?.desktop) : undefined;
      if (result.features?.message_references?.version === 1) features = { ...features, message_references: { version: 1 } };
      if (secretAllowed.has(device) && result.features?.secret_attachments?.version === 1) {
        features = { ...features, secret_attachments: { version: 1 } };
        endpoints.secret_runs = { method: "POST", path: "/v1/secret-runs" };
      }
      const live = device === liveDevice && liveFeature(result.features?.live, imageAllowed.has(device));
      if (live) features = { ...features, live };
      return send(res, 200, { model: result.model, endpoints, features });
    }
    if (method === "GET" && path === "/api/sessions" && labels && titleReaders.has(device)) {
      try { labels.apply(device, result); }
      catch { console.warn("Local chat title cache unavailable."); }
    }
    send(res, reply.status, result);
  }

  const server = createServer({ requestTimeout: 30000 }, (req, res) => {
    handle(req, res).catch(() => res.headersSent ? res.destroy() : send(res, 502));
  });
  server.once("close", () => { labels?.close(); inbox?.close(); });
  return { server, store, async tick() {
    try { await store.poll(read, heartbeat); }
    finally {
      if (privateWake) for (const finish of waiting.values()) finish();
      else await store.deliver();
    }
  } };
}

if (import.meta.main) {
  process.umask(0o077);
  const env = process.env;
  const json = file => JSON.parse(readFileSync(file, "utf8"));
  const projects = env.DUDAN_PROJECT_FILE ? projectList(json(env.DUDAN_PROJECT_FILE)) : undefined;
  const app = relay({
    apiKey: env.DUDAN_API_KEY, devices: json(env.DUDAN_DEVICE_FILE),
    port: Number(env.DUDAN_API_PORT), file: env.DUDAN_RELAY_DB,
    sender: env.DUDAN_FCM_FILE ? firebaseSender(json(env.DUDAN_FCM_FILE)) : null,
    heartbeat: env.DUDAN_HEARTBEAT_SESSION,
    placements: env.DUDAN_PLACEMENT_DB ? {
      file: env.DUDAN_PLACEMENT_DB, seedDevice: env.DUDAN_PLACEMENT_SEED_DEVICE,
      devices: env.DUDAN_PLACEMENT_DEVICES?.split(",").filter(Boolean) ?? [],
    } : undefined,
    privateWake: env.DUDAN_PRIVATE_WAKE === "1",
    titleDevices: env.DUDAN_TITLE_DEVICES?.split(",").filter(Boolean),
    renameDevices: env.DUDAN_RENAME_DEVICES?.split(",").filter(Boolean),
    titles: env.DUDAN_TITLE_HOME && env.DUDAN_TITLE_DB ?
      { file: env.DUDAN_TITLE_DB, generate: localTitleModel(env.DUDAN_TITLE_HOME),
        projects, classify: projects && localProjectModel(env.DUDAN_TITLE_HOME, projects) } : null,
    skillRoot: env.DUDAN_SKILL_ROOT,
    skillFileDevices: env.DUDAN_SKILL_FILE_DEVICES?.split(",").filter(Boolean),
    taskPromptDevices: env.DUDAN_TASK_PROMPT_DEVICES?.split(",").filter(Boolean),
    skillDevices: env.DUDAN_SKILL_DEVICES?.split(",").filter(Boolean),
    taskDevices: env.DUDAN_TASK_DEVICES?.split(",").filter(Boolean),
    uploadDevices: env.DUDAN_UPLOAD_DEVICES?.split(",").filter(Boolean),
    desktopDevices: env.DUDAN_DESKTOP_DEVICES?.split(",").filter(Boolean),
    liveDevice: env.DUDAN_LIVE_DEVICE,
    imageDevices: env.DUDAN_IMAGE_DEVICES?.split(",").filter(Boolean),
    secretDevices: env.DUDAN_SECRETS_DEVICES?.split(",").filter(Boolean),
  });
  app.server.listen(18700, "127.0.0.1");
  async function poll() {
    try { await app.tick(); }
    catch { console.warn("Chat status check unavailable. Retrying."); }
    setTimeout(poll, 15000);
  }
  poll();
}
