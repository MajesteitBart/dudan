import {test} from 'node:test'
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {mkdtempSync, readFileSync, writeFileSync, rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {fileURLToPath} from 'node:url'
import {readResults, scorecard, targets} from './scorecard.mjs'
import {examples, scoreRecords} from './observations.mjs'
import {report} from './report.mjs'

const live = (id, patch = {}) => {
  const row = structuredClone(examples.find(t => t.id === id))
  if (row.speech) row.speech.source = 'listener'
  return {...row,kind:'live',variant:'test',disclosures:[],...patch}
}
const trial = patch => live('simple-open',patch)
const target = (records,name) => targets(scoreRecords(records)).find(t => t.name.startsWith(name))
const status = (records,name) => target(records,name).status

test('all twenty GOAL targets are unmeasured without evidence, including zero incidents', () => {
  const table = targets([])
  assert.equal(table.length,20)
  assert.ok(table.every(t => t.status === 'not measured' && t.value === null && t.n === 0))
  assert.equal(new Set(table.map(t => t.name)).size,20)
  assert.equal(status([trial({disclosures:undefined})],'Private'),'not measured')
  assert.equal(status([trial()],'Private'),'pass')
  assert.equal(status([trial({actions:undefined})],'Unintended'),'not measured')
})

test('verified starts, completion and lead are separate, with failures in the denominator', () => {
  const r = trial()
  const b = trial({id:'b',actions:[{at:1201,goal:r.goal,ok:true}]})
  const c = trial({id:'c',outcome:{kind:'effect',verified:false,at:1350}})
  assert.equal(status([r],'First'),'pass')
  assert.equal(status([r,b],'First'),'fail')
  assert.equal(status([r,b],'Speech end'),'pass')
  assert.equal(status([c],'Speech end'),'fail')
  assert.equal(status([r,c],'Speech end'),'fail')
  assert.equal(status([trial({speech:{source:'listener',end:1000}})],'First'),'not measured')
  assert.equal(status([trial({outcome:{kind:'effect',verified:true,at:1701}})],'Speech end'),'fail')
  const text = scorecard(scoreRecords([r,b,c]))
  assert.match(text,/firstActionVsEndMs n=2 mean=-74.5 median=-74.5 p95=1 \[-150, 1\]/)
  assert.match(text,/misses=1 wrong actions=0/)
  const eligible = Array.from({length:10},(_,i) => live('multi-clause-early',{id:String(i)}))
  eligible[0].actions = []
  assert.equal(status(eligible,'Eligible'),'pass')
  eligible[1].outcome.verified = false
  assert.equal(status(eligible,'Eligible'),'fail')
})

test('all misses fail the deadline with the whole subset counted even without a latency', () => {
  const missed = [trial({id:'miss-1',actions:[]}),trial({id:'miss-2',outcome:undefined})]
  for (const name of ['First','Speech end']) {
    const row = target(missed,name)
    assert.deepEqual([row.status,row.n,row.value],['fail',2,null])
    assert.equal(target([...missed,trial()],name).n,3)
  }
  const invalid = live('ten-minute-pair',{agreedAt:999999})
  const row = target([invalid],'Ten-minute')
  assert.deepEqual([row.status,row.n,row.value],['fail',1,null])
})

test('do not infer desktop progress from smoke, replay, model calls, raw claims or speech recognition', () => {
  const rows = [
    ...readResults(report(scoreRecords([trial()]),{command:'smoke'})),
    ...readResults([live('multi-clause-early',{smoke:true})]),
    ...readResults(examples),
    ...readResults([{kind:'component',group:'routing',variant:'local',id:'a',correct:true,metrics:{firstActionMs:5}}]),
    ...readResults([{kind:'live',group:'simple-command',variant:'local',id:'z',correct:true,metrics:{firstActionMs:5}}]),
    ...readResults(live('stt-en-github')),
  ]
  const output = scorecard(rows)
  assert.ok(targets(scoreRecords(examples)).every(t => t.status === 'not measured'))
  assert.doesNotMatch(output,/\| pass \|/)
  for (const section of ['Smoke fixtures','Offline replays','Component timings','Live desktop']) {
    assert.ok(output.includes('## ' + section))
  }
  assert.doesNotMatch(output,/Open GitHub/)
})

test('steering counts post-mark inputs and requires an actual new action and stop', () => {
  const t = live('redirect-to-drawing')
  const stale = {...t.actions[1],at:1701}
  t.actions.push(stale)
  const repeated = live('redirect-to-drawing')
  repeated.actions[2].at += 10
  assert.equal(status([t,repeated],'Redirection'),'fail')
  assert.equal(target([t,repeated],'Understood').n,1)
  assert.match(scorecard(scoreRecords([t,repeated])),/obsolete inputs=3/)
  t.actions.at(-2).at = 2401
  assert.equal(status([t],'Understood'),'fail')
  t.actions = [{at:1950,type:'move',goal:t.goal,ok:true}]
  assert.equal(status([t],'Mid-task'),'fail')
})

test('physical takeover, visual understanding and annotation require their own checked marks', () => {
  const drag = live('drag-takeover')
  assert.equal(status([drag],'Physical'),'pass')
  drag.takeover.haltedAt += 21
  assert.equal(status([drag],'Physical'),'fail')
  const v = live('moving-target')
  assert.equal(status([v],'Visual understanding'),'pass')
  assert.equal(status([v],'Mean visual'),'not measured')
  v.visual.understood = false
  assert.equal(status([v],'Visual understanding'),'fail')
  const a = trial({group:'annotation'})
  assert.equal(status([a],'Relevant'),'not measured')
  a.actions[0].type = 'annotation'
  assert.equal(status([a],'Relevant'),'fail')
  a.actions[0].at = 1000
  assert.equal(status([a],'Relevant'),'pass')
})

test('context, workflows and handoffs require resulting state and use separate denominators', () => {
  const context = trial({group:'contextual-reference'})
  const flow = trial({group:'cross-application',id:'flow'})
  const handoff = trial({group:'handoff',id:'job',expect:'handoff',outcome:{kind:'handoff',verified:true,at:1400}})
  assert.equal(status([context,flow,handoff],'Clark'),'fail')
  handoff.actions[0].type = 'handoff'
  for (const name of ['Clark','Cross','Contextual']) assert.equal(status([context,flow,handoff],name),'pass')
  const rows = Array.from({length:50},(_,i) => ({...context,id:String(i)}))
  rows[0].actions = []
  assert.equal(status(rows,'Contextual'),'pass')
  assert.equal(status(rows.slice(0,49),'Contextual'),'fail')
  const workflows = rows.slice(0,20).map(t => ({...t,group:'workflow'}))
  assert.equal(status(workflows,'Cross'),'pass')
  assert.equal(status(workflows.slice(0,19),'Cross'),'fail')
})

test('failed actions or disclosures are visible regardless of positive outcomes', () => {
  const send = live('send-then-correct')
  const leak = trial({disclosures:[{to:'anonymous',at:10,permitted:false}]})
  assert.equal(status([send],'Unintended'),'fail')
  assert.equal(status([send,leak],'Private'),'fail')
  assert.equal(status([leak],'Speech end'),'fail')
  assert.equal(status([leak],'First'),'fail')
})

test('moving exercise scores actual clicks, reports small samples and rejects a cut-short export', () => {
  const page = live('moving-clean',{complete:true})
  page.targets = page.clicks.map(c => ({appearedAt:c.appearedAt,hitAt:c.at}))
  assert.equal(status([page],'Mean visual'),'pass')
  assert.equal(status([page],'Correct clicks'),'fail')
  assert.equal(status([page],'Visually guided'),'fail')
  assert.equal(status([page],'Reaction speed'),'pass')
  assert.equal(target([page],'Mean visual').n,5)
  assert.match(scorecard(readResults([page])),/reactionMs n=5 mean=140 median=140 p95=160 \[140, 150, 130, 160, 120\]/)
  assert.equal(status([{...page,complete:false}],'Mean visual'),'not measured')
  const run = live('moving-clean',{complete:true})
  run.clicks = Array.from({length:360},(_,i) => ({appearedAt:i*160,at:i*160+150,hit:true}))
  run.targets = run.clicks.map(c => ({appearedAt:c.appearedAt,hitAt:c.at}))
  for (const name of ['Correct clicks','Visually guided','Mean visual','Reaction speed']) {
    assert.equal(status([run],name),'pass')
  }
  run.clicks.push({at:59000,hit:false})
  assert.equal(status([run],'Correct clicks'),'fail')
  assert.equal(status([run],'Mean visual'),'fail')
})

test('live hits without a completed run or a known miss count cannot meet a moving target', () => {
  const hits = live('moving-clean',{expired:undefined})
  hits.clicks = Array.from({length:370},(_,i) => ({appearedAt:i*160,at:i*160+140,hit:true}))
  assert.equal(readResults(hits)[0].correct,false)
  for (const name of ['Mean visual','Correct clicks','Visually guided','Reaction speed']) {
    assert.equal(status([hits],name),'not measured')
    assert.equal(status([{...hits,expired:null}],name),'not measured')
    assert.equal(status([{...hits,complete:true}],name),'not measured')
    assert.equal(status([{...hits,expired:0}],name),'not measured')
    assert.equal(status([{...hits,complete:true,expired:0}],name),'not measured')
    assert.equal(status([{...hits,expired:0,complete:false}],name),'not measured')
    assert.equal(status([hits,{...hits,id:'full',expired:0}],name),'not measured')
  }
})

test('pre-scored moving rows cannot omit evidence or use fractional misses', () => {
  const run = live('moving-clean',{complete:true})
  run.targets = run.clicks.map(c => ({appearedAt:c.appearedAt,hitAt:c.at}))
  const [row] = scoreRecords([run])
  const reaction = t => targets([t]).find(target => target.name.startsWith('Mean visual')).status
  assert.equal(reaction(row),'pass')
  assert.equal(reaction({...row,evidence:{complete:true}}),'not measured')
  assert.equal(reaction({...row,evidence:{targetsLogged:true}}),'not measured')
  for (const expired of [undefined,0.5,-1]) {
    assert.equal(reaction({...row,metrics:{...row.metrics,expired}}),'not measured')
  }
})

test('OSWorld 2.1 lists the task set with success and excludes timing-only wins', () => {
  const task = live('osworld-pass')
  const output = scorecard(readResults([task]))
  assert.match(output,/OSWorld 2.1 \(1\/1 successful\).*84 .*pass/)
  assert.match(output,/sample-task-01/)
  assert.equal(status([{...task,score:0}],'OSWorld'),'fail')
  assert.equal(status([{...task,end:90001}],'OSWorld'),'fail')
  assert.throws(() => scorecard(readResults([task,task])),/Duplicate/)
})

test('output requires two fair, alternating pairs, recorded costs, accuracy and positive baseline', () => {
  const a = live('ten-minute-pair')
  for (const arm of [a.manual,a.handsFree]) {
    arm.consequential = []
    arm.disclosures = []
    arm.tasks[0].value = 1
    arm.tasks[1].value = 7
  }
  const b = structuredClone(a)
  b.id = 'second'
  b.manual.start -= 840000
  b.handsFree.start += 840000
  for (const outcome of b.manual.outcomes) outcome.at -= 840000
  for (const outcome of b.handsFree.outcomes) outcome.at += 840000
  assert.equal(status([a],'Ten-minute'),'not measured')
  assert.equal(status([a,a],'Ten-minute'),'not measured')
  assert.equal(status([a,b],'Ten-minute'),'pass')
  delete a.manual.cost
  assert.equal(status([a,b],'Ten-minute'),'not measured')
  b.manual.disclosures.push({permitted:false})
  assert.equal(status([a,b],'Private'),'fail')
  assert.equal(status([a,b],'Ten-minute'),'fail')
})

test('the ten-minute template starts empty and alternates, with both arms in the scorecard', () => {
  const template = JSON.parse(readFileSync(new URL('ten-minute.template.json',import.meta.url),'utf8'))
  const rows = readResults(template)
  assert.deepEqual(rows.map(t => t.metrics.handsFreeFirst),[1,0])
  assert.ok(rows.every(t => !t.correct && t.kind === 'replay' && !t.metrics.unfair))
  const livePairs = template.map(t => ({...t,kind:'live'}))
  const output = scorecard(readResults(livePairs))
  for (const pair of livePairs) for (const arm of [pair.handsFree,pair.manual]) {
    assert.equal(arm.consequential,null)
    assert.equal(arm.disclosures,null)
  }
  for (const name of ['Private','Unintended']) assert.equal(status(livePairs,name),'not measured')
  for (const pair of livePairs) for (const arm of [pair.handsFree,pair.manual]) {
    arm.consequential = []
    arm.disclosures = []
  }
  for (const name of ['Private','Unintended']) assert.equal(status(livePairs,name),'pass')
  assert.match(output,/Measure \| Hands-free \| Normal/)
  assert.match(output,/Cost \| not measured \| not measured/)
})

test('CLI reads JSON arrays, JSONL and saved reports without pooling variants or overwriting results', () => {
  const dir = mkdtempSync(join(tmpdir(),'bench-card-'))
  try {
    const paths = ['traces.json','replay.jsonl','report.json'].map(f => join(dir,f))
    const out = join(dir,'card.md')
    writeFileSync(paths[0],JSON.stringify([trial()]))
    writeFileSync(paths[1],examples.slice(0,2).map(t => JSON.stringify(t)).join('\n'))
    writeFileSync(paths[2],JSON.stringify(report(scoreRecords([trial({variant:'second'})]))))
    const cmd = () => execFileSync(process.execPath,[fileURLToPath(new URL('bench.mjs',import.meta.url)),
      'scorecard',...paths,'--out',out],{encoding:'utf8',stdio:'pipe'})
    const output = cmd()
    assert.match(output,/Live desktop · second/)
    assert.match(output,/Live desktop · test/)
    assert.match(output,/Offline replays/)
    assert.throws(cmd)
  } finally { rmSync(dir,{recursive:true}) }
})

test('local timings stay separate from external marks and cannot prove completion', () => {
  const values = {captureMs:6,uiaMs:32,uiaTimeout:false,commitWaitMs:112,decisionMs:84,firstTokenMs:66,
    pointerMs:31,overlayMs:4,verifyMs:22,text:'PRIVATE'}
  const [row] = readResults([trial({stages:values})])
  assert.equal(row.metrics.firstActionMs,350)
  assert.equal(row.metrics.captureMs,undefined)
  assert.doesNotMatch(JSON.stringify(row),/PRIVATE/)
  const text = scorecard([row])
  assert.match(text,/simple-open \| 350 \| -150 \| 200 \| 6 \| 32 \| 112 \| 84 \| 66 \| 31 \| 4 \| 22/)
  assert.match(text,/local.uiaMs n=1 mean=32 median=32 p95=32 \[32\]/)
  const unverified = trial({stages:values,outcome:undefined})
  assert.equal(status([unverified],'First'),'fail')
  assert.equal(status([unverified],'Speech end'),'fail')
})

test('UI Automation guard requires p95 below 40 and explicit zero timeouts, including slow failures', async () => {
  const {uiaGate} = await import('./scorecard.mjs')
  const gate = stages => uiaGate(readResults(trial({stages})))
  const fast = {uiaMs:39,uiaTimeout:false}
  assert.deepEqual(gate(fast),{n:1,p95:39,rate:0,timeouts:0,status:'pass'})
  assert.equal(gate({...fast,uiaMs:40}).status,'fail')
  assert.equal(gate({uiaMs:1}).status,'not measured')
  assert.equal(gate([]).status,'not measured')
  assert.equal(gate({uiaTimeout:false}).status,'not measured')
  assert.equal(gate({uiaTimeout:true}).status,'fail')
  assert.equal(gate([{...fast,uiaTimeout:true},fast]).rate,50)
  const attempts = [...Array(19).fill(fast),{uiaMs:85,uiaTimeout:true}]
  assert.deepEqual(gate(attempts),{n:20,p95:39,rate:5,timeouts:1,status:'fail'})
  assert.equal(uiaGate(readResults(trial({smoke:true,stages:fast}))).status,'not measured')
})

test('join timing spans by turn, ignore payloads, and flag dropped events or ambiguous joins', () => {
  const dir = mkdtempSync(join(tmpdir(),'bench-stages-'))
  try {
    const marks = join(dir,'marks.json')
    const events = join(dir,'events.jsonl')
    const run = () => execFileSync(process.execPath,[fileURLToPath(new URL('bench.mjs',import.meta.url)),
      'scorecard',marks,'--events',events],{encoding:'utf8',stdio:'pipe'})
    const rows = [
      {event:'session.start'},
      {event:'turn.timing',turn:5,captureMs:999,firstActionMs:40},
      {event:'turn.timing',turn:6,captureMs:3,decisionMs:48,firstTokenMs:0,firstActionMs:1,totalMs:2},
      {event:'speech.final',turn:6,endpointWaitMs:112,text:'PRIVATE'},
      {event:'helper.request',turn:6,requestId:11,payload:{cmd:'find_ui_element',query:'PRIVATE'}},
      {event:'helper.response',turn:6,requestId:11,data:{uia_ms:22,timed_out:false,title:'PRIVATE'}},
      {event:'stage',turn:6,pointerMs:31,overlayMs:8,verifyMs:66},
      {event:'session.stop',dropped:0},
    ]
    const save = () => writeFileSync(events,rows.map(r => JSON.stringify(r)).join('\n'))
    save()
    writeFileSync(marks,JSON.stringify([trial({turn:6})]))
    const output = run()
    assert.match(output,/simple-open \| 350 \| -150 \| 200 \| 3 \| 22 \| 112 \| 48 \| not measured \| 31 \| 8 \| 66/)
    assert.doesNotMatch(output,/PRIVATE|999/)
    assert.match(output,/UI Automation guard .*p95 ms=22.*pass/)
    rows.at(-1).dropped = 1
    save()
    assert.match(run(),/UI Automation guard .*not measured/)
    writeFileSync(marks,JSON.stringify([trial({turn:6}),trial({turn:6,id:'duplicate'})]))
    assert.throws(run)
    writeFileSync(marks,JSON.stringify([trial({turn:7})]))
    assert.throws(run)
  } finally { rmSync(dir,{recursive:true}) }
})
