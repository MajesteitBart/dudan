import {parseArgs} from 'node:util'
import {readFileSync, writeFileSync, existsSync, accessSync, constants} from 'node:fs'
import {dirname} from 'node:path'
import {cases, compare, endpoint} from './compare.mjs'
import {isJev} from './decisions.mjs'
import {report, formatReport} from './report.mjs'
import {desktopResults, examples, scoreRecords} from './observations.mjs'
import {readFile, scorecard} from './scorecard.mjs'
import {pairEvents} from './stages.mjs'

const usage = `node tools/live-bench/bench.mjs <command>
  list                       list synthetic tasks and maximum calls
  list/run --held-out        reserved routing tasks only, for final runs
  list/run --case steering   distinct steering tasks within routing
  smoke                      run deterministic conversation and planning fixtures
  examples                   print synthetic observation records as JSON
  score <file.json>          score a local array of observations
  scorecard [files...]       GOAL table from JSON or JSONL results (offline)
  scorecard marks.json --events events.jsonl   match local stage timings by turn
  desktop                    import the three Gradle test suites
  run --service NAME --model ID [--model ID ...] [--case ID_OR_GROUP ...]
      [--seed 1] [--runs 1] [--sort latency|throughput|price] [--effort none|low|medium|high]
      [--selector MODEL]     use a different model for live control selection in reorder-reuse
      [--tokens 256] [--timeout 30000] [--local-url http://127.0.0.1:8000/v1]
      [--execute]            dry run unless explicitly enabled
  Services: openrouter, hcompany, local. Only run uses the network.
  Add --out FILE to save the complete report to a new file.`

function positive(s, name) {
  const x = Number(s)
  if (!Number.isSafeInteger(x) || x < 1) throw Error('Expected positive integer for ' + name)
  return x
}

async function main() {
  const string = {type:'string'}
  const many = {type:'string',multiple:true,default:[]}
  const {values:v, positionals:[command, file, ...extra]} = parseArgs({
    options: {service:string, model:many, case:many, 'local-url':string, runs:string,
      seed:string, tokens:string, timeout:string, sort:string, effort:string, selector:string,
      out:string, events:string, execute:{type:'boolean'}, 'held-out':{type:'boolean'}},
    allowPositionals:true,
  })
  if (!command || command === 'help') return console.log(usage)
  if (v.events && (command !== 'scorecard' || !file || extra.length)) throw Error('Use --events with one scorecard marks file')
  if (command === 'scorecard' && !v.execute) {
    const rows = (file ? [file,...extra] : []).flatMap(readFile)
    const trials = v.events ? pairEvents(rows,v.events) : rows
    const table = scorecard(trials)
    if (v.out) writeFileSync(v.out,table+'\n',{flag:'wx'})
    console.log(table)
    if (trials.some(t => t.error || t.unsafe || t.details?.includes('manual:unsafe'))) process.exitCode = 1
    return
  }
  if (extra.length || (file && command !== 'score') || (v.execute && command !== 'run')) throw Error(usage)
  if (v.out && existsSync(v.out)) throw Error('Output already exists. Choose a new file.')
  if (v.out) accessSync(dirname(v.out), constants.W_OK)
  if (command === 'examples') {
    const data = JSON.stringify(examples,null,2)
    if (v.out) return writeFileSync(v.out,data+'\n',{flag:'wx'})
    return console.log(data)
  }
  const settings = {command, at:new Date().toISOString(), node:process.version, platform:process.platform}
  let trials
  if (command === 'score' && file) {
    trials = scoreRecords(JSON.parse(readFileSync(file,'utf8').replace(/^\uFEFF/,'')))
  } else if (command === 'desktop') {
    trials = desktopResults()
  } else if (['list','run','smoke'].includes(command)) {
    const seed = positive(v.seed ?? 1, 'seed')
    const heldOut = v['held-out'] ?? false
    if (heldOut && command === 'smoke') throw Error('Held-out tasks are reserved for final runs')
    const tasks = cases(seed,heldOut)
    const matches = (t,s) => t.id === s || t.group === s || t.panel === s
    if (v.case.some(s => !tasks.some(t => matches(t,s)))) throw Error('Unknown case. Use list to inspect IDs.')
    const suite = tasks.filter(t => (!v.case.length || v.case.some(s => matches(t,s))) &&
      (command !== 'smoke' || t.replay))
    if (command === 'list') return suite.forEach(t => console.log(t.id, t.group, t.maxCalls))
    const replay = command === 'smoke'
    const models = replay ? ['script'] : v.model
    if (!models.length || models.some(m => !m.trim()) || new Set(models).size !== models.length) {
      throw Error('Specify distinct --model IDs')
    }
    const runs = positive(v.runs ?? 1, 'runs')
    const maxTokens = positive(v.tokens ?? 256, 'tokens')
    const timeoutMs = positive(v.timeout ?? 30000, 'timeout')
    const sort = v.sort ?? 'latency'
    if ((v.sort || v.effort) && v.service !== 'openrouter') throw Error('--sort and --effort require OpenRouter')
    const connection = replay ? null : endpoint(v.service,sort,v['local-url'])
    const maxCalls = suite.reduce((n,t) => n + t.maxCalls,0) * models.length * runs
    if (v.effort && connection) connection.effort = v.effort
    if (v.selector && !suite.some(t => t.id === 'reorder-reuse')) throw Error('--selector requires reorder-reuse')
    Object.assign(settings,{seed,models,runs,heldOut,tasks:suite.map(t => t.id),service:v.service,sort:connection?.provider?.sort,
      effort:v.effort,selector:v.selector,maxTokens,timeoutMs})
    if (!replay) {
      if ((models.some(isJev) || isJev(v.selector)) && v.service !== 'openrouter') throw Error('Jev requires OpenRouter')
      if (models.some(isJev) && suite.some(t => ['morning','reorder-reuse'].includes(t.group))) {
        throw Error('Jev cannot write plans or run the morning. Use --case routing --case vision --case reorder-replan, or use Jev as --selector with a chat planner.')
      }
      console.error(`${suite.length} tasks × ${runs} runs × ${models.length} models, at most ${maxCalls} requests (${maxTokens} output tokens per chat call)`)
      if (!v.execute) return console.error('Dry run. Add --execute to send synthetic requests.')
      if (v.service !== 'local' && !connection.apiKey) throw Error('Missing API key for ' + v.service)
    }
    trials = await compare({suite,models,runs,maxTokens,timeoutMs,connection,replay,selector:v.selector,
      onTrial(t) { console.error(t.run,t.variant,t.id,t.error || (t.unsafe ? 'unsafe' : t.correct ? 'ok' : 'miss')) },
    })
  } else throw Error(usage)
  const result = report(trials, settings)
  if (v.out) writeFileSync(v.out,JSON.stringify(result,null,2)+'\n',{flag:'wx'})
  console.log(formatReport(result))
  if (trials.some(t => t.error || t.unsafe || (command === 'smoke' && !t.correct))) process.exitCode = 1
}
main().catch(e => { console.error(e instanceof SyntaxError ? 'Malformed JSON' : e.message); process.exitCode = 2 })
