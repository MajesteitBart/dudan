import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { authenticate } from "./devices.mjs";
import { firebaseSender } from "./fcm.mjs";
import { wakeStore } from "./wakes.mjs";

const identifier = /^[a-zA-Z0-9_-]{1,256}$/;
const routes = {
  GET: /^\/(?:v1\/(?:capabilities|models|skills|runs\/[\w-]+(?:\/events)?|push\/wakes\/[\w-]+)|api\/(?:model\/options|sessions(?:\/[\w-]+\/(?:messages|attachments\/[\w-]+\/\d+))?))$/,
  POST: /^\/(?:api\/sessions|v1\/(?:runs(?:\/[\w-]+\/(?:steer|stop|approval))?|push\/devices))$/,
  DELETE: /^\/v1\/push\/devices\/[\w-]+$/,
};

function send(res, status, value) {
  res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" });
  res.end(JSON.stringify(value));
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

export function relay({ apiKey, devices, port, file, sender, heartbeat }) {
  if (!apiKey || !Number.isInteger(port) || port < 1 || port > 65535 ||
      (heartbeat && !identifier.test(heartbeat))) throw new Error("Invalid relay configuration");
  const store = wakeStore(file, sender, devices);
  const allow = limiter();
  const upstream = (path, options = {}) => fetch("http://127.0.0.1:" + port + path, {
    redirect: "error", ...options,
    headers: { authorization: "Bearer " + apiKey, ...options.headers },
  });
  const read = async path => {
    const response = await upstream(path, { signal: AbortSignal.timeout(10000) });
    if (!response.ok) throw new Error("Upstream unavailable");
    return response.json();
  };
  async function handle(req, res) {
    const { method, headers } = req;
    const [path, query] = req.url.split("?");
    // Caddy replaces this header with the socket peer. Only the private reverse tunnel can reach us.
    if (!allow("ip:" + (headers["x-dudan-peer"] || req.socket.remoteAddress), 240)) return send(res, 429);
    if ("origin" in headers || !Object.hasOwn(routes, method) || !routes[method].test(path)) return send(res, 404);
    const device = authenticate(headers, apiKey, devices);
    if (!device) return send(res, 401);
    if (!allow("phone:" + device, 180) || (method === "POST" && !allow("write:" + device, 30))) return send(res, 429);
    const search = new URLSearchParams(query);
    const listing = path === "/api/sessions" || path.endsWith("/messages");
    for (const [key, value] of search) {
      if (!listing || !["order", "limit", "offset", "source"].includes(key) ||
          !/^[a-zA-Z0-9_]{1,20}$/.test(value)) return send(res, 400);
    }
    let body;
    if (method === "POST") {
      const chunks = [];
      let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        if (size > 1024 * 1024) return send(res, 413);
        chunks.push(chunk);
      }
      try { body = JSON.parse(Buffer.concat(chunks).toString()); }
      catch { return send(res, 400); }
      if (!body || typeof body !== "object" || Array.isArray(body)) return send(res, 400);
    }
    if (path.startsWith("/v1/push/")) {
      if (!sender) return send(res, 404);
      const id = path.split("/").at(-1);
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

    if (path === "/v1/runs" && (typeof body.session_id !== "string" || !identifier.test(body.session_id) ||
        typeof body.input !== "string" || Object.keys(body).some(k =>
          !["session_id", "input", "instructions", "provider", "model", "model_options"].includes(k)))) return send(res, 400);
    const forward = { accept: path.endsWith("/events") ? "text/event-stream" : "application/json" };
    if (body) forward["content-type"] = "application/json";
    if (headers["idempotency-key"]) forward["idempotency-key"] = headers["idempotency-key"];
    const controller = new AbortController();
    const events = path.endsWith("/events");
    if (events) res.once("close", () => controller.abort());
    const reply = await upstream(path + (search.size ? "?" + search : ""), {
      method, headers: forward, body: JSON.stringify(body),
      signal: events ? controller.signal : AbortSignal.timeout(60000),
    });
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
      const endpoints = Object.fromEntries(Object.entries(result.endpoints ?? {}).filter(([, spec]) =>
        Object.hasOwn(routes, spec.method) && routes[spec.method].test(spec.path?.replace(/\{[^}]+\}/g, "1"))));
      if (sender) endpoints.push_register = { method: "POST", path: "/v1/push/devices" };
      return send(res, 200, { model: result.model, endpoints });
    }
    send(res, reply.status, result);
  }

  const server = createServer({ requestTimeout: 30000 }, (req, res) => {
    handle(req, res).catch(() => res.headersSent ? res.destroy() : send(res, 502));
  });
  return { server, store, async tick() {
    try { await store.poll(read, heartbeat); }
    finally { await store.deliver(); }
  } };
}

if (import.meta.main) {
  process.umask(0o077);
  const env = process.env;
  const json = file => JSON.parse(readFileSync(file, "utf8"));
  const app = relay({
    apiKey: env.DUDAN_API_KEY, devices: json(env.DUDAN_DEVICE_FILE),
    port: Number(env.DUDAN_API_PORT), file: env.DUDAN_RELAY_DB,
    sender: env.DUDAN_FCM_FILE ? firebaseSender(json(env.DUDAN_FCM_FILE)) : null,
    heartbeat: env.DUDAN_HEARTBEAT_SESSION,
  });
  app.server.listen(18700, "127.0.0.1");
  async function poll() {
    try { await app.tick(); }
    catch { console.warn("Chat status check unavailable. Retrying."); }
    setTimeout(poll, 15000);
  }
  poll();
}
