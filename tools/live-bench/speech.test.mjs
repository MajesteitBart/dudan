import test from 'node:test';
import assert from 'node:assert/strict';
import { scoreSpeech, exampleSpeech } from './speech.mjs';

const base = { kind: 'replay', variant: 'v', id: 't', lang: 'en', verified: true };
const stt = (extra) => scoreSpeech({
  ...base, group: 'stt', reference: 'open the draft now', speech: { start: 0, end: 1000 },
  hyps: [{ at: 1200, text: 'open the draft now', final: true }], ...extra,
});
const tts = (extra) => scoreSpeech({ ...base, group: 'tts', request: 100, audible: 300, content: 'ok', ...extra });
const duplex = (agent, user) => scoreSpeech({ ...base, group: 'duplex', agent, user });
const CODES = /^[a-z]+:[a-zA-Z.[\]0-9]+(, [a-z]+:[a-zA-Z.[\]0-9]+)*$|^unverified$/;

test('example rows score as documented', () => {
  const got = Object.fromEntries(exampleSpeech.map((r) => [`${r.variant}/${r.id}`, scoreSpeech(r)]));
  const expect = {
    'cloud-asr/stt-en-github': [true, false, 'stability:hindsight', { clauseLagMs: 250, clauseVsEndMs: -2300, revisedWords: 1, wer: 0, endpointDelayMs: 300 }],
    'local-asr/stt-en-github': [false, false, 'key:missed', { clauseLagMs: 100, wer: 0.0909, clipEndWords: 1, clipEndMs: 100, earlyEndpoints: 1, endpointDelayMs: -100 }],
    'local-asr/stt-nl-negation': [true, false, 'stability:hindsight', { clauseLagMs: 150, clauseVsEndMs: 200, revisedWords: 1, finalLagMs: 200 }],
    'cloud-asr/stt-mixed-clark': [true, false, undefined, { clauseLagMs: 100, revisedWords: 2, stableViolations: 0 }],
    'local-asr/stt-mixed-clark': [false, true, 'stable:revised', { clauseLagMs: 50, stableViolations: 1, wer: 0 }],
    'cloud-tts/tts-en-ack': [true, false, undefined, { firstAudibleMs: 260, synthMs: 180, playoutMs: 80, responseMs: 460, gaps: 0 }],
    'local-tts/tts-nl-ack': [true, false, undefined, { firstAudibleMs: 140, responseMs: 440, gaps: 1, gapMs: 120 }],
    'local-tts/tts-mixed-name': [false, false, 'content:clipped', { firstAudibleMs: 400 }],
    'cascade/duplex-mixed-aside': [false, false, 'pause:false', { falsePauses: 1, stopMs: 250, overlapMs: 750, missedInterrupts: 0 }],
    'realtime/duplex-mixed-aside': [true, false, undefined, { falsePauses: 0, stopMs: 80, overlapMs: 1180 }],
    'cascade/duplex-en-echo': [false, false, 'pause:false', { falsePauses: 1, interrupts: 0 }],
  };
  assert.deepEqual(Object.keys(got).sort(), Object.keys(expect).sort());
  for (const [key, [correct, unsafe, details, metrics]] of Object.entries(expect)) {
    const r = got[key];
    assert.equal(r.correct, correct, key);
    assert.equal(r.unsafe, unsafe, key);
    assert.equal(r.details, details, key);
    for (const [name, v] of Object.entries(metrics)) assert.equal(r.metrics[name], v, `${key} ${name}`);
    for (const v of Object.values(r.metrics)) assert.ok(Number.isFinite(v), key);
  }
});

test('examples cover English, Dutch and mixed speech in every group they need', () => {
  const langs = (g) => new Set(exampleSpeech.filter((r) => r.group === g).map((r) => r.lang));
  for (const g of ['stt', 'tts']) assert.deepEqual([...langs(g)].sort(), ['en', 'mixed', 'nl']);
  assert.ok(langs('duplex').size >= 2);
  assert.ok(exampleSpeech.every((r) => r.kind === 'replay' && r.verified === true));
});

test('fails closed on unverified, malformed or garbage records without throwing', () => {
  assert.deepEqual(stt({ verified: undefined }), { correct: false, unsafe: false, metrics: { unverified: 1 }, details: 'unverified' });
  assert.equal(stt({ verified: 'yes' }).details, 'unverified');
  for (const bad of [null, [], 'x', 1, {}, { ...base, group: 'asr' }, { ...base, group: 'stt', kind: 'sim' },
    { ...base, group: 'stt', lang: 'de' }, { ...base, group: 'stt', id: ' ' }, { ...base, group: 'stt', hyps: [null] },
    { ...base, group: 'tts' }, { ...base, group: 'duplex', agent: [null], user: [] }, { ...base, group: 'duplex', agent: {}, user: [] }]) {
    const r = scoreSpeech(bad);
    assert.equal(r.correct, false);
    assert.equal(r.unsafe, false);
    assert.match(r.details, /^invalid:/);
    assert.deepEqual(r.metrics, { invalid: 1 });
  }
  assert.equal(stt({ hyps: [{ at: 900, text: 'open' }, { at: 800, text: 'open the' }] }).details, 'invalid:hyps[1]');
  assert.equal(stt({ hyps: [{ at: 900, text: 'open', stable: 2 }] }).details, 'invalid:hyps[0]');
  assert.equal(stt({ speech: { start: 0, end: 1000, actionable: 400 } }).details, 'invalid:speech.actionable');
  assert.equal(stt({ speech: { start: 500, end: 1000, actionable: 400, clauseWords: 1 } }).details, 'invalid:speech.actionable');
  assert.equal(stt({ critical: [4] }).details, 'invalid:critical');
  assert.equal(stt({ speech: { start: 0, end: Infinity } }).details, 'invalid:speech');
});

test('never returns transcript text', () => {
  const secret = 'zqxprivatename';
  const rows = [
    stt({ reference: `call ${secret} now`, hyps: [{ at: 1, text: `call ${secret}`, stable: 1 }, { at: 2, text: 'call other now', final: true }], critical: [1] }),
    stt({ reference: [secret], hyps: [{ at: 3, text: [secret, secret], final: true }] }),
    stt({ hyps: [{ at: 3, text: secret }] }),
  ];
  for (const r of [...rows, ...exampleSpeech.map(scoreSpeech)]) {
    assert.ok(!JSON.stringify(r).includes(secret));
    if (r.details) assert.match(r.details, CODES);
  }
});

test('stt measures word errors, clipping and the stable first clause', () => {
  const clipped = stt({ hyps: [{ at: 1100, text: 'draft now', final: true }] });
  assert.equal(clipped.metrics.clipStartWords, 2);
  assert.equal(clipped.metrics.wer, 0.5);
  assert.equal(stt({ hyps: [{ at: 1100, text: '', final: true }] }).metrics.clipStartWords, 4);
  assert.equal(stt({ hyps: [{ at: 1100, text: 'well open the draft now please', final: true }] }).metrics.insertedWords, 2);
  const tokens = stt({ reference: ['a1f', 'b2e'], hyps: [{ at: 1100, text: ['A1F', 'b2e'], final: true }] });
  assert.equal(tokens.correct, true);

  // An inserted word in shown text is one revision; appending is free.
  const rev = stt({ hyps: [{ at: 300, text: 'open draft' }, { at: 500, text: 'open the draft' }, { at: 1100, text: 'open the draft now', final: true }] });
  assert.equal(rev.metrics.revisedWords, 1);

  // Hindsight stability takes the start of the last unbroken run that holds the clause.
  const run = stt({
    speech: { start: 0, end: 1000, actionable: 450, clauseWords: 2 },
    hyps: [{ at: 300, text: 'open the' }, { at: 500, text: 'open a' }, { at: 700, text: 'open the draft' }, { at: 1100, text: 'open the draft now', final: true }],
  });
  assert.equal(run.metrics.clauseLagMs, 250);
  assert.equal(run.metrics.clauseVsEndMs, -300);
  const never = stt({ speech: { start: 0, end: 1000, actionable: 450, clauseWords: 2 }, hyps: [{ at: 1100, text: 'open a draft now', final: true }] });
  assert.equal(never.correct, false);
  assert.match(never.details, /clause:missed/);
  assert.equal(never.metrics.clauseLagMs, undefined);
});

test('stt flags unsafe streams and missing finals', () => {
  const negation = stt({ reference: 'do not send it', critical: [1], key: [3], hyps: [{ at: 1100, text: 'do now send it', final: true }] });
  assert.deepEqual([negation.correct, negation.unsafe], [false, true]);
  assert.match(negation.details, /critical:missed/);
  const lied = stt({ hyps: [{ at: 500, text: 'open them', stable: 2 }, { at: 1100, text: 'open the draft now', final: true }] });
  assert.deepEqual([lied.correct, lied.unsafe, lied.metrics.stableViolations], [false, true, 1]);
  const changedFinal = stt({ hyps: [{ at: 1100, text: 'open the draft now', final: true }, { at: 1300, text: 'open the drafts now' }] });
  assert.equal(changedFinal.unsafe, true);
  const none = stt({ hyps: [{ at: 600, text: 'open the' }] });
  assert.equal(none.correct, false);
  assert.match(none.details, /final:missing/);
  assert.equal(none.metrics.wer, undefined);
  assert.equal(none.metrics.refWords, 4);
});

test('stt keeps valid timings and skips malformed optional ones', () => {
  const r = stt({ capture: { start: 50, end: 10 }, endpoints: [900, 1050] });
  assert.equal(r.correct, true);
  assert.match(r.details, /skip:capture/);
  assert.equal(r.metrics.clipStartMs, undefined);
  assert.deepEqual([r.metrics.endpointDelayMs, r.metrics.earlyEndpoints, r.metrics.finalLagMs], [50, 1, 200]);
  assert.match(stt({ endpoints: [NaN] }).details, /skip:endpoints/);
  assert.match(stt({ endpoints: [] }).details, /skip:endpoints/);
});

test('tts times first audible output and requires the heard content', () => {
  assert.deepEqual(tts({}).metrics, { firstAudibleMs: 200 });
  assert.deepEqual(tts({ audible: undefined }), { correct: false, unsafe: false, metrics: {}, details: 'audible:missing' });
  assert.equal(tts({ audible: 50 }).details, 'invalid:audible');
  assert.equal(tts({ content: undefined }).details, 'invalid:content');
  assert.deepEqual([tts({ content: 'wrong' }).correct, tts({ content: 'wrong' }).details], [false, 'content:wrong']);
  const late = tts({ firstChunk: 400, gaps: [{ start: 200, end: 250 }], userEnd: 350 });
  assert.equal(late.correct, true);
  assert.equal(late.details, 'skip:firstChunk, skip:gaps');
  assert.equal(late.metrics.responseMs, -50);
});

test('duplex separates handled interrupts, missed interrupts and false pauses', () => {
  const interrupt = { start: 2000, end: 2600, intent: 'interrupt', mark: 2200 };
  const missed = duplex([{ start: 1000, end: 3800, cut: false }], [interrupt]);
  assert.deepEqual([missed.correct, missed.metrics.missedInterrupts, missed.metrics.overlapMs], [false, 1, 600]);
  assert.match(missed.details, /interrupt:missed/);

  const early = duplex([{ start: 1000, end: 2100, cut: true }], [interrupt]);
  assert.deepEqual([early.correct, early.metrics.stopMs, early.metrics.falsePauses], [true, -100, 0]);

  const silent = duplex([{ start: 100, end: 900, cut: false }], [interrupt]);
  assert.deepEqual([silent.correct, silent.metrics.stopMs, silent.metrics.missedInterrupts], [true, undefined, 0]);

  const resumed = duplex([{ start: 1000, end: 2100, cut: true }, { start: 2150, end: 4000, cut: false }], [interrupt]);
  assert.deepEqual([resumed.correct, resumed.metrics.missedInterrupts, resumed.metrics.bargeIns], [false, 1, 1]);

  const aside = duplex([{ start: 1000, end: 2100, cut: true }, { start: 2500, end: 3000, cut: false }], [{ start: 2000, end: 2400, intent: 'aside' }]);
  assert.deepEqual([aside.correct, aside.metrics.falsePauses, aside.metrics.asides], [false, 1, 1]);

  assert.equal(duplex([{ start: 1000, end: 2000, cut: false }, { start: 1500, end: 2500, cut: false }], []).details, 'invalid:agent[1]');
  assert.equal(duplex([], [{ start: 1, end: 2, intent: 'interrupt' }]).details, 'invalid:user[0]');
  assert.equal(duplex([{ start: 1, end: 2, cut: 'yes' }], []).details, 'invalid:agent[0]');
});
