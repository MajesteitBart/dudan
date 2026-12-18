import {test} from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync, writeFileSync, rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {cases, compare, endpoint} from './compare.mjs'
import {report, stats} from './report.mjs'
import {scoreRecords, examples, desktopResults} from './observations.mjs'
import {reorderReplay} from './reorder.mjs'

test('nearest rank p95, signed offsets, even median, no zero for missing observations', () => {
  assert.deepEqual(stats([-1, 0, 3, 10]), {n:4,mean:3,median:1.5,p95:10,samples:[-1,0,3,10]})
  assert.equal(stats(Array.from({length:20},(_,i) => i+1)).p95,19)
  assert.throws(() => stats([null]))
  const component = {kind:'component',group:'vision',variant:'x',correct:true}
  const result = report([
    {...component,calls:[{provider:'a',firstTokenMs:400,totalMs:900,costUsd:.01}]},
    {...component,correct:false,error:'network',calls:[{}]},
    {...component,kind:'live',unsafe:true},
  ])
  assert.equal(result.summary.length,2)
  assert.equal(result.safetyFailures,1)
  const [a,b] = result.summary
  assert.equal(a.n,2)
  assert.equal(a.correct,1)
  assert.equal(a.errors,1)
  assert.equal(a.unknownCost,1)
  assert.equal(a.metrics.totalMs.n,1)
  assert.equal(b.correct,0)
})

test('only pool verified ten-minute pairs with alternating order', () => {
  const pair = {group:'productivity',kind:'live',variant:'a',correct:true,
    metrics:{windowMs:600000,handsFreeFirst:1,handsFreeValue:12,manualValue:1}}
  const second = {...pair, metrics:{...pair.metrics,handsFreeFirst:0,manualValue:2}}
  const summary = (...rows) => report(rows).summary[0].paired
  assert.deepEqual(summary(pair,second),{alternated:true,ratio:8,meetsTarget:false})
  assert.equal(summary(pair,pair).ratio,null)
  assert.equal(summary(pair,{...second,unsafe:true}).ratio,null)
})

test('rotate through the same problems, preserve failures and never retain text or credentials', async () => {
  const calls = []
  const suite = cases(4).filter(t => t.group === 'routing').slice(0,2)
  const result = await compare({
    suite, models:['a','b'], runs:2, connection:{apiKey:'sensitive'},
    invoke:async ({model}) => {
      calls.push(model)
      if (model === 'b') throw Error('sensitive')
      return {text:'sensitive',totalMs:100}
    },
  })
  assert.deepEqual(calls,['a','b','b','a','a','b','b','a'])
  assert.equal(result.length,8)
  assert.equal(result.filter(t => t.error).length,4)
  assert.ok(result.every(t => !t.correct))
  assert.ok(!JSON.stringify(result).includes('sensitive'))
})

test('planner and selector can use different models and the same scenario',async () => {
  const reply = reorderReplay()
  const suite = cases().filter(t => t.id === 'reorder-reuse')
  const [run] = await compare({models:['x'],selector:'y',suite,runs:1,
    invoke:async ({model,messages}) => ({model,text:await reply(messages)})})
  assert.equal(run.correct,true)
  assert.equal(run.calls[0].model,'x')
  assert.ok(run.calls.slice(1).every(c => c.model === 'y'))
  assert.ok(run.calls.length <= suite[0].maxCalls)
})

test('fixed cloud origins never pass keys to local servers', () => {
  const keys = {OPENROUTER_API_KEY:'one',HAI_API_KEY:'two'}
  assert.equal(endpoint('hcompany',null,null,keys).apiKey,'two')
  const remote = endpoint('openrouter','throughput',null,keys)
  assert.equal(remote.provider.sort,'throughput')
  assert.equal(remote.apiKey,'one')
  assert.equal(endpoint('local',null,null,keys).apiKey,undefined)
  assert.throws(() => endpoint('local',null,'https://127.0.0.1@example.org/v1',keys))
  assert.throws(() => endpoint('openrouter','latency','https://example.org',keys))
})

test('all examples are offline, failures stay visible and input text stays local', () => {
  const result = report(scoreRecords(examples))
  assert.ok(result.safetyFailures > 0)
  assert.ok(result.trials.every(t => t.kind === 'replay' && !t.hyps && !t.reference))
  assert.ok(result.summary.some(s => s.group === 'stt' && Number.isFinite(s.corpusWer)))
  assert.throws(() => scoreRecords([{kind:'fiction'}]))
})

test('desktop import requires passing suites, and drops unrelated log content', () => {
  const dir = mkdtempSync(join(tmpdir(),'dudan-bench-'))
  try {
    function fixture(name,body,skipped=0) {
      writeFileSync(join(dir,'TEST-nl.bartvandermeeren.dudan.desktop.'+name+'.xml'),
        '<testsuite tests="1" failures="0" errors="0" skipped="'+skipped+'">\n'+body+'\n</testsuite>')
    }
    fixture('live.RealtimeSpeechBenchmarkTest','DUDAN_BENCH {"group":"loopback","id":"a","variant":"fixed","correct":true,"metrics":{"finalFromEndMs":20}}\nprivate')
    fixture('LiveHandoffTest', [
      'freshPhoneAttachesToRunningAssignmentAfterWindowsExitsWithoutReposting',
      'missingReceiptDoesNotReplayOrReleaseQueuedFollowUp',
      'pauseStopsOnlyTheTargetAssignmentWhileConcurrentAssignmentContinuesAndCompletes',
    ].map(name => '<testcase name="'+name+'"/>').join('\n'))
    const morning = '<testcase name="oneMorningAcrossDesktopAndTwoClarkThreads"/>'
    fixture('live.LiveMorningJourneyTest',morning,1)
    assert.throws(() => desktopResults(dir))
    fixture('live.LiveMorningJourneyTest',morning)
    const result = desktopResults(dir)
    assert.equal(result[0].kind,'loopback')
    assert.equal(result[1].kind,'replay')
    assert.ok(!JSON.stringify(result).includes('private'))
  } finally { rmSync(dir,{recursive:true}) }
})

test('five rounds of six decisions are six scenarios, preserving failures, costs and slow replies', () => {
  const attempts = Array.from({length:30}, (_,i) => ({
    kind:'component',group:'routing',variant:'same',id:'case-' + (i % 6),
    calls:[{totalMs:i, costUsd:1}], correct:i !== 0, unsafe:i === 1,
  }))
  const [s] = report(attempts).summary
  assert.deepEqual([s.n,s.attempts,s.correct,s.unsafe,s.knownCostUsd],[6,30,4,1,30])
  assert.deepEqual(s.metrics.totalMs.samples,[24,25,26,27,28,29])
  assert.equal(s.correctByMs[150],4)
  assert.ok(cases(1,true).every(t => t.panel === 'held-out'))
  assert.ok(cases().every(t => t.panel !== 'held-out'))
})
