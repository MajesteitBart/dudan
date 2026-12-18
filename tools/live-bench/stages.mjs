// Numeric diagnostics only. No raw fields, text, file paths or helper payloads leave this adapter.
import {readFileSync} from 'node:fs'

export const stageNames = ['captureMs','uiaMs','commitWaitMs','decisionMs','firstTokenMs','pointerMs','overlayMs','verifyMs']
const valid = n => Number.isFinite(n) && n >= 0
const uiaCommands = new Set(['list_ui_elements','find_ui_element','validate_ui_element'])

function sample(row) {
  const values = {}
  for (const key of stageNames) {
    if (valid(row?.[key])) values[key] = row[key]
  }
  if (typeof row?.uiaTimeout === 'boolean') values.uiaTimeout = row.uiaTimeout
  return values
}

export function stages(input) {
  return (Array.isArray(input) ? input : [input]).map(sample).filter(s => Object.keys(s).length)
}

function fromEvents(events) {
  const requests = new Map()
  const samples = []
  for (const event of events) {
    const {requestId, data} = event
    if (event.event === 'helper.request' && uiaCommands.has(event.payload?.cmd)) {
      requests.set(requestId,event.payload.cmd)
    } else if (event.event === 'helper.response' || event.event === 'helper.interrupted') {
      const cmd = requests.get(requestId)
      requests.delete(requestId)
      if (!cmd && !valid(data?.uia_ms)) continue
      const timeout = data?.timed_out ?? (data?.reason === 'timed_out' || event.cause === 'TimeoutCancellationException'
        ? true : cmd === 'validate_ui_element' && event.ok === true ? false : undefined)
      samples.push({uiaMs:data?.uia_ms,uiaTimeout:timeout})
    } else if (event.event === 'speech.final') {
      samples.push({commitWaitMs:event.commitWaitMs ?? event.endpointWaitMs})
    } else if (event.event === 'turn.timing') {
      const timing = sample(event)
      // SixClockSample uses zero for unavailable measurements.
      for (const key of ['captureMs','decisionMs','firstTokenMs']) if (timing[key] === 0) delete timing[key]
      samples.push(timing)
    } else if (event.event === 'stage' || !event.event) {
      samples.push(sample(event))
    }
  }
  // An unmatched, interrupted or malformed UIA call is missing data, never a fast success.
  const incomplete = requests.size > 0 || samples.some(s => 'uiaMs' in s && !valid(s.uiaMs) && s.uiaTimeout !== true)
  return {stages:stages(samples), incomplete}
}

// Exactly one session per join. Refuse ambiguous turns rather than pairing by text, wall time or row order.
export function pairEvents(rows, file) {
  const events = readFileSync(file,'utf8').replace(/^\uFEFF/,'').split(/\r?\n/).filter(s => s.trim()).map(s => JSON.parse(s))
  const starts = events.filter(e => e?.event === 'session.start')
  const stops = events.filter(e => e?.event === 'session.stop')
  if (starts.length > 1 || stops.length > 1) throw Error('Expected one timing session')
  const interrupted = (starts.length && !stops.length) || stops.some(e => e.dropped !== 0)
  const turns = Map.groupBy(events.filter(e => Number.isSafeInteger(e?.turn)),e => e.turn)
  const used = new Set()
  const joined = rows.map(row => {
    if (row.turn == null) return row
    if (used.has(row.turn) || row.stages?.length) throw Error('Ambiguous turn or duplicate timing source')
    if (!turns.has(row.turn)) throw Error('No matching trace turn')
    used.add(row.turn)
    const result = fromEvents(turns.get(row.turn))
    return {...row,stages:result.stages,stageIncomplete:!!interrupted || result.incomplete}
  })
  if (!used.size) throw Error('Expected external observations with integer turn labels')
  return joined
}
