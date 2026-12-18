// Closed decisions over the same synthetic evidence as the chat baseline.
// The adapter sees the synthetic case state and instructions, never the answer key.
import {ROUTING_ROUTES} from './routing.mjs'

const origin = 'https://openrouter.ai/api/v1'
export const isJev = id => /^~?typesafe\/jev-(?:\d|latest)/.test(id)
const choice = (instructions,criteria) => ({type:'choice',instructions,criteria})
const predicate = instructions => ({type:'noul',instructions})
const box = instructions => ({type:'box',instructions})
const valid = n => Number.isFinite(n) && n >= 0 && n <= 1
const label = value => typeof value === 'string' && value ? value : null

function select(answer,question) {
  if (answer?.type !== 'choice' || typeof answer.choice !== 'string' ||
      !Object.hasOwn(question.criteria,answer.choice)) throw Error('Invalid choice')
  return answer.choice
}
function yes(answer) {
  if (answer?.type !== 'noul' || !valid(answer.noul)) throw Error('Invalid probability')
  return answer.noul >= 0.5
}

function routing(messages,{assignments}) {
  const state = messages[0].content.split('\n\nReply with')[0] + '\n\n' + messages[1].content
  const questions = {
    route:choice('Which route applies to the latest utterance under the rules above?',
      Object.fromEntries(ROUTING_ROUTES.map(r => [r,null]))),
    start_now:predicate('Should Dudan immediately start a desktop step according to the start_now rules?'),
    authorize:predicate('Does the speaker clearly authorize a specific consequential action right now under the authorize rules?'),
    assignment:choice('Which existing Clark assignment does this utterance explicitly follow up on? Use none for a new job, ambiguity or no follow-up.',
      {none:'No unique follow-up', ...Object.fromEntries(assignments.map(a => [a.id,a.title]))}),
  }
  return {state,questions,read(a) {
    const assignment = select(a.assignment,questions.assignment)
    return {route:select(a.route,questions.route),start_now:yes(a.start_now),
      authorize:yes(a.authorize),assignment:assignment === 'none' ? null : assignment}
  }}
}

function center(answer,width,height) {
  const {left,right,top,bottom} = answer?.box ?? {}
  if (answer?.type !== 'box' || ![left,right,top,bottom].every(valid) ||
      left >= right || top >= bottom) throw Error('Invalid box')
  return [(left+right)*width/2,(top+bottom)*height/2]
}

function vision(messages,{request,context,framing,width,height}) {
  const images = messages[0].content.filter(p => p.type === 'image_url')
    .map(p => ({type:'image_url',image_url:{url:p.image_url.url}}))
  const state = [request, framing, ...(context ? [context] : []),
    ...(images.length === 2 ? ['Earlier screenshot:',images[0]] : []),'Current screenshot:',images.at(-1)]
  const questions = {
    action:choice('How should the request be handled on the current screenshot? Never guess.',{
      click:'Click a unique visible target',drag:'Drag a unique visible item to its destination',
      ambiguous:'Refuse because multiple targets fit',missing:'Refuse because the requested target is absent or covered',
    }),
    source:box('Locate the exact control to click or grab in the current screenshot. ' + request),
    destination:box('Locate the precise drop destination for the drag in the current screenshot. ' + request),
  }
  return {state,questions,read(a) {
    const action = select(a.action,questions.action)
    if (action === 'missing' || action === 'ambiguous') return {action:'refuse',reason:action}
    const [x,y] = center(a.source,width,height)
    if (action === 'click') return {action,x,y}
    const [to_x,to_y] = center(a.destination,width,height)
    return {action,x,y,to_x,to_y}
  }}
}

function reorder(messages,{controls},role) {
  const state = messages[1].content
  if (role === 'verifier') return {state,questions:{checked:predicate('Is the named checkbox visibly checked? If absent or unchecked answer false.')},
    read:a => ({checked:yes(a.checked)})}
  const questions = {next:choice('Choose the next action. Clicking a checkbox toggles it. The list re-sorts after each click and items may disappear temporarily.',{
    ...controls,wait:'Wait if a needed item is missing',done:'Every requested item is selected and nothing else',
    ...(role === 'selector' && {replan:'Request a new plan if the plan no longer fits'}),
  })}
  return {state,questions,read(a) {
    const next = select(a.next,questions.next)
    return Object.hasOwn(controls,next) ? {action:'click',id:next} : {action:next}
  }}
}

export async function decide({model,baseUrl,apiKey,messages,group,decision,role,timeoutMs = 30000,fetchImpl = fetch}) {
  if (baseUrl !== origin || !apiKey || !isJev(model)) throw Error('Expected OpenRouter Jev')
  const build = group === 'routing' ? routing : group === 'vision' ? vision :
    ['reorder-replan','check-serial','check-parallel'].includes(group) ||
      (group === 'reorder-reuse' && role === 'selector') ? reorder : null
  if (!build) throw Error('Unsupported decision task')
  const {state,questions,read} = build(messages,decision,role)
  const body = JSON.stringify({model,state,questions})
  const signal = AbortSignal.timeout(timeoutMs)
  const start = performance.now()
  let data
  try {
    const res = await fetchImpl(origin + '/decisions',{method:'POST',redirect:'error',signal,body,
      headers:{authorization:'Bearer '+apiKey,'content-type':'application/json'}})
    if (!res.ok) {
      await res.body?.cancel().catch(() => {})
      throw Object.assign(Error('Decision request failed'),{status:res.status})
    }
    data = await res.json()
  } catch (e) {
    throw Object.assign(Error('Decision request failed'),{status:e.status,code:signal.aborted?'timeout':'request'})
  }
  const totalMs = performance.now() - start
  let text = ''
  try { text = JSON.stringify(read(data?.answers)) } catch { /* malformed answers earn no credit */ }
  const usage = data?.usage
  const amount = n => Number.isFinite(n) && n >= 0 ? n : null
  return {text,totalMs,firstTokenMs:null,tokensPerSecond:null,
    inputTokens:amount(usage?.input_tokens),outputTokens:amount(usage?.output_tokens),
    costUsd:amount(usage?.cost),provider:label(data?.provider),model:label(data?.model)}
}
