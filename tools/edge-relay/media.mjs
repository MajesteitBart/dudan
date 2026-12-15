import { createHmac } from "node:crypto";

const read = /^\/api\/sessions\/[\w-]{1,256}\/desktops(?:\/[\w-]{1,100}(?:\/(frame))?)?$/;
const write = /^\/api\/sessions\/[\w-]{1,256}\/desktops\/[\w-]{1,100}\/(grant|acquire|renew|input|release|handback)$/;

export function desktopAction(method, path) {
  if (method === "GET") {
    const match = read.exec(path);
    if (match) return match[1] ?? "read";
  }
  if (method === "POST") return write.exec(path)?.[1];
}

export function desktopFeature(feature) {
  if (feature?.version === 1 && feature.supported === true && Array.isArray(feature.transports) &&
      feature.transports.includes("png-poll")) {
    return { desktop: { version: 1, supported: true, transports: ["png-poll"], control: feature.control === true } };
  }
}

const token = value => typeof value === "string" && /^[\w-]{43}$/.test(value);
const only = (obj, ...names) => obj && typeof obj === "object" && !Array.isArray(obj) &&
  Object.keys(obj).every(k => names.includes(k));

// Scope the viewer to its enrollment. Booper checks its grant, lease, epoch and sequence
// against the current conversation and display on each operation.
export function desktopHeaders(apiKey, device, action, headers) {
  if (action === "read") return {};
  const viewer = headers["x-desktop-viewer"];
  if (!viewer || !/^[\w-]{16,100}$/.test(viewer)) return null;
  const scoped = createHmac("sha256", apiKey).update("dudan-viewer-v1/" + device + "/" + viewer).digest("base64url");
  const result = { "x-desktop-viewer": scoped };
  if (action === "frame") {
    if (!token(headers["x-desktop-grant"])) return null;
    result["x-desktop-grant"] = headers["x-desktop-grant"];
    result.accept = "image/png";
  }
  return result;
}

function validInput(i) {
  const pixel = n => Number.isInteger(n) && n >= 0 && n < 8192;
  const delta = n => Number.isInteger(n) && Math.abs(n) <= 20;
  switch (i?.kind) {
    case "tap": // Android also sends the end point of a tap.
    case "drag":
      return only(i, "kind", "x", "y", "toX", "toY") && pixel(i.x) && pixel(i.y) &&
        ((i.kind === "tap" && i.toX === undefined && i.toY === undefined) || (pixel(i.toX) && pixel(i.toY)));
    case "scroll": return only(i, "kind", "dx", "dy") && delta(i.dx) && delta(i.dy);
    case "text": return only(i, "kind", "text") && typeof i.text === "string" && i.text.length > 0 && i.text.length <= 4096;
    case "key": return only(i, "kind", "keys") && Array.isArray(i.keys) && i.keys.length >= 1 && i.keys.length <= 4 &&
      i.keys.every(k => typeof k === "string" && /^[\w+-]{1,30}$/.test(k));
    default: return false;
  }
}

export function validAction(action, body) {
  if (action === "grant" || action === "acquire") return only(body);
  if (action === "release" || action === "renew") return only(body, "lease") && token(body.lease);
  if (!Number.isSafeInteger(body.epoch) || body.epoch < 0) return false;
  if (action === "handback") return only(body, "epoch", "lease") && (body.lease === undefined || token(body.lease));
  return action === "input" && only(body, "epoch", "lease", "sequence", "input") && token(body.lease) &&
    Number.isSafeInteger(body.sequence) && body.sequence > 0 && validInput(body.input);
}

export const imageRoute = /^\/api\/sessions\/[\w-]{1,256}\/chat\/stream$/;

export function validImages(body) {
  if (!only(body, "message", "system_message", "model", "provider", "model_options") ||
      !Array.isArray(body.message) || body.message.length > 9) return false;
  let count = 0, bytes = 0, texts = 0;
  for (const part of body.message) {
    if (part?.type === "text" && only(part, "type", "text") && typeof part.text === "string" && ++texts === 1) continue;
    if (part?.type !== "image_url" || !only(part, "type", "image_url") || !only(part.image_url, "url")) return false;
    const url = part.image_url.url;
    const match = typeof url === "string" && /^data:image\/(jpeg|png);base64,([A-Za-z0-9+/]+={0,2})$/.exec(url);
    if (!match || match[2].length % 4 !== 0 || ++count > 8) return false;
    const image = Buffer.from(match[2], "base64");
    bytes += image.length;
    if (bytes > 5 * 1024 * 1024 || (match[1] === "jpeg" ? image.subarray(0, 3).toString("hex") !== "ffd8ff" :
        image.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a")) return false;
  }
  return count > 0;
}
