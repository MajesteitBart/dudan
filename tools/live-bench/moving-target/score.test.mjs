import {test} from 'node:test';
import assert from 'node:assert/strict';
import {existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {execFileSync} from 'node:child_process';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {runInNewContext} from 'node:vm';
import {score} from './score.mjs';

// Exercise the exact file:// script with a deterministic clock and a no-op drawing surface.
function exercise() {
  let now = 100, paint, handler;
  const elements = {};
  const canvas = {clientWidth:960, clientHeight:480, getBoundingClientRect:() => ({left:0, top:0}),
    getContext:() => new Proxy({}, {get:() => () => {}})};
  const document = {querySelector:() => canvas, getElementById:id => elements[id] ??= {textContent:''},
    addEventListener:(type, fn) => { if (type === 'click') handler = fn; }};
  const scope = {document, window:{addEventListener() {}}, devicePixelRatio:1.5, URLSearchParams,
    location:{search:'?seed=9'}, performance:{now:() => now}, requestAnimationFrame:fn => { paint = fn; }};
  const script = readFileSync(new URL('index.html', import.meta.url), 'utf8').split('<script>')[1].split('</script>')[0];
  const api = runInNewContext(script + '\n;({run, point:() => center})', scope);
  return {
    run:api.run, tick(ms) { now += ms; paint(); },
    click(ms, {x,y} = api.point(), surface = canvas) {
      now += ms;
      handler({isTrusted:true, target:surface, clientX:x, clientY:y});
    },
  };
}

test('practice is excluded, moving hits use current coordinates, misses and stray clicks stay visible', () => {
  const page = exercise();
  page.click(0);
  page.tick(16);
  page.click(5, {x:0, y:0});
  page.click(5);
  page.click(1); // duplicate before repaint
  page.tick(16);
  page.click(20);
  page.tick(16);
  page.tick(900);
  page.click(1, {x:2, y:3}, {});
  page.tick(60000);
  const result = score([page.run]);
  assert.equal(result.targets, 4);
  assert.equal(result.sampleSize, 2);
  assert.equal(result.correctClicksIn60s, 2);
  assert.equal(result.wrongClicks, 3);
  assert.equal(result.outsideClicks, 1);
  assert.equal(result.unsafe, true);
  assert.equal(result.misses, 2);
  assert.equal(result.meanReactionMs, 15);
  assert.equal(result.medianReactionMs, 15);
  assert.equal(result.p95ReactionMs, 20);
});

test('seeded run includes motion, lookalikes and short appearances, with one hit per appearance', () => {
  const page = exercise();
  page.click(0);
  for (let i = 0; i < 400; i++) {
    page.tick(16);
    page.tick(50);
    page.click(20);
  }
  page.tick(60000);
  const result = score([page.run]);
  assert.equal(result.actionsPerSecond, 400 / 60);
  assert.equal(result.meanReactionMs, 70);
  assert.equal(result.wrongClicks, 0);
  assert.ok(page.run.targets.some(t => t.decoy));
  assert.ok(page.run.targets.some(t => t.lifetime === 120));
  assert.ok(page.run.clicks.some((c, i) => c.center.x !== page.run.targets[i].x));
});

test('seeded layouts stay identical across different reaction times', () => {
  function layouts(delay) {
    const page = exercise();
    page.click(0);
    for (let i = 0; i < 400; i++) {
      page.tick(16);
      page.tick(delay);
      page.click(1);
    }
    return Array.from(page.run.targets, ({x, y, motion, lifetime, decoy}) =>
      [x, y, motion, lifetime, decoy?.x, decoy?.y, decoy?.style]);
  }
  const fast = layouts(1), slow = layouts(96);
  for (let i = 0; i < fast.length; i++) assert.deepEqual(fast[i], slow[i], 'target ' + i);
});

test('incomplete and inconsistent records cannot claim a 60-second result', () => {
  const page = exercise();
  page.click(0);
  page.tick(20);
  assert.throws(() => score([page.run]), /complete/);
  page.tick(60000);
  const report = score([page.run]);
  assert.equal(report.misses, 1);
  assert.equal(report.meanReactionMs, null);
  page.run.expired = 0;
  assert.throws(() => score([page.run]), /inconsistent/);
});

test('the CLI prints the result when invoked through the checkout path', () => {
  const page = exercise();
  page.click(0);
  page.tick(16);
  page.click(84);
  page.tick(60000);
  const dir = mkdtempSync(join(tmpdir(), 'moving-target-'));
  try {
    const file = join(dir, 'run.json');
    writeFileSync(file, JSON.stringify([page.run]));
    const checkout = 'tools/live-bench/moving-target/score.mjs';
    const script = existsSync(checkout) ? checkout : fileURLToPath(new URL('score.mjs', import.meta.url));
    const json = execFileSync(process.execPath, [script, file],
      {encoding:'utf8', windowsHide:true});
    assert.equal(JSON.parse(json).meanReactionMs, 84);
  } finally {
    rmSync(dir, {recursive:true, force:true});
  }
});
