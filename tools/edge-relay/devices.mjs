import { createHash, createHmac, randomBytes, timingSafeEqual } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";

const digest = value => createHash("sha256").update(value).digest("base64url");
const proof = (apiKey, id) => createHmac("sha256", apiKey).update("dudan-mobile-v1/" + id).digest("base64url");
const equal = (a, b) => typeof a === "string" && typeof b === "string" &&
  timingSafeEqual(Buffer.from(digest(a)), Buffer.from(digest(b)));

// One enrollment per phone. The upstream bearer never leaves the private host.
export function enroll(origin, apiKey) {
  const url = new URL(origin);
  if (url.protocol !== "https:" || url.origin !== origin || !apiKey) throw new Error("Expected HTTPS origin and API key");
  const id = randomBytes(16).toString("hex");
  const secret = randomBytes(32).toString("base64url");
  return {
    id, hash: digest(secret),
    code: ["dudan1", digest(origin), id, secret, proof(apiKey, id)].join("."),
  };
}

export function authenticate(headers, apiKey, devices) {
  const match = /^Bearer dudan1\.([0-9a-f]{32})\.([\w-]{43})\.([\w-]{43})$/.exec(headers.authorization ?? "");
  if (!match) return null;
  const [, id, secret, credential] = match;
  if (!equal(credential, proof(apiKey, id))) return null;
  return equal(devices[id], digest(secret)) ? id : null;
}

if (import.meta.main) {
  process.umask(0o077);
  const [origin, output] = process.argv.slice(2);
  const { DUDAN_DEVICE_FILE, DUDAN_API_KEY } = process.env;
  const devices = JSON.parse(readFileSync(DUDAN_DEVICE_FILE, "utf8"));
  const { id, hash, code } = enroll(origin, DUDAN_API_KEY);
  writeFileSync(output, code, { flag: "wx", mode: 0o600 });
  writeFileSync(DUDAN_DEVICE_FILE, JSON.stringify({ ...devices, [id]: hash }, null, 2), { mode: 0o600 });
}
