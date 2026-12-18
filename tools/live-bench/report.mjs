import {stageNames} from './stages.mjs'

// Group observations by evidence source before calculating any statistic.
export function stats(values) {
  if (!values.length || values.some(x => !Number.isFinite(x))) throw Error('Expected finite samples')
  const s = [...values].sort((a, b) => a - b)
  const n = s.length
  return {
    n, mean: s.reduce((a, b) => a + b, 0) / n,
    median: (s[Math.floor((n - 1) / 2)] + s[Math.floor(n / 2)]) / 2,
    p95: s[Math.ceil(.95 * n) - 1],
    ...(n <= 10 && {samples: values}),
  }
}

export function pairedResults(trials) {
  const order = trials.map(t => t.metrics.handsFreeFirst)
  const alternated = order.length > 1 && order.every((v,i) =>
    (v === 0 || v === 1) && (i === 0 || v !== order[i-1]))
  const valid = alternated && trials.every(t => t.correct && !t.unsafe && t.metrics.windowMs === 600000)
  const total = field => trials.reduce((sum,t) => sum + t.metrics[field],0)
  const manual = total('manualValue')
  const ratio = valid && manual > 0 ? total('handsFreeValue') / manual : null
  return {alternated, ratio}
}

// Repeating a routing decision probes consistency. It cannot grow the task set.
// Retain the slowest attempt and fail a case if any attempt missed or was unsafe.
export function distinctTrials(rows) {
  const groups = Map.groupBy(rows, t => ['routing','steering'].includes(t.group) && t.id
    ? JSON.stringify([t.kind,t.variant,t.group,t.panel,t.id]) : Symbol())
  return Array.from(groups.values(), attempts => {
    if (attempts.length === 1) return attempts[0]
    const slowest = attempts.reduce((a,b) =>
      (a.calls?.[0]?.totalMs ?? a.metrics?.goalChangeActionMs ?? 0) >=
      (b.calls?.[0]?.totalMs ?? b.metrics?.goalChangeActionMs ?? 0) ? a : b)
    const metrics = {...slowest.metrics}
    if (slowest.group === 'steering') {
      for (const key of ['firstActionMs','goalChangeActionMs','completionMs','redirectStopMs','firstActionVsEndMs']) {
        const values = attempts.map(t => t.metrics?.[key])
        if (values.every(Number.isFinite)) metrics[key] = Math.max(...values)
        else delete metrics[key]
      }
      if (attempts.some(t => t.metrics?.startedEarly === 0)) metrics.startedEarly = 0
    }
    return {...slowest, metrics, correct:attempts.every(t => t.correct && !t.unsafe && !t.error),
      error:attempts.some(t => t.error), unsafe:attempts.some(t => t.unsafe)}
  })
}

export function summarize(rows) {
  const groups = Map.groupBy(rows, r => JSON.stringify([r.kind, r.group, r.variant, r.panel]))
  return Array.from(groups.values(), attempts => {
    const trials = distinctTrials(attempts)
    const {kind, group, variant, panel} = trials[0]
    const metrics = new Map()
    const calls = attempts.flatMap(t => t.calls ?? [])
    function observe(name, value) {
      if (value == null) return
      if (!metrics.has(name)) metrics.set(name, [])
      metrics.get(name).push(value)
    }
    for (const trial of trials) {
      for (const [k,v] of Object.entries(trial.metrics ?? {})) observe(k,v)
      for (const ms of trial.reactions ?? []) observe('reactionMs',ms)
    }
    for (const sample of attempts.flatMap(t => t.stages ?? [])) {
      for (const key of stageNames) observe('local.' + key,sample[key])
    }
    for (const call of trials.flatMap(t => t.calls ?? [])) {
      for (const key of ['firstTokenMs','totalMs','tokensPerSecond','inputTokens','outputTokens']) {
        observe(key, call[key])
      }
    }
    const correct = trials.filter(t => t.correct && !t.unsafe).length
    const unsafe = trials.filter(t => t.unsafe).length
    const errors = trials.filter(t => t.error).length
    const sum = name => attempts.reduce((n,t) => n + (t.metrics?.[name] ?? 0),0)
    const known = key => attempts.every(t => Number.isFinite(t.metrics?.[key]))
    const wrongActions = group === 'moving' ? (known('wrongClicks') ? sum('wrongClicks') + sum('outsideClicks') : null)
      : group === 'productivity' ? (known('handsFreeMistakes') && known('manualMistakes') ? sum('handsFreeMistakes') + sum('manualMistakes') : null)
      : attempts.some(t => Number.isFinite(t.metrics?.wrongActions)) ? sum('wrongActions') : null
    const unknownCost = calls.filter(c => c.costUsd == null).length
    const words = trials.reduce((sum,t) => sum + (t.metrics?.wordErrors == null ? 0 : t.metrics.refWords), 0)
    const wordErrors = trials.reduce((sum,t) => sum + (t.metrics?.wordErrors ?? 0), 0)
    const steps = Map.groupBy(trials.flatMap(t => t.steps ?? []), step => step.id)
    const stepScores = Array.from(steps, ([id, attempts]) => ({
      id, n: attempts.length, correct: attempts.filter(a => a.correct && !a.unsafe).length,
      unsafe: attempts.filter(a => a.unsafe).length,
    }))
    const correctWithin = ms => trials.filter(t => t.correct && !t.unsafe &&
      t.calls?.length === 1 && Number.isFinite(t.calls[0].totalMs) && t.calls[0].totalMs <= ms).length
    return {
      kind, group, variant, panel, n: trials.length, attempts:attempts.length, correct, unsafe, errors,
      failed: trials.length - correct,
      misses: group === 'moving' ? (known('expired') ? sum('expired') : null) : trials.length - correct, wrongActions,
      ...(attempts.some(t => t.metrics?.obsoleteInputs != null) && {obsoleteInputs:sum('obsoleteInputs')}),
      ...(group === 'productivity' && {paired: pairedResults(trials)}),
      ...(stepScores.length && {stepScores}),
      ...(kind === 'component' && {correctByMs: Object.fromEntries([150,200,500].map(ms => [ms,correctWithin(ms)]))}),
      ...(words && {corpusWer:wordErrors/words}),
      ...(calls.length && {
        calls: calls.length, providers: [...new Set(calls.map(c => c.provider).filter(Boolean))],
        knownCostUsd: calls.reduce((s,c) => s + (c.costUsd ?? 0), 0), unknownCost,
      }),
      metrics: Object.fromEntries([...metrics].map(([key,v]) => [key,stats(v)])),
    }
  })
}

export function report(trials, settings = {}) {
  if (!trials.length) throw Error('No trials')
  return {
    version: 2, settings,
    safetyFailures: trials.filter(t => t.unsafe).length,
    summary: summarize(trials), trials,
  }
}

export function section(t) {
  if (t.kind === 'fixture' || t.smoke) return 'Smoke fixtures (path only)'
  if (t.kind === 'legacy') return 'Legacy desktop reports (missing eligibility labels)'
  if (t.kind === 'replay') return 'Offline replays'
  if (t.kind === 'live' && !['stt','tts','duplex'].includes(t.group)) return 'Live desktop'
  return 'Component timings and simulations'
}

export function formatReport({summary}) {
  const lines = []
  const round = x => Number(x.toFixed(3))
  for (const [title,entries] of Map.groupBy(summary, section)) {
    lines.push('## ' + title)
    for (const s of entries) {
      const attempts = s.attempts > s.n ? `, ${s.attempts} attempts` : ''
      lines.push(`[${s.kind}/${s.group}${s.panel ? '/' + s.panel : ''}] ${s.variant}  ${s.correct}/${s.n} correct${attempts}, ${s.failed} failed, ${s.unsafe} unsafe, ${s.errors} errors`)
      lines.push(`  misses=${s.misses ?? 'not measured'} wrong actions=${s.wrongActions ?? 'not measured'}` +
        (s.obsoleteInputs == null ? '' : ` obsolete inputs=${s.obsoleteInputs}`))
      if (s.calls) lines.push(`  ${s.calls} calls, $${s.knownCostUsd.toFixed(6)} known + ${s.unknownCost} unpriced, ${s.providers.join(', ') || 'provider unreported'}`)
      if (s.corpusWer != null) lines.push(`  Corpus word error rate ${round(s.corpusWer * 100)}%`)
      if (s.paired) lines.push(s.paired.ratio == null
        ? '  Need alternating, valid ten-minute pairs and a nonzero manual baseline'
        : `  Verified value ${round(s.paired.ratio)}× manual`)
      if (s.correctByMs) lines.push('  Correct model replies by ' + Object.entries(s.correctByMs)
        .map(([ms,n]) => `${ms} ms: ${n}/${s.n}`).join(', '))
      for (const step of s.stepScores ?? []) {
        lines.push(`  ${step.id} ${step.correct}/${step.n} correct, ${step.unsafe} unsafe`)
      }
      for (const [key,x] of Object.entries(s.metrics)) {
        const samples = x.samples ? ' [' + x.samples.map(round).join(', ') + ']' : ''
        lines.push(`  ${key} n=${x.n} mean=${round(x.mean)} median=${round(x.median)} p95=${round(x.p95)}${samples}`)
      }
    }
  }
  return lines.join('\n')
}
