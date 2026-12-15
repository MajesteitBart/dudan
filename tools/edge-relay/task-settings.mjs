import { constants as fs } from "node:fs";
import { open } from "node:fs/promises";
import { join } from "node:path";
import { credentialText } from "./skill-files.mjs";

// Operator-supplied paths and parser only. Do not follow promptFile, commands, or
// any other paths from task definitions. Keep YAML diagnostics off the wire.
async function document(path, parse) {
  const file = await open(path, fs.O_RDONLY | fs.O_NOFOLLOW | fs.O_NONBLOCK);
  try {
    const stat = await file.stat();
    if (!stat.isFile() || stat.nlink !== 1 || stat.size > 256 * 1024) return null;
    return parse(await file.readFile("utf8"), { maxAliasCount: 0, logLevel: "silent" });
  } finally { await file.close(); }
}

const label = value => typeof value === "string" && /^[a-z0-9][a-z0-9_.:/-]{0,127}$/i.test(value) && !credentialText(value);
const positive = value => Number.isSafeInteger(value) && value > 0;

function settings(config, def, job) {
  if (def?.id !== job.id || def.schedule !== job.schedule?.expr ||
      (def.timezone ?? config.timezone) !== job.timezone || !["agent", "gated", "script"].includes(def.shape)) return null;
  const timeout_ms = def.timeoutMs ?? 600000;
  if (!positive(timeout_ms)) return null;
  if (def.shape === "script") return { type: "script", timeout_ms };

  // Booper's job-task.ts applies scheduler thinking only to an inherited model.
  const inherited = def.modelProfile == null;
  const profile = def.modelProfile ?? config.models.default;
  if (!label(profile) || !Object.hasOwn(config.models.profiles, profile)) return null;
  const { model, provider, thinking, maxModelCalls } = config.models.profiles[profile];
  const reasoning = (inherited ? config.scheduler.defaultThinking : null) ?? thinking ?? "off";
  if (!label(model) || !label(provider) || !["off", "minimal", "low", "medium", "high", "xhigh"].includes(reasoning)) return null;
  const limits = [def.maxModelCalls, maxModelCalls].filter(n => n != null);
  if (!limits.every(positive)) return null;
  return { type: def.shape, timeout_ms, model, provider, profile, inherited, reasoning,
    max_calls: limits.length ? Math.min(...limits) : null };
}

// Only resolve jobs Clark has already returned to this device. A missing or
// incompatible configuration must not prevent reading schedules or prompts.
export async function taskSettings({ home, parse }, jobs) {
  const result = new Map();
  try {
    const config = await document(join(home, "booper.yaml"), parse);
    if (config?.scheduler?.jobsDir !== join(home, "jobs")) return result;
    const dir = await open(join(home, "jobs"), fs.O_RDONLY | fs.O_DIRECTORY | fs.O_NOFOLLOW);
    try {
      const base = process.platform === "linux" ? "/proc/self/fd/" + dir.fd : join(home, "jobs");
      for (const job of jobs) {
        if (typeof job?.id !== "string" || !/^[\w-]{1,128}$/.test(job.id)) continue;
        try {
          const def = await document(join(base, job.id + ".yaml"), parse);
          const value = settings(config, def, job);
          if (value) result.set(job.id, value);
        } catch { /* Leave this job's settings unavailable. */ }
      }
    } finally { await dir.close(); }
  } catch { /* Never return configuration errors or fall back to the chat model. */ }
  return result;
}
