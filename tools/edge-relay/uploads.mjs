import { createHmac, timingSafeEqual } from "node:crypto";

const maxFile = 250 * 1024 * 1024;
const maxChunk = 2 * 1024 * 1024;
const item = /^\/uploads\/([a-f0-9]{32})\.([a-zA-Z0-9_-]{43})$/;

export function uploadRoute(method, path) {
  return (method === "GET" && path === "/health") || (method === "POST" && path === "/uploads") ||
    (["GET", "PUT", "DELETE"].includes(method) && item.test(path));
}

// Bind the upstream ID to its creating phone. A leaked handle alone, a direct client's ID or
// a different enrollment can't read, replace or cancel an upload. No file data is stored here.
export function uploadHandler(apiKey, upstream, send) {
  const sign = (device, id) => createHmac("sha256", apiKey).update("dudan-upload-v1/" + device + "/" + id).digest("base64url");
  const inFlight = new Map();
  return async function upload(req, res, device, path, query) {
    const { method, headers } = req;
    const match = item.exec(path);
    if (match && !timingSafeEqual(Buffer.from(match[2]), Buffer.from(sign(device, match[1])))) return send(res, 404);
    let route = match ? "/uploads/" + match[1] : path;
    if (method === "PUT") {
      if (!/^offset=(0|[1-9]\d{0,8})$/.test(query) || Number(query.slice(7)) > maxFile) return send(res, 400);
      route += "?" + query;
    } else if (query !== undefined) return send(res, 400);
    if ((inFlight.get(device) ?? 0) >= 4) return send(res, 429);
    inFlight.set(device, (inFlight.get(device) ?? 0) + 1);
    try {
      const options = { method, signal: AbortSignal.timeout(60000) };
      if (method === "PUT" || method === "POST") {
        const length = Number(headers["content-length"]);
        if (headers["transfer-encoding"] || !Number.isSafeInteger(length) || length < 0) return send(res, 411);
        if (length > (method === "PUT" ? maxChunk : 8192)) return send(res, 413);
        const type = method === "PUT" ? "application/octet-stream" : "application/json";
        if (headers["content-type"]?.split(";")[0].trim().toLowerCase() !== type) return send(res, 415);
        options.headers = { "content-type": type };
        // One small chunk per request. Preserve a zero-byte PUT to recover a lost final response.
        const chunks = [];
        for await (const chunk of req) chunks.push(chunk);
        if (!req.complete) return send(res, 400);
        options.body = Buffer.concat(chunks, length);
        if (method === "POST") {
          let file;
          try { file = JSON.parse(options.body); } catch { return send(res, 400); }
          if (!file || typeof file.name !== "string" || !file.name.trim() || file.name.length > 1024 ||
              !Number.isSafeInteger(file.size) || file.size < 1 ||
              (file.mime !== undefined && (typeof file.mime !== "string" || file.mime.length > 255)) ||
              Object.keys(file).some(key => !["name", "mime", "size"].includes(key))) return send(res, 400);
          if (file.size > maxFile) return send(res, 413);
          options.body = JSON.stringify(file);
        }
      }
      const response = await upstream(route, options);
      if (method === "DELETE" && response.status === 204) return send(res, 204);
      const data = await response.json();
      const offsetValid = Number.isSafeInteger(data.offset) && data.offset >= 0 && data.offset <= maxFile;
      if (!response.ok) {
        const code = data.error?.code;
        const error = { code: typeof code === "string" && /^[a-z_]{1,48}$/.test(code) ? code : "upload_failed" };
        const conflict = response.status === 409 && offsetValid;
        return send(res, response.status, conflict ? { error, offset: data.offset } : { error });
      }
      if (path === "/health" || method === "POST") {
        if (!Number.isSafeInteger(data.chunk_bytes) || data.chunk_bytes < 256 * 1024) return send(res, 502);
        const chunk_bytes = Math.min(maxChunk, data.chunk_bytes);
        if (path === "/health") {
          if (data.ok !== true || !Number.isSafeInteger(data.max_bytes) || data.max_bytes <= 0) return send(res, 502);
          return send(res, 200, { ok: true, max_bytes: Math.min(maxFile, data.max_bytes), chunk_bytes });
        }
        if (typeof data.id !== "string" || !/^[a-f0-9]{32}$/.test(data.id) || data.offset !== 0) return send(res, 502);
        return send(res, 201, { id: data.id + "." + sign(device, data.id), offset: 0, chunk_bytes });
      }
      if (!offsetValid || typeof data.complete !== "boolean") return send(res, 502);
      const result = { offset: data.offset, complete: data.complete };
      if (data.complete) {
        if (typeof data.path !== "string" || !data.path || typeof data.sha256 !== "string" ||
            !/^[a-f0-9]{64}$/.test(data.sha256)) return send(res, 502);
        Object.assign(result, { path: data.path, sha256: data.sha256 });
      }
      return send(res, 200, result);
    } finally {
      const remaining = inFlight.get(device) - 1;
      if (remaining) inFlight.set(device, remaining);
      else inFlight.delete(device);
    }
  };
}
