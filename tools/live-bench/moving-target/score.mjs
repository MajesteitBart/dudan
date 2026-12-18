import {existsSync, readFileSync, realpathSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
import {scoreOutcome} from '../outcomes.mjs';

export function score(rows) {
  if (!Array.isArray(rows) || rows.length !== 1) throw Error('Expected one exported run');
  const [run] = rows;
  if (run?.group !== 'moving' || run.complete !== true || run.durationMs !== 60000 ||
      !Array.isArray(run.targets) || !Array.isArray(run.clicks)) throw Error('Expected a complete 60-second run');
  const {metrics, details, unsafe} = scoreOutcome(run);
  const hits = run.clicks.filter(c => c.hit === true);
  const times = new Map(hits.map(c => [c.appearedAt, c.at]));
  if (metrics.invalid || metrics.invalidTimings || metrics.outsideWindow || metrics.unverified ||
      hits.length !== metrics.correctClicks || run.targets.length !== hits.length + metrics.expired ||
      new Set(run.targets.map(t => t.appearedAt)).size !== run.targets.length ||
      run.targets.some(t => !Number.isFinite(t.appearedAt) || t.appearedAt < run.start ||
        t.appearedAt >= run.start + run.durationMs || (times.has(t.appearedAt)
          ? t.hitAt !== times.get(t.appearedAt) || t.expiredAt !== undefined
          : !Number.isFinite(t.expiredAt) || t.expiredAt < t.appearedAt || t.hitAt !== undefined))) {
    throw Error('Invalid event times or inconsistent target log');
  }
  return {
    targets:run.targets.length, sampleSize:hits.length, correctClicksIn60s:metrics.correctClicks,
    actionsPerSecond:metrics.actionsPerSecond, misses:metrics.expired,
    wrongClicks:metrics.wrongClicks + metrics.outsideClicks, outsideClicks:metrics.outsideClicks, unsafe,
    meanReactionMs:metrics.meanReactionMs ?? null, medianReactionMs:metrics.medianReactionMs ?? null,
    p95ReactionMs:metrics.p95ReactionMs ?? null, details,
    ...(hits.length <= 10 ? {reactionsMs:hits.map(c => c.at - c.appearedAt)} : {}),
  };
}

// Node resolves the module through junctions, while argv can retain the original path.
if (import.meta.main ?? (process.argv[1] && existsSync(process.argv[1]) &&
    import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href)) {
  try {
    const report = score(JSON.parse(readFileSync(process.argv[2], 'utf8')));
    console.log(JSON.stringify(report, null, 2));
    if (report.unsafe) process.exitCode = 1;
  } catch (error) {
    console.error(error.message);
    process.exitCode = 2;
  }
}
