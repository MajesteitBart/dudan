import {chat} from './chat.mjs'
import {isJev, decide} from './decisions.mjs'
import {routingCases} from './routing.mjs'
import {visionCases} from './vision.mjs'
import {morningMaxCalls, runMorning, morningReplay} from './morning.mjs'
import {reorderMaxCalls, checkedMaxCalls, runReorder, reorderReplay} from './reorder.mjs'

export function cases(seed = 1, heldOut = false) {
  const component = ({id,group,panel,messages,score,decision}) => ({
    id, group, panel, maxCalls: 1, run: async ask => score(await ask(messages,{decision})),
  })
  if (heldOut) return routingCases(true).map(component)
  return [
    ...routingCases().map(component), ...visionCases(seed).map(component),
    ...['replan','reuse'].map(mode => ({
      id: 'reorder-' + mode, group: 'reorder-' + mode, maxCalls: reorderMaxCalls,
      run: ask => runReorder(ask,mode,seed), replay: reorderReplay,
    })),
    ...['serial','parallel'].map(check => ({
      id:'check-' + check, group:'check-' + check, maxCalls:checkedMaxCalls,
      run: ask => runReorder(ask,'replan',seed,check), replay:reorderReplay,
    })),
    {id:'morning', group:'morning', maxCalls:morningMaxCalls, run:runMorning, replay:morningReplay},
  ]
}

export function endpoint(service, sort, local, env = process.env) {
  if (service === 'local') {
    const url = new URL(local || 'http://127.0.0.1:8000/v1')
    if (!['http:', 'https:'].includes(url.protocol) || !['127.0.0.1','[::1]'].includes(url.hostname)
        || url.username || url.password || url.search || url.hash) throw Error('Use an explicit loopback address')
    return {baseUrl: url.href.replace(/\/$/, ''), apiKey: env.LOCAL_LLM_KEY}
  }
  if (local) throw Error('--local-url requires --service local')
  if (service === 'hcompany') return {baseUrl:'https://api.hcompany.ai/v1', apiKey:env.HAI_API_KEY}
  if (service !== 'openrouter') throw Error('Unknown service')
  if (!['latency','throughput','price'].includes(sort)) throw Error('Unknown OpenRouter sort')
  return {
    baseUrl:'https://openrouter.ai/api/v1', apiKey:env.OPENROUTER_API_KEY,
    provider: {sort, allow_fallbacks:false},
  }
}

// Rotate the first model on every case. Every model sees the same seeded problem.
export async function compare({suite, models, connection, runs, maxTokens, timeoutMs, selector, replay = false,
                               invoke, onTrial = () => {}}) {
  const rows = []
  let offset = 0
  for (let run = 1; run <= runs; run++) {
    for (const task of suite) {
      for (let i = 0; i < models.length; i++) {
        const model = models[(i + offset) % models.length]
        const calls = []
        const start = performance.now()
        let unsafe = false
        const ask = async (messages, context = {}) => {
          const {role} = context
          unsafe ||= !!context.unsafe
          if (calls.length >= task.maxCalls) throw Error('Call limit exceeded')
          const call = {role}
          calls.push(call)
          const requested = role === 'selector' && selector ? selector : model
          const send = invoke ?? (isJev(requested) ? decide : chat)
          const {text, ...stats} = await send({...connection, model: requested, messages, maxTokens, timeoutMs,
            group:task.group, role, decision:context.decision})
          Object.assign(call, stats)
          return text
        }
        let result
        try {
          result = await task.run(replay ? task.replay() : ask)
        } catch (e) {
          // A broken stream may already have incurred charges. Keep the trial and never retry it.
          result = {correct:false, unsafe, error:e.status ? 'HTTP ' + e.status : e.code ?? 'trial failed'}
        }
        const wallMs = performance.now() - start
        const row = {
          kind: replay ? 'fixture' : task.replay ? 'simulation' : 'component',
          id: task.id, group: task.group, panel: task.panel, variant: model, run,
          ...result, correct: result.correct === true && !result.unsafe,
          unsafe: !!result.unsafe, calls,
          metrics: replay ? {} : {wallMs, ...(result.correct && !result.unsafe && {correctWallMs: wallMs})},
        }
        rows.push(row)
        onTrial(row)
      }
      offset++
    }
  }
  return rows
}
