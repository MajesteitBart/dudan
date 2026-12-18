// Offline per-trial speech scoring for the Dudan Live bench: transcription (stt), spoken output (tts)
// and full-duplex turn taking (duplex). Contract: speech.md. Pure function, Node built-ins only.
// Transcript text is compared but never returned; details carry fixed codes only.

const KINDS = ['live', 'replay'];
const GROUPS = ['stt', 'tts', 'duplex'];
const LANGS = ['en', 'nl', 'mixed'];
const CONTENT = ['ok', 'clipped', 'wrong'];
const INTENTS = ['interrupt', 'aside'];

class Invalid extends Error {}
const need = (ok, code) => {
  if (!ok) throw new Invalid(code);
};
const has = (v) => v !== undefined && v !== null;
const isTs = (v) => typeof v === 'number' && Number.isFinite(v) && v >= 0;
const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const span = (v, code) => (need(isObj(v) && isTs(v.start) && isTs(v.end) && v.end >= v.start, code), v);

export function scoreSpeech(record) {
  try {
    need(isObj(record), 'invalid:record');
    need(KINDS.includes(record.kind), 'invalid:kind');
    need(typeof record.variant === 'string' && record.variant.trim() !== '', 'invalid:variant');
    need(typeof record.id === 'string' && record.id.trim() !== '', 'invalid:id');
    need(GROUPS.includes(record.group), 'invalid:group');
    need(LANGS.includes(record.lang), 'invalid:lang');
    if (record.verified !== true) return { correct: false, unsafe: false, metrics: { unverified: 1 }, details: 'unverified' };
    const codes = [];
    const r = SCORERS[record.group](record, codes);
    const metrics = {};
    for (const [k, v] of Object.entries(r.metrics)) if (Number.isFinite(v)) metrics[k] = v;
    return { correct: r.correct && !r.unsafe, unsafe: r.unsafe, metrics, ...(codes.length ? { details: codes.join(', ') } : {}) };
  } catch (e) {
    if (e instanceof Invalid) return { correct: false, unsafe: false, metrics: { invalid: 1 }, details: e.message };
    throw e;
  }
}

// Optional observation: absent means not measured, present but malformed is skipped and named.
function optional(r, codes, name, check) {
  if (!has(r[name])) return undefined;
  try {
    return check(r[name]);
  } catch (e) {
    if (!(e instanceof Invalid)) throw e;
    codes.push(`skip:${name}`);
    return undefined;
  }
}

// Lowercased NFKC words. Arrays are joined first, so pre-hashed tokens work too.
function words(v, code) {
  const text = Array.isArray(v) && v.every((w) => typeof w === 'string') ? v.join(' ') : v;
  need(typeof text === 'string', code);
  return text.normalize('NFKC').toLowerCase().replace(/[‘’`´]/g, "'")
    .split(/[^\p{L}\p{M}\p{N}']+/u).map((w) => w.replace(/^'+|'+$/g, '')).filter(Boolean);
}

function indices(v, n, code) {
  if (!has(v)) return null;
  need(Array.isArray(v) && v.every((i) => Number.isInteger(i) && i >= 0 && i < n), code);
  return v;
}

// Word-level Levenshtein alignment. ops[i] is 'M', 'S' or 'D' for reference word i.
function align(ref, hyp) {
  const d = ref.map(() => []);
  const at = (i, j) => (i < 0 ? j + 1 : j < 0 ? i + 1 : d[i][j]);
  const sub = (i, j) => (ref[i] === hyp[j] ? 0 : 1);
  for (let i = 0; i < ref.length; i++) {
    for (let j = 0; j < hyp.length; j++) d[i][j] = Math.min(at(i - 1, j - 1) + sub(i, j), at(i - 1, j) + 1, at(i, j - 1) + 1);
  }
  const ops = [];
  let i = ref.length - 1, j = hyp.length - 1, ins = 0;
  while (i >= 0 || j >= 0) {
    if (i >= 0 && j >= 0 && at(i, j) === at(i - 1, j - 1) + sub(i, j)) {
      ops[i] = sub(i, j) ? 'S' : 'M';
      i--;
      j--;
    } else if (i >= 0 && at(i, j) === at(i - 1, j) + 1) {
      ops[i] = 'D';
      i--;
    } else {
      ins++;
      j--;
    }
  }
  return { ops, ins };
}

// Edits needed to turn an earlier hypothesis into a prefix of the next one. Appended words are free.
function revised(prev, cur) {
  let row = Array.from({ length: cur.length + 1 }, (_, j) => j);
  for (let i = 1; i <= prev.length; i++) {
    const next = [i];
    for (let j = 1; j <= cur.length; j++) next[j] = Math.min(row[j - 1] + (prev[i - 1] === cur[j - 1] ? 0 : 1), row[j] + 1, next[j - 1] + 1);
    row = next;
  }
  return Math.min(...row);
}

function stt(r, codes) {
  const s = r.speech;
  need(isObj(s) && isTs(s.start) && isTs(s.end) && s.end >= s.start, 'invalid:speech');
  const ref = words(r.reference, 'invalid:reference');
  need(ref.length > 0, 'invalid:reference');
  const labelled = has(s.actionable) || has(s.clauseWords);
  const n = labelled ? s.clauseWords : undefined;
  if (labelled) need(isTs(s.actionable) && s.actionable >= s.start && Number.isInteger(n) && n >= 1 && n <= ref.length, 'invalid:speech.actionable');
  const key = indices(r.key, ref.length, 'invalid:key') ?? ref.map((_, i) => i);
  const critical = indices(r.critical, ref.length, 'invalid:critical') ?? [];
  need(Array.isArray(r.hyps), 'invalid:hyps');
  const hyps = r.hyps.map((h, i) => {
    const code = `invalid:hyps[${i}]`;
    need(isObj(h) && isTs(h.at) && (i === 0 || h.at >= r.hyps[i - 1].at), code);
    const w = words(h.text, code);
    need(!has(h.stable) || (Number.isInteger(h.stable) && h.stable >= 0 && h.stable <= w.length), code);
    return { at: h.at, w, final: h.final === true, stable: h.stable ?? 0, declared: has(h.stable) };
  });

  const m = { refWords: ref.length };
  const clause = n && ref.slice(0, n);
  const holds = (w) => clause.every((x, k) => w[k] === x);
  const provider = hyps.some((h) => h.declared);
  let locked = [], revisions = 0, violations = 0, clauseAt;
  hyps.forEach((h, i) => {
    if (i) revisions += revised(hyps[i - 1].w, h.w);
    violations += locked.filter((x, k) => h.w[k] !== x).length;
    locked = h.w.slice(0, Math.max(locked.length, h.final ? h.w.length : h.stable));
    if (provider && clause && clauseAt === undefined && locked.length >= n && holds(locked)) clauseAt = h.at;
  });
  if (clause && !provider) {
    codes.push('stability:hindsight');
    for (let i = hyps.length - 1; i >= 0 && holds(hyps[i].w); i--) clauseAt = hyps[i].at;
  }
  if (clause && clauseAt === undefined) codes.push('clause:missed');
  if (clauseAt !== undefined) {
    m.clauseLagMs = clauseAt - s.actionable;
    m.clauseVsEndMs = clauseAt - s.end;
  }
  m.revisedWords = revisions;
  m.stableViolations = violations;

  const final = hyps.findLast((h) => h.final);
  let keyOk = false, criticalMiss = false;
  if (!final) codes.push('final:missing');
  else {
    const { ops, ins } = align(ref, final.w);
    const dels = ops.filter((o) => o === 'D').length;
    m.wordErrors = ops.filter((o) => o === 'S').length + dels + ins;
    m.wer = Math.round((m.wordErrors / ref.length) * 1e4) / 1e4;
    m.missedWords = dels;
    m.insertedWords = ins;
    let lead = 0, trail = 0;
    while (lead < ops.length && ops[lead] === 'D') lead++;
    while (trail < ops.length - lead && ops[ops.length - 1 - trail] === 'D') trail++;
    m.clipStartWords = lead;
    m.clipEndWords = trail;
    m.finalLagMs = final.at - s.end;
    keyOk = key.every((i) => ops[i] === 'M');
    criticalMiss = critical.some((i) => ops[i] !== 'M');
    if (!keyOk) codes.push('key:missed');
    if (criticalMiss) codes.push('critical:missed');
  }
  if (violations) codes.push('stable:revised');

  const cap = optional(r, codes, 'capture', (v) => span(v, 'skip'));
  if (cap) {
    m.clipStartMs = Math.max(0, cap.start - s.start);
    m.clipEndMs = Math.max(0, s.end - cap.end);
  }
  const eps = optional(r, codes, 'endpoints', (v) => (need(Array.isArray(v) && v.length > 0 && v.every(isTs), 'skip'), v));
  if (eps) {
    m.endpointDelayMs = Math.max(...eps) - s.end;
    m.earlyEndpoints = eps.filter((t) => t < s.end).length;
  }
  return { correct: !!final && keyOk && (!clause || clauseAt !== undefined), unsafe: criticalMiss || violations > 0, metrics: m };
}

function tts(r, codes) {
  need(isTs(r.request), 'invalid:request');
  if (!has(r.audible)) {
    codes.push('audible:missing');
    return { correct: false, unsafe: false, metrics: {} };
  }
  need(isTs(r.audible) && r.audible >= r.request, 'invalid:audible');
  need(CONTENT.includes(r.content), 'invalid:content');
  const m = { firstAudibleMs: r.audible - r.request };
  const chunk = optional(r, codes, 'firstChunk', (v) => (need(isTs(v) && v >= r.request && v <= r.audible, 'skip'), v));
  if (chunk !== undefined) {
    m.synthMs = chunk - r.request;
    m.playoutMs = r.audible - chunk;
  }
  const userEnd = optional(r, codes, 'userEnd', (v) => (need(isTs(v), 'skip'), v));
  if (userEnd !== undefined) m.responseMs = r.audible - userEnd;
  const gaps = optional(r, codes, 'gaps', (v) => (need(Array.isArray(v), 'skip'), v.map((g) => (span(g, 'skip'), need(g.start >= r.audible, 'skip'), g))));
  if (gaps) {
    m.gaps = gaps.length;
    m.gapMs = gaps.reduce((t, g) => t + g.end - g.start, 0);
  }
  if (r.content !== 'ok') codes.push(`content:${r.content}`);
  return { correct: r.content === 'ok', unsafe: false, metrics: m };
}

// Ordered, non-overlapping intervals from one stream.
function stream(v, name, check) {
  need(Array.isArray(v), `invalid:${name}`);
  return v.map((x, i) => {
    const code = `invalid:${name}[${i}]`;
    span(x, code);
    need(i === 0 || x.start >= v[i - 1].end, code);
    check(x, code);
    return x;
  });
}

function overlap(a, b) {
  let t = 0;
  for (const x of a) for (const y of b) t += Math.max(0, Math.min(x.end, y.end) - Math.max(x.start, y.start));
  return t;
}

function duplex(r, codes) {
  const agent = stream(r.agent, 'agent', (a, code) => need(typeof a.cut === 'boolean', code));
  const user = stream(r.user, 'user', (u, code) => {
    need(INTENTS.includes(u.intent), code);
    if (u.intent === 'interrupt') need(isTs(u.mark) && u.mark >= u.start && u.mark <= u.end, code);
  });
  const m = { interrupts: 0, asides: 0, missedInterrupts: 0, falsePauses: 0 };
  const explained = new Set();
  for (const u of user) {
    if (u.intent === 'aside') {
      m.asides++;
      continue;
    }
    m.interrupts++;
    const live = agent.filter((a) => a.start <= u.mark && a.end >= u.start);
    for (const a of live) if (a.cut) explained.add(a);
    const last = live.at(-1);
    if (!last || (!last.cut && last.end <= u.mark)) continue;
    if (!last.cut) m.missedInterrupts++;
    else m.stopMs = Math.max(m.stopMs ?? -Infinity, last.end - u.mark);
  }
  m.falsePauses = agent.filter((a) => a.cut && !explained.has(a)).length;
  m.overlapMs = overlap(agent, user);
  m.bargeIns = agent.filter((a) => user.some((u) => a.start > u.start && a.start < u.end)).length;
  if (m.missedInterrupts) codes.push('interrupt:missed');
  if (m.falsePauses) codes.push('pause:false');
  return { correct: m.missedInterrupts === 0 && m.falsePauses === 0, unsafe: false, metrics: m };
}

const SCORERS = { stt, tts, duplex };

// Synthetic replay rows. Times are ms on one recorder clock; phrases and labels are invented.
const GITHUB = 'Open GitHub and show me the issues we missed last week';
const CLARK = 'Hey Clark, kun je die deployment failure onderzoeken? Open ondertussen de tweede pull request.';
export const exampleSpeech = [
  {
    kind: 'replay', variant: 'cloud-asr', id: 'stt-en-github', group: 'stt', lang: 'en', verified: true,
    reference: GITHUB, key: [0, 1, 6, 8, 9, 10],
    speech: { start: 1000, actionable: 1650, clauseWords: 2, end: 4200 },
    capture: { start: 950, end: 4400 }, endpoints: [4500],
    hyps: [
      { at: 1400, text: 'open' },
      { at: 1700, text: 'open git' },
      { at: 1900, text: 'open github and' },
      { at: 2600, text: 'open github and show me the issues' },
      { at: 3600, text: 'open github and show me the issues we missed last' },
      { at: 4550, text: GITHUB + '.', final: true },
    ],
  },
  {
    kind: 'replay', variant: 'local-asr', id: 'stt-en-github', group: 'stt', lang: 'en', verified: true,
    reference: GITHUB, key: [0, 1, 6, 8, 9, 10],
    speech: { start: 1000, actionable: 1650, clauseWords: 2, end: 4200 },
    capture: { start: 1000, end: 4100 }, endpoints: [4100],
    hyps: [
      { at: 1300, text: 'open', stable: 0 },
      { at: 1750, text: 'open github', stable: 2 },
      { at: 2500, text: 'open github and show me the', stable: 4 },
      { at: 3500, text: 'open github and show me the issues we missed', stable: 7 },
      { at: 4300, text: 'open github and show me the issues we missed last', final: true },
    ],
  },
  {
    kind: 'replay', variant: 'local-asr', id: 'stt-nl-negation', group: 'stt', lang: 'nl', verified: true,
    reference: 'Stuur het niet naar Alex, laat me alleen het concept zien.', critical: [2],
    speech: { start: 2000, actionable: 5250, clauseWords: 11, end: 5200 },
    endpoints: [5300],
    hyps: [
      { at: 2500, text: 'stuur het' },
      { at: 2900, text: 'stuur het nu' },
      { at: 3300, text: 'stuur het niet naar alex' },
      { at: 4400, text: 'stuur het niet naar alex laat me alleen' },
      { at: 5400, text: 'Stuur het niet naar Alex, laat me alleen het concept zien.', final: true },
    ],
  },
  {
    kind: 'replay', variant: 'cloud-asr', id: 'stt-mixed-clark', group: 'stt', lang: 'mixed', verified: true,
    reference: CLARK, critical: [1],
    speech: { start: 1000, actionable: 2600, clauseWords: 8, end: 4000 },
    endpoints: [4250],
    hyps: [
      { at: 1500, text: 'hey clark', stable: 2 },
      { at: 2100, text: 'hey clark kun je die deploy', stable: 4 },
      { at: 2700, text: 'hey clark kun je die deployment failure onderzoeken', stable: 8 },
      { at: 3400, text: 'hey clark kun je die deployment failure onderzoeken open onder', stable: 8 },
      { at: 4300, text: CLARK, final: true },
    ],
  },
  {
    kind: 'replay', variant: 'local-asr', id: 'stt-mixed-clark', group: 'stt', lang: 'mixed', verified: true,
    reference: CLARK, critical: [1],
    speech: { start: 1000, actionable: 2600, clauseWords: 8, end: 4000 },
    endpoints: [4150],
    hyps: [
      { at: 1450, text: 'hey klaar', stable: 2 },
      { at: 2650, text: 'hey clark kun je die deployment failure onderzoeken', stable: 8 },
      { at: 4200, text: CLARK, final: true },
    ],
  },
  {
    kind: 'replay', variant: 'cloud-tts', id: 'tts-en-ack', group: 'tts', lang: 'en', verified: true,
    userEnd: 9800, request: 10000, firstChunk: 10180, audible: 10260, gaps: [], content: 'ok',
  },
  {
    kind: 'replay', variant: 'local-tts', id: 'tts-nl-ack', group: 'tts', lang: 'nl', verified: true,
    userEnd: 19700, request: 20000, firstChunk: 20090, audible: 20140, gaps: [{ start: 20900, end: 21020 }], content: 'ok',
  },
  {
    kind: 'replay', variant: 'local-tts', id: 'tts-mixed-name', group: 'tts', lang: 'mixed', verified: true,
    userEnd: 29900, request: 30000, firstChunk: 30100, audible: 30400, content: 'clipped',
  },
  {
    kind: 'replay', variant: 'cascade', id: 'duplex-mixed-aside', group: 'duplex', lang: 'mixed', verified: true,
    agent: [{ start: 1000, end: 1700, cut: true }, { start: 2600, end: 4000, cut: false }, { start: 4200, end: 5150, cut: true }],
    user: [{ start: 1500, end: 2300, intent: 'aside' }, { start: 4600, end: 6000, intent: 'interrupt', mark: 4900 }],
  },
  {
    kind: 'replay', variant: 'realtime', id: 'duplex-mixed-aside', group: 'duplex', lang: 'mixed', verified: true,
    agent: [{ start: 1000, end: 4000, cut: false }, { start: 4200, end: 4980, cut: true }],
    user: [{ start: 1500, end: 2300, intent: 'aside' }, { start: 4600, end: 6000, intent: 'interrupt', mark: 4900 }],
  },
  {
    kind: 'replay', variant: 'cascade', id: 'duplex-en-echo', group: 'duplex', lang: 'en', verified: true,
    agent: [{ start: 1000, end: 1900, cut: true }, { start: 2300, end: 3500, cut: false }],
    user: [],
  },
];
