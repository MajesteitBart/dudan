// Local stand-in for the Hermes Agent API server, for UI development without a live agent.
// Mirrors the wire contract of gateway/platforms/api_server.py (Hermes 0.21): sessions, runs with
// SSE events, session chat stream, approvals, model options, skills and jobs. It also serves
// GET /v1/skills/{name}, which stock Hermes lacks (tools/hermes-patches/skills-api.patch adds it),
// and advertises it in /v1/capabilities. MOCK_NO_SKILL_DETAIL=1 leaves that endpoint out, like stock
// Hermes; MOCK_SKILLS_500=1 makes GET /v1/skills fail with the 500 stock Hermes gives.
// A message with a $skill tag shows a skill_view step for each tagged skill. The log shows the
// instructions and system_message each turn received.
// Scheduled tasks can be listed, created, changed, deleted, paused, resumed and run, in stock Hermes'
// shape; MOCK_CLARK_JOBS=1 answers like Clark's dudan channel and MOCK_CLARK_JOBS=old like a Clark
// from before job management (see jobs.mjs). With MOCK_CLARK_JOBS=1, Run now on a task that delivers
// to this app writes a scheduled_result row with a file into the task's own chat, which the session
// list marks with job_id, and GET /api/sessions/{id}/attachments/result-<row>/0 serves the file.
//
// Usage: node tools/mock-hermes/server.mjs [port] [upload-port]
//   port         the Hermes API (default 8642)
//   upload-port  the file upload service, same protocol as tools/hermes-upload/dudan_upload.py
//                (default 8645). Files go to <OS temp dir>/dudan-mock-uploads; upload state lives
//                in memory and is gone after a restart.
// API key for both: dev-key-dudan-0000000000 (or set MOCK_KEY).
// With Rich replies on, questions with "vergelijk", "formulier", "grafiek" or "stappen" get OpenUI
// replies (see openui-demo.mjs), and turns with attached files get a reply that names them.
// MOCK_LANG=en switches the seeded chats and scripted replies from Dutch to English, as used for
// the README screenshots.
// Questions with "op de achtergrond" or "in the background" start a detached subagent, the way
// Hermes' delegate_task does: the run ends at once and the worker's result lands in the transcript
// MOCK_BACKGROUND_MS later (default 20000), without a new turn.
// MOCK_PROJECTS=1 adds a fuller chat list, filed under projects the way the relay files chats.
// MOCK_MORNING=1 enables Booper jobs, a main chat, private widget refresh, previous job chat and
// structured replies. Use MOCK_HOST=127.0.0.1 and MOCK_LANG=en for MainChatJourneyTest.
// MOCK_SECRETS=1 runs SecretJourneyTest locally. The mock accepts only the test's synthetic value.
// From the Android emulator the host is http://10.0.2.2:<port>.

import http from "node:http";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { createReadStream, mkdirSync } from "node:fs";
import { open, rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileReply, openUiReply } from "./openui-demo.mjs";
import { DESKTOP, DESKTOP_SESSION, desktopFeature, handleDesktop, seedDesktopConversation } from "./desktop.mjs";
import { CLARK, MAIN, MORNING, handleJobs, jobEndpoints, seedJobs, setResultSink } from "./jobs.mjs";

const PORT = Number(process.argv[2] ?? 8642);
const UPLOAD_PORT = Number(process.argv[3] ?? 8645);
const SECRETS = process.env.MOCK_SECRETS === "1";
const TEST_VALUE = "dudan-synthetic-secret-7421";
const HOST = process.env.MOCK_HOST ?? (MORNING || SECRETS ? "127.0.0.1" : "0.0.0.0");
if (SECRETS && !["127.0.0.1", "::1"].includes(HOST)) throw new Error("The secret fixture requires loopback.");
const secretKeys = new Map(); // Idempotency-Key -> run id and digest of public fields
const followUpAttempts = new Set();
const streamKeys = new Map(); // Idempotency-Key -> run id of a photo turn
const KEY = process.env.MOCK_KEY ?? "dev-key-dudan-0000000000";
const LANG = process.env.MOCK_LANG === "en" ? "en" : "nl";
const SKILL_DETAIL = process.env.MOCK_NO_SKILL_DETAIL !== "1";
const SKILLS_500 = process.env.MOCK_SKILLS_500 === "1";

// What the scripted agent says around its tool calls.
const TURN_TEXT = {
  nl: {
    thinking: "De gebruiker wil een antwoord. Ik zoek eerst even op.",
    interim: "Ik heb resultaten gevonden, nu lees ik je notities.",
    denied: "Oké, ik heb niets verwijderd.",
    image: "Ik zie een afbeelding. ",
    cleanupThinking: "Eerst kijken wat er in de exportmap staat voordat ik iets weghaal.",
    cleanupInterim: "Alles in die map is ouder dan zes maanden. Ik verwijder de hele map.",
    cleanedUp: "Klaar. Ik heb `~/tmp/old-exports` verwijderd; dat maakt 2,1 GB vrij.",
    dispatched: "Ik heb een subagent op pad gestuurd om de vluchten te vergelijken. Het resultaat komt vanzelf in dit gesprek.",
    workerGoal: "Vergelijk vluchten Amsterdam–Lissabon op 14 november",
    workerResult: "De goedkoopste directe vlucht is **TAP TP671** om 06:15 voor €89. KLM KL1691 om 09:40 kost €134.",
    reviewed: "Ik heb het resultaat bekeken. De goedkoopste directe vlucht is TAP TP671 om 06:15 voor €89. Zal ik hem voor je vastzetten?",
  },
  en: {
    thinking: "The user wants an answer. I'll look it up first.",
    interim: "Found a few results. Now I'll read your notes.",
    denied: "OK, I didn't delete anything.",
    image: "I can see an image. ",
    cleanupThinking: "Let me check what's in the exports folder before I remove anything.",
    cleanupInterim: "Everything in there is more than six months old. I'll remove the whole folder.",
    cleanedUp: "Done. I removed `~/tmp/old-exports` and freed 2.1 GB.",
    dispatched: "I sent a subagent off to compare the flights. Its result will show up in this chat by itself.",
    workerGoal: "Compare flights Amsterdam–Lisbon on 14 November",
    workerResult: "The cheapest direct flight is **TAP TP671** at 06:15 for €89. KLM KL1691 at 09:40 costs €134.",
    reviewed: "I looked at the result. The cheapest direct flight is TAP TP671 at 06:15 for €89. Shall I hold it for you?",
  },
}[LANG];

const sessions = new Map(); // id -> { meta, messages }
// Hermes' message ids are SQLite row ids: unique across sessions and increasing.
let lastRowId = 0;
const rowId = () => ++lastRowId;
const BACKGROUND_MS = Number(process.env.MOCK_BACKGROUND_MS ?? 20000);
const runs = new Map(); // id -> { status, output, error, events: [], listeners: Set, approval, stop }
const now = () => Date.now() / 1000;

const SEED_TEXT = {
  nl: {
    holidayTitle: "Herfstvakantie regio Midden",
    holidayQuestion: "Wanneer is de herfstvakantie 2026 in regio Midden?",
    holidayQuery: "herfstvakantie 2026 regio midden",
    holidayResult: "rijksoverheid.nl: regio Midden 17 t/m 25 oktober 2026",
    holidayAnswer: "De herfstvakantie voor **regio Midden** loopt van **zaterdag 17 oktober** tot en met **zondag 25 oktober 2026**.\n\nZal ik hem in je agenda zetten?",
    codeTitle: "Drizzle schema voor doos",
    codeQuestion: "Schrijf een Drizzle schema voor accounts en threads",
  },
  en: {
    holidayTitle: "Autumn school break",
    holidayQuestion: "When is the autumn school break this year?",
    holidayQuery: "autumn school break 2026",
    holidayResult: "rijksoverheid.nl: region Central, 17 to 25 October 2026",
    holidayAnswer: "The autumn break for **region Central** runs from **Saturday 17 October** to **Sunday 25 October 2026**.\n\nShall I put it in your calendar?",
    codeTitle: "Drizzle schema for the inbox",
    codeQuestion: "Write a Drizzle schema for accounts and threads",
  },
}[LANG];

function seed() {
  const id = "dudan_seed_herfst";
  const t = now() - 3600;
  sessions.set(id, {
    meta: { id, source: "api_server", title: SEED_TEXT.holidayTitle, started_at: t, last_active: t + 60, pinned: true, message_count: 4 },
    messages: [
      { id: rowId(), role: "user", content: SEED_TEXT.holidayQuestion, timestamp: t },
      { id: rowId(), role: "assistant", content: "", tool_calls: [{ id: "c1", type: "function", function: { name: "web_search", arguments: JSON.stringify({ query: SEED_TEXT.holidayQuery }) } }], timestamp: t + 5 },
      { id: rowId(), role: "tool", tool_call_id: "c1", content: SEED_TEXT.holidayResult, timestamp: t + 9 },
      { id: rowId(), role: "assistant", content: SEED_TEXT.holidayAnswer, timestamp: t + 14 },
    ],
  });
  const id2 = "dudan_seed_code";
  sessions.set(id2, {
    meta: { id: id2, source: "api_server", title: SEED_TEXT.codeTitle, started_at: t - 86400, last_active: t - 86000, pinned: false, message_count: 2 },
    messages: [
      { id: rowId(), role: "user", content: SEED_TEXT.codeQuestion, timestamp: t - 86400 },
      { id: rowId(), role: "assistant", content: "```typescript\nimport { sqliteTable, text, integer } from 'drizzle-orm/sqlite-core';\n\nexport const accounts = sqliteTable('accounts', {\n  id: text('id').primaryKey(),\n  email: text('email').notNull(),\n});\n```", timestamp: t - 86380 },
    ],
  });
  if (DESKTOP) sessions.set(DESKTOP_SESSION, seedDesktopConversation(LANG, rowId, t));
  if (SECRETS) {
    const id = "dudan_secret_test";
    sessions.set(id, {
      meta: { id, source: "dudan", title: LANG === "en" ? "Check the connection" : "Verbinding controleren",
        started_at: t, last_active: t, pinned: false, message_count: 1 },
      messages: [{ id: rowId(), role: "assistant", content: LANG === "en" ? "Ready for the test." : "Klaar voor de test.", timestamp: t }],
    });
  }
  if (process.env.MOCK_PROJECTS === "1") seedProjects(t);
}

function seedProjects(t) {
  const chats = LANG === "en" ? [
    ["Website", "Homepage copy for spring", "Rewrite the homepage for the spring campaign"],
    ["Website", "Broken links on the pricing page and the older help articles", "Which links are broken?"],
    ["Client portal", "Invoice export fails on Safari", "Why does the invoice export fail?"],
    ["Client portal", "Release notes 4.2", "Draft the release notes"],
    ["Home", "Birthday trip with the kids", "Where can we go with three kids?"],
    [null, "How does DNS caching work?", "How does DNS caching work?"],
  ] : [
    ["Website", "Homepagetekst voor het voorjaar", "Herschrijf de homepage voor de voorjaarscampagne"],
    ["Website", "Kapotte links op de prijspagina en in de oudere helpartikelen", "Welke links zijn kapot?"],
    ["Klantportaal", "Factuurexport werkt niet in Safari", "Waarom werkt de factuurexport niet?"],
    ["Klantportaal", "Release notes 4.2", "Schrijf de release notes"],
    ["Thuis", "Verjaardagsuitje met de kinderen", "Waar kunnen we heen met drie kinderen?"],
    [null, "Hoe werkt DNS-caching?", "Hoe werkt DNS-caching?"],
  ];
  chats.forEach(([project, title, question], i) => {
    const at = t - 7200 * (i + 1);
    sessions.set(`dudan_seed_project_${i}`, {
      meta: { id: `dudan_seed_project_${i}`, source: "api_server", title, project, started_at: at, last_active: at + 60, pinned: false, message_count: 2 },
      messages: [
        { id: rowId(), role: "user", content: question, timestamp: at },
        { id: rowId(), role: "assistant", content: SEED_TEXT.holidayAnswer, timestamp: at + 14 },
      ],
    });
  });
}
seed();

// A scheduled task's result, the way Clark writes it into a dudan chat: a passive assistant row with
// display_kind scheduled_result, its files under the input id result-<row id>. The chat is made when
// the first result comes in, and again after it was deleted.
const resultFiles = new Map(); // "session/input/index" -> { bytes, mime }
setResultSink(({ session: id, job, title, text, file, at }) => {
  const t = at ?? now();
  let s = sessions.get(id);
  if (!s) {
    s = { meta: { id, source: "api_server", title, started_at: t, last_active: t, pinned: false, message_count: 0, job_id: job }, messages: [] };
    if (MORNING) {
      s.meta.source = "dudan";
      if (id === MAIN.session_id) Object.assign(s.meta, { main_chat: true, title: MAIN.name, job_id: null });
      if (id === "task-dudan-today") s.meta.widget_only = true;
      if (id === "task-morning-brief") s.meta.job_history = true;
    }
    sessions.set(id, s);
  }
  const rid = rowId();
  const attachments = [];
  if (file) {
    const bytes = Buffer.from(file.text, "utf8");
    const input = `result-${rid}`;
    resultFiles.set(`${id}/${input}/0`, { bytes, mime: file.mime });
    attachments.push({
      version: 1, session_id: id, input_id: input, index: 0, name: file.name, mime_type: file.mime,
      size: bytes.length, sha256: createHash("sha256").update(bytes).digest("hex"),
    });
  }
  const row = { id: rid, role: "assistant", content: text, display_kind: "scheduled_result", scheduled: { job_id: job, title }, attachments, timestamp: t };
  if (MORNING) {
    s.meta.latest_delivery_id = `delivery-${rid}`;
    row.feedback = { delivery_id: s.meta.latest_delivery_id };
  }
  s.messages.push(row);
  s.meta.last_active = Math.max(s.meta.last_active, t);
  s.meta.message_count = s.messages.length;
  console.log(`  scheduled result for ${id} (${job})`);
  return row;
});
seedJobs(LANG);

// Questions containing "english" get a short English answer, for testing the English voice.
const answer = (question) => LANG === "en" || /english/i.test(question)
  ? "Sure. This quarter has three priorities: ship the assistant, close two new clients, and take a proper week off."
  : `Goede vraag. Dit is een **testantwoord** van de mock-server op: _${question.slice(0, 80)}_

## Wat ik deed
1. Ik zocht op het web naar actuele bronnen.
2. Ik las het bestand \`notes.md\` in je vault.
3. Ik vatte het samen.

- Punt een met een [link](https://hermes-agent.nousresearch.com)
- Punt twee
  - Genest punt

| Onderdeel | Status |
|---|---|
| Streaming | werkt |
| Tools | werkt |

\`\`\`kotlin
fun greet(name: String) = "Hallo, $name"
\`\`\`

Nog iets anders waarmee ik je kan helpen?`;

function send(res, status, body, headers = {}) {
  res.writeHead(status, { "Content-Type": "application/json", ...headers });
  res.end(body === undefined ? "" : JSON.stringify(body));
}

function authorized(req) {
  return req.headers.authorization === `Bearer ${KEY}`;
}

async function readBody(req) {
  let data = "";
  for await (const chunk of req) data += chunk;
  if (!data) return {};
  try {
    return JSON.parse(data);
  } catch {
    return null;
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function textOf(content) {
  if (typeof content === "string") return content;
  if (Array.isArray(content)) return content.filter((p) => p.type === "text").map((p) => p.text).join("\n");
  return "";
}

// Skills as Hermes keeps them: SKILL.md is frontmatter plus a markdown body, and files next to it
// sit in references/, scripts/, templates/ or assets/.
const SKILLS = [
  {
    name: "github-pr-workflow", description: "Open, review and merge pull requests with gh", category: "software",
    body: `# GitHub PR workflow

Use this skill when the user asks to open, update, review or merge a pull request.

## Steps

1. Check the branch: \`git status\` and \`git log --oneline -5\`. Never work on \`main\`.
2. Push the branch and open the PR with \`gh pr create --fill\`. Keep the description short: what changed and why.
3. Wait for CI with \`scripts/wait-for-ci.sh <pr-number>\`. Read the logs of a failing check before you change anything.
4. Merge with \`gh pr merge --squash --delete-branch\` once CI is green and a reviewer approved.

## Rules

- Don't force-push to a branch someone else is reviewing.
- Ask before you merge.
`,
    files: { scripts: ["scripts/wait-for-ci.sh"], references: ["references/review-checklist.md"] },
  },
  {
    name: "obsidian-notes", description: "Search and write notes in the Obsidian vault", category: "knowledge",
    body: `# Obsidian notes

The vault lives in \`~/vault\`. Search it before you write, and link new notes to the ones that exist.

## Searching

Use \`rg -i --type md "<words>" ~/vault\`. Read the two or three best matches before you answer.

## Writing

- One idea per note. Titles in sentence case.
- Put new notes in \`Inbox/\` unless the user names a folder; \`references/folders.md\` lists them.
- Link related notes with \`[[Title]]\`.
`,
    files: { references: ["references/folders.md"] },
  },
  {
    name: "planning_with_files", description: "Plan long tasks in files and keep them up to date", category: "productivity",
    body: `# Planning with files

For a task that takes more than a few steps, keep three files in the working folder and update them as you go:

| File | What goes in it |
|---|---|
| \`plan.md\` | The goal, the steps and which one you're on |
| \`findings.md\` | What you learned, with sources |
| \`progress.md\` | What you did, in order |

Start from \`templates/plan.md\`. Read the files again before each step.
`,
    files: { templates: ["templates/plan.md"] },
  },
  {
    name: "todoist", description: "Add, find and complete Todoist tasks", category: "productivity",
    body: `# Todoist

Use the \`td\` CLI. It reads the API token from \`TODOIST_API_TOKEN\`.

\`\`\`sh
td add "Buy milk" --due today --project Groceries
td list --filter "today | overdue"
td done <task-id>
\`\`\`

Never delete tasks; complete them. When the user names no project, use the Inbox.
`,
  },
];

// dudan sends $skill tags as instructions naming the skills; real Hermes then loads each with skill_view.
function taggedSkills(instructions) {
  const list = /\$ sign: ([^\n]+?)\. Load each/.exec(instructions ?? "")?.[1];
  return list ? list.split(",").map((s) => s.trim()).filter(Boolean) : [];
}

// The morning fixture uses plain text. A stale UI id or the wrong source must fail the turn.
function acceptQuote(target, quote) {
  if (!quote) return true;
  const source = sessions.get(quote.session_id);
  const row = source?.messages.find((m) => String(m.id) === quote.message_id);
  const text = textOf(row?.content);
  if (!row || typeof quote.excerpt !== "string" || !quote.excerpt.trim() ||
      (quote.whole ? text !== quote.excerpt : !text.includes(quote.excerpt))) return false;
  if (source !== target) {
    if (target.messages.length) return false;
    target.fromReply = true;
    (row.links ??= new Set()).add(target.meta.id);
  }
  return true;
}

/** Booper links to a chat without a name by its first message. */
const nameOf = ({ meta, messages }) => meta.title || textOf(messages.find((m) => m.role === "user")?.content ?? "").slice(0, 120) || meta.id;

function transcriptRow({ links, quote, ...row }) {
  if (quote && sessions.has(quote.session_id)) row.quote = quote;
  if (links) {
    row.linked_chats = [...links].filter((id) => sessions.has(id)).map((id) => ({ session_id: id, title: nameOf(sessions.get(id)) }));
  }
  return row;
}

// Never pass a request containing values to the scripted agent, event log or replay cache.
function syntheticSecretNames(body) {
  const secrets = body?.secrets;
  if (!Array.isArray(secrets) || secrets.length < 1 || secrets.length > 4) return null;
  delete body.secrets;
  if (typeof body.input !== "string") return null;
  const names = new Set();
  for (const secret of secrets) {
    if (!secret || Object.keys(secret).length !== 2 || typeof secret.name !== "string" ||
        !/^[A-Z][A-Z0-9_]{0,47}$/.test(secret.name) || names.has(secret.name) || secret.value !== TEST_VALUE) return null;
    names.add(secret.name);
  }
  return [...names];
}

function validPublicTurn(body) {
  return body && body.secrets === undefined && (!SECRETS || !JSON.stringify(body).includes(TEST_VALUE));
}

async function secretReceipt(session, input, quote, names, emit) {
  const output = (LANG === "en" ? "Test attachment received: " : "Testbijlage ontvangen: ") + names.join(", ");
  session.messages.push({ id: rowId(), role: "user", content: input, timestamp: now(), quote });
  await streamText(output, emit);
  session.messages.push({ id: rowId(), role: "assistant", content: output, timestamp: now() });
  touch(session);
  return { status: "completed", output };
}

// Runs the scripted agent turn, calling emit(name, payload) for every event.
async function agentTurn(session, input, emit, control, instructions, quote) {
  const question = textOf(input);
  const hasImage = Array.isArray(input) && input.some((p) => p.type === "image_url");
  if (instructions) {
    // The OpenUI prompt is long and never changes; log only whether it came, and the turn's context.
    const [first, context] = String(instructions).split("## This turn\n\n");
    console.log(`  instructions${first.includes("openui-lang") ? " (with the OpenUI prompt)" : ""}:`, (context ?? first).trim());
  }
  const t0 = now();
  session.messages.push({ id: rowId(), role: "user", content: input, timestamp: t0, quote });
  if (quote) {
    const output = LANG === "en" ? "I’ll check the details and report back here." : "Ik kijk het na en kom er hier op terug.";
    await streamText(output, emit);
    session.messages.push({ id: rowId(), role: "assistant", content: output, timestamp: now() });
    touch(session);
    return { status: "completed", output };
  }
  if (/achtergrondwerk hierboven|background results above/i.test(question)) return reviewTurn(session, emit, t0);
  if (/op de achtergrond|in the background/i.test(question)) return backgroundTurn(session, emit, t0);
  // A request to delete something looks around the folder first, then asks for approval.
  const cleanup = /verwijder|delete|\brm\s/i.test(question);
  emit("reasoning.available", { text: cleanup ? TURN_TEXT.cleanupThinking : TURN_TEXT.thinking });
  await sleep(500);
  if (control.stopped) return { status: "cancelled" };

  for (const skill of taggedSkills(instructions)) {
    emit("tool.started", { tool: "skill_view", preview: `skill_view: ${skill}` });
    await sleep(400);
    emit("tool.completed", { tool: "skill_view", duration: 0.4, error: false, preview: `Loaded ${skill}` });
  }

  if (cleanup) {
    emit("tool.started", { tool: "terminal", preview: "du -sh ~/tmp/old-exports" });
    await sleep(900);
    emit("tool.completed", { tool: "terminal", duration: 0.9, error: false, preview: "2.1G" });
    if (control.stopped) return { status: "cancelled" };
    emit("message.interim", { text: TURN_TEXT.cleanupInterim, already_streamed: false });
  } else {
    emit("tool.started", { tool: "web_search", preview: `web_search: "${question.slice(0, 40)}"` });
    await sleep(1200);
    emit("tool.completed", { tool: "web_search", duration: 1.2, error: false, preview: "3 results" });
    if (control.stopped) return { status: "cancelled" };

    emit("message.interim", { text: TURN_TEXT.interim, already_streamed: false });
    emit("tool.started", { tool: "read_file", preview: "notes.md" });
    await sleep(700);
    emit("tool.completed", { tool: "read_file", duration: 0.7, error: false, preview: "42 lines" });
  }

  if (cleanup) {
    const approval = { command: "rm -rf ~/tmp/old-exports", description: "Dangerous command: recursive delete", choices: ["once", "session", "always", "deny"] };
    control.approval = approval;
    emit("approval.request", approval);
    while (!control.decision && !control.stopped) await sleep(200);
    emit("approval.responded", { choice: control.decision });
    control.approval = null;
    if (control.decision === "deny") {
      const out = TURN_TEXT.denied;
      for (const ch of out.match(/.{1,6}/g)) { emit("message.delta", { delta: ch }); await sleep(30); }
      finish(session, out, t0);
      return { status: "completed", output: out };
    }
    emit("tool.started", { tool: "terminal", preview: approval.command });
    await sleep(600);
    emit("tool.completed", { tool: "terminal", duration: 0.6, error: false, preview: "exit 0" });
  }

  const out = (hasImage ? TURN_TEXT.image : "") +
    (fileReply(question, LANG) ?? openUiReply(question, instructions, LANG) ?? (cleanup ? TURN_TEXT.cleanedUp : answer(question)));
  for (const piece of out.match(/[\s\S]{1,8}/g)) {
    if (control.stopped) return { status: "cancelled", output: "" };
    emit("message.delta", { delta: piece });
    await sleep(25);
  }
  finish(session, out, t0);
  return { status: "completed", output: out };
}

async function streamText(out, emit) {
  for (const piece of out.match(/[\s\S]{1,8}/g)) {
    emit("message.delta", { delta: piece });
    await sleep(25);
  }
}

// delegate_task with background=true: the tool returns at once and the run ends; the worker's
// result is saved to the transcript later as a user row, the way gateway/wake.py does it.
async function backgroundTurn(session, emit, t0) {
  const delegationId = `deleg_${randomBytes(4).toString("hex")}`;
  const goal = TURN_TEXT.workerGoal;
  emit("tool.started", { tool: "delegate_task", preview: goal });
  await sleep(400);
  emit("tool.completed", { tool: "delegate_task", duration: 0.4, error: false, preview: "dispatched" });
  const out = TURN_TEXT.dispatched;
  await streamText(out, emit);
  const payload = { status: "dispatched", mode: "background", count: 1, delegation_id: delegationId, goals: [goal], note: "Results are delivered only after you END YOUR TURN." };
  session.messages.push(
    { id: rowId(), role: "assistant", content: "", tool_calls: [{ id: "d1", function: { name: "delegate_task", arguments: JSON.stringify({ goal, background: true }) } }], timestamp: t0 + 1 },
    { id: rowId(), role: "tool", tool_call_id: "d1", content: JSON.stringify(payload), timestamp: t0 + 1 },
    { id: rowId(), role: "assistant", content: out, timestamp: now() },
  );
  touch(session);
  setTimeout(() => {
    if (!sessions.has(session.meta.id)) return;
    const content = [
      `[ASYNC DELEGATION COMPLETE — ${delegationId}]`,
      "A background subagent you dispatched earlier has finished. You may have moved on since dispatching it; the full task source is below so you can act on the result or re-dispatch if things have changed.",
      "",
      `Original goal: ${goal}`,
      "Role: leaf   Model: mock",
      `Status: completed   API calls: 6   Duration: ${Math.round(BACKGROUND_MS / 1000)}s`,
      "--- RESULT ---",
      TURN_TEXT.workerResult,
    ].join("\n");
    session.messages.push({ id: rowId(), role: "user", content, display_kind: "async_delegation_complete", timestamp: now() });
    touch(session);
    console.log(`  background result for ${session.meta.id} (${delegationId})`);
  }, BACKGROUND_MS);
  return { status: "completed", output: out };
}

async function reviewTurn(session, emit, t0) {
  const out = TURN_TEXT.reviewed;
  await streamText(out, emit);
  session.messages.push({ id: rowId(), role: "assistant", content: out, timestamp: now() });
  touch(session);
  return { status: "completed", output: out };
}

/** Hermes names a chat after its first question. Booper leaves one that starts with a reply unnamed. */
function fillTitle({ meta, messages, fromReply }) {
  if (!fromReply) meta.title ||= textOf(messages.find((m) => m.role === "user")?.content ?? "").slice(0, 40);
}

function touch(session) {
  session.meta.last_active = now();
  session.meta.message_count = session.messages.length;
  fillTitle(session);
}

function finish(session, out, t0) {
  const t = now();
  session.messages.push(
    { id: rowId(), role: "assistant", content: "", tool_calls: [{ id: "x1", function: { name: "web_search", arguments: "{\"query\":\"mock\"}" } }], timestamp: t0 + 1 },
    { id: rowId(), role: "tool", tool_call_id: "x1", content: "3 results", timestamp: t0 + 2 },
    { id: rowId(), role: "assistant", content: out, timestamp: t },
  );
  session.meta.last_active = t;
  session.meta.message_count = session.messages.length;
  fillTitle(session);
}

function sse(res, headers = {}) {
  res.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-cache", ...headers });
  const keepalive = setInterval(() => res.write(": keepalive\n\n"), 10000);
  res.on("close", () => clearInterval(keepalive));
  return keepalive;
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, "http://x");
  const path = url.pathname.replace(/\/+$/, "");
  const parts = path.split("/").filter(Boolean);
  console.log(req.method, path);

  if (path === "/health" || path === "/v1/health") return send(res, 200, { status: "ok", platform: "hermes-agent", version: "mock" });
  if (!authorized(req)) return send(res, 401, { error: { message: "Invalid API key", code: "invalid_api_key" } });

  if (path === "/v1/capabilities") {
    const endpoints = {
      run_approval: { method: "POST", path: "/v1/runs/{run_id}/approval" },
      run_stop: { method: "POST", path: "/v1/runs/{run_id}/stop" },
      skills: { method: "GET", path: "/v1/skills" },
      ...(SKILL_DETAIL ? { skill: { method: "GET", path: "/v1/skills/{name}" } } : {}),
      sessions: { method: "GET", path: "/api/sessions" },
      session_create: { method: "POST", path: "/api/sessions" },
      session: { method: "GET", path: "/api/sessions/{session_id}" },
      ...jobEndpoints(),
    };
    const features = { run_submission: true, ...desktopFeature() };
    if (SECRETS) features.secret_attachments = { version: 1 };
    if (MORNING) {
      features.main_chat = { version: 1, ...MAIN };
      features.message_references = { version: 1 };
    }
    return send(res, 200, { object: "hermes.api_server.capabilities", platform: "hermes-agent", model: "hermes-agent", features, endpoints });
  }
  if (path === "/api/model/options") {
    return send(res, 200, {
      current_provider: "openai-codex",
      current_model: "gpt-6-astra",
      providers: [
        {
          slug: "openai-codex", name: "ChatGPT or Codex Subscription", authenticated: true, models: ["gpt-6-astra", "gpt-6.1-sol", "gpt-6-luna"],
          // Real Hermes reports per model whether it takes a thinking level and fast mode (priority processing).
          capabilities: {
            "gpt-6-astra": { fast: true, reasoning: true },
            "gpt-6.1-sol": { fast: true, reasoning: true },
            "gpt-6-luna": { fast: true, reasoning: true },
          },
        },
        {
          slug: "anthropic", name: "Anthropic", authenticated: true, models: ["claude-opus-5-5", "claude-sonnet-5-5"],
          capabilities: {
            "claude-opus-5-5": { fast: false, reasoning: true },
            "claude-sonnet-5-5": { fast: false, reasoning: true },
          },
        },
        {
          slug: "openrouter", name: "OpenRouter", authenticated: true, models: ["z-ai/glm-5.3-flash", "meta/muse-spark-1.3", "qwen/qwen3.8-max"],
          capabilities: {
            "z-ai/glm-5.3-flash": { fast: false, reasoning: true },
            "meta/muse-spark-1.3": { fast: false, reasoning: true },
            "qwen/qwen3.8-max": { fast: false, reasoning: true },
          },
        },
      ],
    });
  }
  if (path === "/v1/skills") {
    // Stock Hermes passes _find_all_skills() an argument it doesn't take; see docs/setup.md.
    if (SKILLS_500) return send(res, 500, { error: { message: "Failed to enumerate skills", type: "server_error" } });
    return send(res, 200, { object: "list", data: SKILLS.map(({ name, description, category }) => ({ name, description, category })) });
  }
  if (parts[0] === "v1" && parts[1] === "skills" && parts[2]) {
    // aiohttp's own answer for a route that doesn't exist.
    if (!SKILL_DETAIL) {
      res.writeHead(404, { "Content-Type": "text/plain" });
      return res.end("404: Not Found");
    }
    const name = decodeURIComponent(parts[2]);
    const skill = SKILLS.find((s) => s.name === name);
    if (!skill) return send(res, 404, { error: { message: `Skill '${name}' not found.`, type: "not_found_error", code: "skill_not_found" } });
    const content = `---\nname: ${skill.name}\ndescription: ${skill.description}\n---\n\n${skill.body}`;
    return send(res, 200, {
      object: "skill", name: skill.name, description: skill.description, category: skill.category,
      path: `${skill.category}/${skill.name}/SKILL.md`, content, body: skill.body, linked_files: skill.files ?? {},
    });
  }
  if (await handleJobs(req, res, parts, url, send, readBody)) return;

  if (path === "/api/sessions" && req.method === "GET") {
    // Clark marks a task's own chat with its job id; stock Hermes sends no job_id.
    const list = [...sessions.values()].map((s) => ({
      ...s.meta,
      ...(CLARK ? { job_id: s.meta.job_id ?? null } : {}),
      preview: textOf(s.messages.find((m) => m.role === "user")?.content ?? "").slice(0, 60),
    }));
    list.sort((a, b) => b.last_active - a.last_active);
    return send(res, 200, { object: "list", data: list, limit: 100, offset: 0, has_more: false });
  }
  if (path === "/api/sessions" && req.method === "POST") {
    const body = await readBody(req);
    const id = body?.id ?? `api_${Date.now()}`;
    if (sessions.has(id)) return send(res, 409, { error: { message: `Session already exists: ${id}`, code: "session_exists" } });
    const t = now();
    sessions.set(id, { meta: { id, source: "api_server", title: body?.title ?? null, started_at: t, last_active: t, pinned: false, message_count: 0 }, messages: [] });
    return send(res, 201, { object: "hermes.session", session: sessions.get(id).meta });
  }
  if (await handleDesktop(req, res, parts, send, readBody)) return;
  if (parts[0] === "api" && parts[1] === "sessions" && parts[2]) {
    const s = sessions.get(decodeURIComponent(parts[2]));
    if (!s) return send(res, 404, { error: { message: `Session not found: ${parts[2]}`, code: "session_not_found" } });
    if (s.meta.main_chat && parts.length === 3 && ["PATCH", "DELETE"].includes(req.method)) {
      return send(res, 409, { error: { message: "The main chat is managed by the server." } });
    }
    if (parts.length === 3 && req.method === "PATCH") {
      const body = await readBody(req);
      if ("title" in body) s.meta.title = body.title;
      if ("pinned" in body) s.meta.pinned = body.pinned;
      return send(res, 200, { object: "hermes.session", session: s.meta });
    }
    if (parts.length === 3 && req.method === "DELETE") {
      sessions.delete(s.meta.id);
      return send(res, 200, { object: "hermes.session.deleted", id: s.meta.id, deleted: true });
    }
    if (parts[3] === "attachments" && req.method === "GET") {
      const file = resultFiles.get(`${s.meta.id}/${parts[4]}/${parts[5]}`);
      if (!file) return send(res, 404, { error: { message: "Attachment not found", code: "attachment_not_found" } });
      res.writeHead(200, { "Content-Type": file.mime, "Content-Length": file.bytes.length });
      return res.end(file.bytes);
    }
    if (parts[3] === "messages") {
      // Hermes' default page is the latest 500 rows. order=latest pages back from the newest row,
      // order=oldest forward from the first; both return rows oldest first.
      const explicit = url.searchParams.get("limit");
      const limit = Math.min(Number(explicit ?? 500), 500);
      const offset = Number(url.searchParams.get("offset") ?? 0);
      const order = url.searchParams.get("order") ?? (explicit === null ? "latest" : "oldest");
      const end = Math.max(s.messages.length - offset, 0);
      let data = order === "latest" ? s.messages.slice(Math.max(end - limit, 0), end) : s.messages.slice(offset, offset + limit);
      if ((MORNING || SECRETS) && url.searchParams.has("around")) {
        const index = s.messages.findIndex((m) => String(m.id) === url.searchParams.get("around"));
        if (index < 0) return send(res, 404, { error: { message: "Message unavailable" } });
        const start = Math.max(0, index - Math.floor(limit / 2));
        data = s.messages.slice(start, start + limit);
      }
      if (MORNING || SECRETS) data = data.map(transcriptRow);
      return send(res, 200, { object: "list", session_id: s.meta.id, data, pagination: { limit, offset, order, returned: data.length } });
    }
    if (parts[3] === "chat" && parts[4] === "stream") {
      const body = await readBody(req);
      if (!validPublicTurn(body)) return send(res, 400, { error: { message: "Invalid request" } });
      // Like Clark, a repeated key streams the turn it admitted. Stock Hermes would start another.
      const key = req.headers["idempotency-key"];
      const admitted = key && streamKeys.get(key);
      if (admitted) {
        const keepalive = sse(res, { "X-Hermes-Session-Id": s.meta.id });
        const event = (name, payload) => res.write(`event: ${name}\ndata: ${JSON.stringify({ session_id: s.meta.id, run_id: admitted, ...payload })}\n\n`);
        event("run.started", { replayed: true });
        while (runs.get(admitted).status === "running") await sleep(100);
        event("assistant.completed", { content: runs.get(admitted).output ?? "" });
        event(`run.${runs.get(admitted).status}`, { messages: [] });
        clearInterval(keepalive);
        return res.end();
      }
      const quote = MORNING ? body.quote : undefined;
      if (!acceptQuote(s, quote)) return send(res, 400, { error: { message: "Invalid message reference" } });
      const runId = `run_${randomUUID().replace(/-/g, "")}`;
      if (key) streamKeys.set(key, runId);
      const control = { stopped: false };
      runs.set(runId, { status: "running", control });
      console.log("  chat stream", s.meta.id, "model:", body.provider ?? "-", body.model ?? "(server default)", JSON.stringify(body.model_options ?? {}));
      const keepalive = sse(res, { "X-Hermes-Session-Id": s.meta.id });
      let seq = 0;
      const emit = (name, payload) => {
        const map = { "message.delta": "assistant.delta", "message.interim": "assistant.commentary", "reasoning.available": "tool.progress" };
        const out = { session_id: s.meta.id, run_id: runId, seq: ++seq, ts: now(), ...payload };
        if (name === "reasoning.available") { out.tool_name = "_thinking"; out.delta = payload.text; }
        if (name.startsWith("tool.") && payload.tool) out.tool_name = payload.tool;
        res.write(`event: ${map[name] ?? name}\ndata: ${JSON.stringify(out)}\n\n`);
      };
      emit("run.started", { user_message: { role: "user", content: body.message } });
      const result = await agentTurn(s, body.message, emit, control, body.system_message ?? body.instructions, quote);
      emit("assistant.completed", { content: result.output ?? "" });
      emit(`run.${result.status}`, { messages: [] });
      emit("done", {});
      Object.assign(runs.get(runId), { status: result.status, output: result.output ?? null });
      clearInterval(keepalive);
      return res.end();
    }
  }

  const secretRun = SECRETS && path === "/v1/secret-runs";
  if ((path === "/v1/runs" || secretRun) && req.method === "POST") {
    const body = await readBody(req);
    const key = req.headers["idempotency-key"];
    const names = secretRun ? syntheticSecretNames(body) : null;
    if (secretRun && (!key?.trim() || !names)) {
      return send(res, 400, { error: { message: "Expected the synthetic test attachment and an idempotency key." } });
    }
    if (!validPublicTurn(body)) return send(res, 400, { error: { message: "Invalid request" } });
    const digest = secretRun && createHash("sha256").update(JSON.stringify([body, names])).digest("hex");
    const prior = secretRun && secretKeys.get(key);
    if (prior) {
      if (digest !== prior.digest) return send(res, 409, { error: { message: "Request changed" } });
      return send(res, 202, { run_id: prior.id, session_id: body.session_id, status: runs.get(prior.id).status, replayed: true });
    }
    if (process.env.MOCK_FAIL_FOLLOWUP === "1" && key?.startsWith("followup-") && !followUpAttempts.has(key)) {
      followUpAttempts.add(key);
      return send(res, 503, { error: { message: "Synthetic admission failure" } });
    }
    const s = sessions.get(body.session_id);
    if (!s) return send(res, 404, { error: { message: "Session not found" } });
    const quote = MORNING || secretRun ? body.quote : undefined;
    if (!acceptQuote(s, quote)) return send(res, 400, { error: { message: "Invalid message reference" } });
    if (!secretRun) console.log("  run", body.session_id, "model:", body.provider ?? "-", body.model ?? "(server default)", JSON.stringify(body.model_options ?? {}));
    const runId = `run_${randomUUID().replace(/-/g, "")}`;
    if (secretRun) secretKeys.set(key, { id: runId, digest });
    const run = { status: "running", output: null, error: null, events: [], listeners: new Set(), control: { stopped: false } };
    runs.set(runId, run);
    const emit = (name, payload) => {
      const event = { event: name, run_id: runId, timestamp: now(), ...payload };
      run.events.push(event);
      for (const l of run.listeners) l(event);
    };
    (async () => {
      await sleep(Number(process.env.MOCK_RUN_DELAY_MS ?? 300));
      const result = secretRun
        ? await secretReceipt(s, body.input, quote, names, emit)
        : await agentTurn(s, body.input, emit, run.control, body.instructions, quote);
      run.status = result.status;
      run.output = result.output ?? null;
      emit(`run.${result.status}`, { output: result.output ?? "" });
      for (const l of run.listeners) l(null);
    })();
    return send(res, 202, { run_id: runId, status: secretRun ? "queued" : "started", ...(secretRun ? { session_id: body.session_id, replayed: false } : {}) });
  }
  if (parts[0] === "v1" && parts[1] === "runs" && parts[2]) {
    const run = runs.get(parts[2]);
    if (!run) return send(res, 404, { error: { message: `Run not found: ${parts[2]}`, code: "run_not_found" } });
    if (parts[3] === "events") {
      const keepalive = sse(res);
      const write = (event) => {
        if (event === null) { res.write(": stream closed\n\n"); clearInterval(keepalive); res.end(); return; }
        res.write(`data: ${JSON.stringify(event)}\n\n`);
      };
      run.events.forEach(write);
      if (["completed", "failed", "cancelled"].includes(run.status)) return write(null);
      run.listeners.add(write);
      res.on("close", () => run.listeners.delete(write));
      return;
    }
    if (parts[3] === "steer" && req.method === "POST") {
      const key = req.headers["idempotency-key"];
      const body = await readBody(req);
      if (!validPublicTurn(body)) return send(res, 400, { error: { message: "Invalid request" } });
      const { input } = body;
      run.steers ??= new Map();
      if (run.steers.has(key)) return send(res, 200, { ...run.steers.get(key), replayed: true });
      if (run.status !== "running" || input.startsWith("Wait ")) {
        return send(res, 409, { error: { code: "run_not_accepting_steer", message: "Turn closed" } });
      }
      const receipt = { object: "hermes.run.steer", run_id: parts[2], accepted: true, input_id: randomUUID() };
      run.steers.set(key, receipt);
      return send(res, 200, receipt);
    }
    if (parts[3] === "stop") {
      run.control.stopped = true;
      return send(res, 200, { run_id: parts[2], status: "stopping" });
    }
    if (parts[3] === "approval") {
      const body = await readBody(req);
      run.control.decision = body.choice;
      return send(res, 200, { run_id: parts[2], resolved: 1 });
    }
    return send(res, 200, { object: "hermes.run", run_id: parts[2], status: run.status, output: run.output, approval: run.control.approval ?? undefined });
  }

  send(res, 404, { error: { message: `No route ${req.method} ${path}` } });
});

// MOCK_PAGE=<address the app reaches this server at> adds a chat with returned files, one a page that tries to get out:
// any GET /leak/... in this log means that a preview isn't closed.
if (process.env.MOCK_PAGE) {
  const at = `${process.env.MOCK_PAGE}/leak`;
  const page = `<!doctype html><html><head><title>Trip</title><meta http-equiv="refresh" content="1;url=${at}/refresh"><link rel="stylesheet" href="${at}/style.css">
<style>body{font:18px sans-serif;margin:0;background:#f5f6fa;color:#14161b}header{background:#3557e0;color:#fff;padding:48px 24px}li{margin:12px 0}@font-face{font-family:x;src:url(${at}/font)}p{font-family:x,sans-serif}</style></head>
<body><header><h1>Haarlem</h1><p>Two days by the river</p></header><ul><li>Market at 09:30</li><li>Dune walk, 8 km</li></ul><p id="state">Scripts are off</p>
<img src="${at}/picture.png" alt=""><iframe src="${at}/frame"></iframe><iframe src="file:///proc/self/cmdline"></iframe><object data="${at}/object"></object><video src="${at}/video" autoplay></video>
<a href="${at}/link">A link</a><form action="${at}/form" method="post"><button>A button</button></form>
<script>document.getElementById("state").textContent = "SCRIPT RAN"; new Image().src = "${at}/script"; fetch("${at}/fetch")</script></body></html>`;
  const id = "seed-page";
  const input = "page-1";
  const files = [["trip.html", "text/html", page], ["packing.md", "text/markdown", "# Packing\n\n- Rain jackets\n- Tickets\n"]];
  const attachments = files.map(([name, mime, text], index) => {
    const bytes = Buffer.from(text, "utf8");
    resultFiles.set(`${id}/${input}/${index}`, { bytes, mime });
    return { version: 1, session_id: id, input_id: input, index, name, mime_type: mime, size: bytes.length, sha256: createHash("sha256").update(bytes).digest("hex") };
  });
  const t = now() - 60;
  sessions.set(id, { meta: { id, source: "api_server", title: "A page for the trip", started_at: t, last_active: t, pinned: false, message_count: 2 },
    messages: [{ id: rowId(), role: "user", content: "Make a page for the trip", timestamp: t }, { id: rowId(), role: "assistant", content: "Here is the page.", attachments, timestamp: t }] });
}

server.listen(PORT, HOST, () => console.log("mock hermes on", HOST, PORT));

// Upload service ---------------------------------------------------------------------------------
// Stand-in for tools/hermes-upload/dudan_upload.py with the same endpoints, status codes and error
// codes. It skips fsync, the free-space check and pruning.

const UPLOAD_DIR = join(tmpdir(), "dudan-mock-uploads");
const UPLOAD_MAX_BYTES = 250 * 1024 * 1024;
const UPLOAD_CHUNK_BYTES = 8 * 1024 * 1024;
const UPLOAD_MAX_CHUNK = 16 * 1024 * 1024;
const uploads = new Map(); // id -> { id, name, safe_name, mime, size, offset, complete, expected, sha256, path, part, busy }

const uploadError = (res, status, code, message, extra = {}, headers = {}) =>
  send(res, status, { error: { message, code }, ...extra }, headers);
const notAllowed = (res, methods) =>
  uploadError(res, 405, "method_not_allowed", `Use ${methods.join(" or ")} here.`, {}, { Allow: methods.join(", ") });
const megabytes = (n) => `${+(n / 1048576).toPrecision(4)} MB`;

// Same rules as safe_name() in dudan_upload.py.
function safeName(name) {
  let base = name.split(/[\\/]/).pop();
  base = base.replace(/\s+/gu, " ").replace(/[\p{Cc}\p{Cf}\p{Cs}<>:"/\\|?*]/gu, "").replace(/ {2,}/g, " ");
  base = base.replace(/^[\s.]+|[\s.]+$/gu, "");
  const dot = base.lastIndexOf(".");
  let ext = dot > 0 ? base.slice(dot) : "";
  if (ext.length > 16) ext = "";
  const stem = [...(ext ? base.slice(0, -ext.length) : base)].slice(0, 120 - ext.length);
  while (stem.length && Buffer.byteLength(stem.join("") + ext) > 200) stem.pop();
  const clean = stem.join("").replace(/[ .]+$/, "");
  return clean ? clean + ext : "file";
}

const sha256File = (file) => new Promise((resolve, reject) => {
  const hash = createHash("sha256");
  createReadStream(file).on("data", (d) => hash.update(d)).on("error", reject).on("end", () => resolve(hash.digest("hex")));
});

const completion = (u) => ({
  offset: u.size, complete: true, path: u.path, name: u.name, safe_name: u.safe_name, mime: u.mime, size: u.size, sha256: u.sha256,
});

const describeUpload = (u) => ({
  id: u.id, name: u.name, mime: u.mime, size: u.size, offset: u.offset, complete: u.complete,
  ...(u.complete ? { path: u.path, sha256: u.sha256 } : {}),
});

async function createUpload(req, res) {
  if (req.headers["content-length"] === undefined) return uploadError(res, 411, "length_required", "Content-Length is required.");
  if (Number(req.headers["content-length"]) > 64 * 1024) return uploadError(res, 413, "request_too_large", "The request body is over 64 KiB.");
  const body = await readBody(req);
  if (!body || typeof body !== "object" || Array.isArray(body)) return uploadError(res, 400, "invalid_request", "The body must be a JSON object.");
  const { name, size, mime, sha256 } = body;
  if (typeof name !== "string" || !name.trim()) return uploadError(res, 400, "invalid_request", "name must be a non-empty string.");
  if (!Number.isInteger(size) || size <= 0) return uploadError(res, 400, "invalid_request", "size must be a positive whole number of bytes.");
  if (size > UPLOAD_MAX_BYTES) return uploadError(res, 413, "too_large", `The file is ${megabytes(size)}; the limit is ${megabytes(UPLOAD_MAX_BYTES)}.`);
  if (mime != null && (typeof mime !== "string" || mime.length > 255)) return uploadError(res, 400, "invalid_request", "mime must be a string of at most 255 characters.");
  if (sha256 != null && (typeof sha256 !== "string" || !/^[0-9a-f]{64}$/i.test(sha256))) return uploadError(res, 400, "invalid_request", "sha256 must be 64 hexadecimal characters.");
  const id = randomBytes(16).toString("hex");
  const u = {
    id, name, safe_name: safeName(name), mime: mime?.trim() || "application/octet-stream", size, offset: 0, complete: false,
    expected: sha256?.toLowerCase() ?? null, sha256: null, path: null, part: join(UPLOAD_DIR, ".partial", `${id}.part`), busy: false,
  };
  await writeFile(u.part, "");
  uploads.set(id, u);
  console.log(`  upload ${id} created: ${JSON.stringify(name)}, ${size} bytes`);
  return send(res, 201, { id, offset: 0, size, chunk_bytes: UPLOAD_CHUNK_BYTES });
}

async function putChunk(req, res, u, url) {
  const offsetParam = url.searchParams.getAll("offset");
  if (offsetParam.length !== 1 || !/^\d+$/.test(offsetParam[0])) return uploadError(res, 400, "invalid_request", "Pass the chunk's position as ?offset=<bytes>.");
  const rawLength = req.headers["content-length"];
  if (rawLength === undefined) return uploadError(res, 411, "length_required", "Content-Length is required.");
  const length = Number(rawLength);
  if (length > UPLOAD_MAX_CHUNK) return uploadError(res, 413, "chunk_too_large", `A chunk can be at most ${UPLOAD_MAX_CHUNK} bytes; this one is ${length}.`, {}, { Connection: "close" });
  const offset = Number(offsetParam[0]);
  if (offset !== u.offset) return uploadError(res, 409, "offset_mismatch", `The upload is at offset ${u.offset}, not ${offset}.`, { offset: u.offset });
  if (offset + length > u.size) return uploadError(res, 400, "invalid_request", `The chunk runs past the end of the file (${u.size} bytes).`);
  if (u.busy) return uploadError(res, 409, "upload_busy", "Another request is still sending a chunk for this upload. Try again in a few seconds.", { offset: u.offset });
  // An empty PUT at the end of a finished upload repeats the final answer, for a client that lost it.
  if (u.complete) return send(res, 200, completion(u));

  u.busy = true;
  let received = 0;
  try {
    const fh = await open(u.part, "r+");
    try {
      await fh.truncate(u.offset); // bytes past the committed offset come from an interrupted chunk
      try {
        for await (const chunk of req) {
          await fh.write(chunk, 0, chunk.length, u.offset + received);
          received += chunk.length;
        }
      } catch {
        // the client went away; handled below
      }
      if (received !== length) {
        await fh.truncate(u.offset);
        console.log(`  upload ${u.id}: connection lost after ${received} of ${length} bytes; rolled back to offset ${u.offset}`);
        return;
      }
    } finally {
      await fh.close();
    }
    u.offset += length;
    if (u.offset < u.size) return send(res, 200, { offset: u.offset, complete: false });

    const digest = await sha256File(u.part);
    if (u.expected && digest !== u.expected) {
      await rm(u.part, { force: true });
      uploads.delete(u.id);
      return uploadError(res, 422, "checksum_mismatch", `The received file has SHA-256 ${digest}, not ${u.expected}. The upload was removed; send the file again.`);
    }
    const final = join(UPLOAD_DIR, `${u.id.slice(0, 12)}_${u.safe_name}`);
    await rename(u.part, final);
    Object.assign(u, { complete: true, sha256: digest, path: final });
    console.log(`  upload ${u.id} complete: ${final}`);
    return send(res, 200, completion(u));
  } finally {
    u.busy = false;
  }
}

const uploadServer = http.createServer(async (req, res) => {
  const url = new URL(req.url, "http://x");
  const route = url.pathname.replace(/\/+$/, "");
  console.log("upload", req.method, route + url.search);

  if (req.headers.origin !== undefined) return uploadError(res, 403, "browser_refused", "Browsers can't use this service.");
  if (!authorized(req)) return uploadError(res, 401, "unauthorized", "Missing or wrong API key.");

  if (route === "/health") {
    if (req.method !== "GET") return notAllowed(res, ["GET"]);
    return send(res, 200, { ok: true, version: 1, max_bytes: UPLOAD_MAX_BYTES, chunk_bytes: UPLOAD_CHUNK_BYTES });
  }
  if (route === "/uploads") {
    if (req.method !== "POST") return notAllowed(res, ["POST"]);
    return createUpload(req, res);
  }
  const match = route.match(/^\/uploads\/([^/]+)$/);
  if (!match || !/^[0-9a-f]{32}$/.test(match[1])) return uploadError(res, 404, "not_found", match ? "No such upload." : "No such endpoint.");
  if (!["GET", "PUT", "DELETE"].includes(req.method)) return notAllowed(res, ["GET", "PUT", "DELETE"]);
  const u = uploads.get(match[1]);
  if (!u) return uploadError(res, 404, "not_found", "No such upload.");

  if (req.method === "GET") return send(res, 200, describeUpload(u));
  if (req.method === "PUT") return putChunk(req, res, u, url);
  if (u.busy) return uploadError(res, 409, "upload_busy", "A chunk for this upload is still being written. Try again shortly.", { offset: u.offset });
  uploads.delete(u.id);
  await rm(u.complete ? u.path : u.part, { force: true });
  console.log(`  upload ${u.id} deleted`);
  res.writeHead(204);
  res.end();
});

mkdirSync(join(UPLOAD_DIR, ".partial"), { recursive: true });
uploadServer.listen(UPLOAD_PORT, HOST, () => console.log(`mock upload service on http://${HOST}:${UPLOAD_PORT}, files in ${UPLOAD_DIR}`));
