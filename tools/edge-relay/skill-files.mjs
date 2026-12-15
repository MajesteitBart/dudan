import { constants as fs } from "node:fs";
import { open, lstat, readdir } from "node:fs/promises";
import { isAbsolute, join } from "node:path";

const limit = 512 * 1024;
const sensitive = /credential|secret|password|passwd|token|private[-_]?key|api[-_]?key|^id_|^env(?:\.|$)|^node_modules$|^__pycache__$/i;
const readable = /\.(?:md|txt|rst|csv|tsv|json|yaml|yml|toml|js|mjs|cjs|ts|tsx|jsx|py|rb|sh|bash|ps1|go|rs|sql|css|html|xml)$/i;
const safe = part => /^[\p{L}\p{N}_-][\p{L}\p{N}_. -]{0,199}$/u.test(part) &&
  !/[. ]$/.test(part) && !sensitive.test(part);
const linux = process.platform === "linux";

// Pin each parent directory while descending on the relay host. Never follow links.
async function visit(path, directory, fn) {
  const stat = await lstat(path);
  if (directory ? !stat.isDirectory() : !stat.isFile() || stat.nlink !== 1) return null;
  const handle = await open(path, fs.O_RDONLY | fs.O_NOFOLLOW | fs.O_NONBLOCK | (directory ? fs.O_DIRECTORY : 0));
  try {
    const current = await handle.stat();
    if (stat.dev !== current.dev || stat.ino !== current.ino) return null;
    if (directory) return await fn(linux ? "/proc/self/fd/" + handle.fd : path);
    if (!current.isFile() || current.nlink !== 1 || current.size > limit) return null;
    const buffer = Buffer.alloc(current.size + 1);
    const { bytesRead } = await handle.read(buffer);
    if (bytesRead !== current.size) return null;
    return new TextDecoder("utf-8", { fatal: true }).decode(buffer.subarray(0, bytesRead));
  } finally { await handle.close(); }
}

export function credentialText(body) {
  return /-----BEGIN [\w ]*PRIVATE KEY-----|\b(?:gh[pousr]_|github_pat_|sk-|AKIA|xox[baprs]-)[\w-]{16,}|(?:password|passwd|token|secret|api[_-]?key|authorization)["']?\s*[:=]\s*\S|(?:Basic|Bearer)\s+[a-z0-9+/_=-]{6,}/i.test(body);
}

// Only the upstream catalog can select a skill. Verify the exact document before
// exposing relative filenames. Opening a document never runs scripts or loads siblings.
export async function skillFiles(root, result, requested) {
  try {
    if (!isAbsolute(root) || typeof result.content !== "string") return null;
    const parts = result.path.split("/");
    if (parts.pop() !== "SKILL.md" || !parts.length || parts.length > 16 || !parts.every(safe)) return null;
    const files = [];
    let remaining = 2048;
    async function walk(dir, prefix, depth) {
      const entries = await readdir(dir, { withFileTypes: true });
      if (prefix && entries.some(e => e.name.toLowerCase() === "skill.md")) return null;
      for (const entry of entries) {
        if (--remaining < 0) break;
        const name = entry.name;
        if (!safe(name) || name.toLowerCase() === "skill.md") continue;
        const relative = prefix + name;
        const file = join(dir, name);
        if (entry.isDirectory() && depth < 10 && (!requested || requested.startsWith(relative + "/"))) {
          const value = await visit(file, true, child => walk(child, relative + "/", depth + 1));
          if (requested && value != null) return value;
        } else if (entry.isFile() && readable.test(name)) {
          if (requested === relative) {
            const body = await visit(file, false);
            if (body == null || body.includes("\0")) return null;
            // In Markdown prose "with bearer authentication" names the scheme.
            // Leave headers, token suffixes and the rest of the document in the scan.
            const scan = /\.md$/i.test(name)
              ? body.replace(/\bwith bearer authentication(?=\s|[.,;!?](?:\s|$)|$)/gi, "with authentication")
              : body;
            return credentialText(scan) ? null : body;
          }
          if (!requested) {
            const st = await lstat(file);
            if (st.isFile() && st.nlink === 1 && st.size <= limit) files.push(relative);
          }
        }
      }
      return requested ? null : files.sort();
    }
    async function descend(dir, index) {
      if (index < parts.length) return visit(join(dir, parts[index]), true, child => descend(child, index + 1));
      if (await visit(join(dir, "SKILL.md"), false) !== result.content) return null;
      return walk(dir, "", 0);
    }
    return await visit(root, true, dir => descend(dir, 0));
  } catch { return null; }
}
