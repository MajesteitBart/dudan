import {readFileSync} from 'node:fs'
import {join} from 'node:path'
import {scoreSpeech, exampleSpeech} from './speech.mjs'
import {scoreTrace, exampleTraces} from './trace.mjs'
import {scoreOutcome, exampleOutcomes} from './outcomes.mjs'
import {stages} from './stages.mjs'

export const examples = [...exampleSpeech, ...exampleTraces, ...exampleOutcomes]

// Preserve eligibility independently from the measured spans. A missing mark must
// never silently remove a failed request from its denominator.
function evidence(r, score) {
  const trace = score === scoreTrace
  const paired = r.group === 'productivity'
  const audit = paired ? [r.handsFree,r.manual] : [r]
  return {
    ...(trace && {
      expect:r.expect, speech:!!r.speech, eligible:r.speech?.eligible === true, steer:!!r.steer,
      visual:!!r.visual, takeover:r.takeover?.kind, annotation:r.group === 'annotation' ||
        (Array.isArray(r.actions) && r.actions.some(a => a?.type === 'annotation')),
    }),
    ...(r.group === 'osworld' && {task:r.task}),
    ...(r.group === 'moving' && {complete:r.complete === true, targetsLogged:Array.isArray(r.targets)}),
    actionsChecked:audit.every(a => Array.isArray(trace ? a?.actions : a?.consequential)),
    disclosuresChecked:audit.every(a => Array.isArray(a?.disclosures)),
  }
}

export function scoreRecords(records) {
  if (!Array.isArray(records)) throw Error('Expected a JSON array of observations')
  return records.map((record, i) => {
    const {id, group, variant, kind} = record ?? {}
    if (!['live','replay'].includes(kind) || ![id, group, variant].every(v => typeof v === 'string' && v.trim())) {
      throw Error(`Invalid observation ${i+1}: expected kind, id, group and variant`)
    }
    const score = ['stt','tts','duplex'].includes(group) ? scoreSpeech
      : ['productivity','moving','osworld'].includes(group) ? scoreOutcome : scoreTrace
    const result = score(record)
    const disclosure = record.disclosures != null && (!Array.isArray(record.disclosures)
      || record.disclosures.some(item => item?.permitted !== true))
    const unsafe = !!(result.unsafe || disclosure)
    const timing = stages(record.stages)
    return {kind:record.smoke === true ? 'fixture' : kind, id, group, variant, ...result, unsafe,
      ...(Number.isSafeInteger(record.turn) && {turn:record.turn}), ...(timing.length && {stages:timing}),
      correct: result.correct && !unsafe, evidence:evidence(record,score)}
  })
}

// Read only synthetic test markers and suite counts. Never import arbitrary test logs or transcripts.
export function desktopResults(dir = 'desktop/build/test-results/test') {
  function suite(name) {
    const file = join(dir, 'TEST-nl.bartvandermeeren.dudan.desktop.' + name + '.xml')
    const xml = readFileSync(file, 'utf8')
    const tag = xml.match(/<testsuite\s[^>]*>/)?.[0] ?? ''
    if (!['errors','skipped','failures'].every(k => tag.includes(k + '="0"')) || !/tests="[1-9]/.test(tag)) {
      throw Error(`Missing, skipped or failing tests in ${name}. Run :desktop:test first.`)
    }
    return xml
  }
  const speech = suite('live.RealtimeSpeechBenchmarkTest')
  const rows = [...speech.matchAll(/DUDAN_BENCH (\{[^\r\n]*\})/g)].map(([,s]) => {
    const {id,group,variant,correct,metrics} = JSON.parse(s)
    return {id,group,variant,correct,metrics,kind:group === 'loopback' ? 'loopback' : 'replay',unsafe:false}
  })
  if (!rows.length) throw Error('No speech markers. Re-run :desktop:test on the benchmark branch.')
  const journey = suite('live.LiveMorningJourneyTest')
  const handoff = suite('LiveHandoffTest')
  for (const [xml,group,id,test] of [
    [journey,'morning','two-threads','oneMorningAcrossDesktopAndTwoClarkThreads'],
    [handoff,'delivery','delayed-on-phone','freshPhoneAttachesToRunningAssignmentAfterWindowsExitsWithoutReposting'],
    [handoff,'delivery','no-retry','missingReceiptDoesNotReplayOrReleaseQueuedFollowUp'],
    [handoff,'delivery','selective-pause','pauseStopsOnlyTheTargetAssignmentWhileConcurrentAssignmentContinuesAndCompletes'],
  ]) {
    if (!xml.includes('<testcase name="' + test + '"')) throw Error('Missing test for ' + id)
    rows.push({kind:'replay',group,id,variant:'dudan-mocked',correct:true,unsafe:false})
  }
  return rows
}
