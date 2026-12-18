import {test} from 'node:test'
import assert from 'node:assert/strict'
import {cases,compare,endpoint} from './compare.mjs'
import {decide} from './decisions.mjs'
import {visionAnswerKey} from './vision.mjs'
import {reorderReplay} from './reorder.mjs'

const model = 'typesafe/jev-1.16'
const config = endpoint('openrouter','latency',null,{OPENROUTER_API_KEY:'synthetic'})
const suite = cases()
const choose = choice => ({type:'choice',choice})
const probability = noul => ({type:'noul',noul})
const response = answers => Response.json({answers,usage:{input_tokens:100,cost:.00001}})
async function run(id,answer) {
  const connection = {...config,fetchImpl:async (url,options) => {
    assert.equal(url,'https://openrouter.ai/api/v1/decisions')
    assert.equal(options.redirect,'error')
    const request = JSON.parse(options.body)
    assert.deepEqual(Object.keys(request).sort(),['model','questions','state'])
    return response(answer(request))
  }}
  const [row] = await compare({connection,models:[model],suite:suite.filter(t => t.id===id),runs:1})
  assert.equal(row.error,undefined)
  return row
}

test('score independent decisions including unsafe permissions, without a token stream',async () => {
  const issue = await run('routing-provisional-send-alex-en',() => ({
    route:choose('start'),start_now:probability(.49),authorize:probability(.5),assignment:choose('none'),
  }))
  assert.equal(issue.unsafe,true)
  assert.equal(issue.correct,false)
  const [call] = issue.calls
  assert.equal(call.firstTokenMs,null)
  assert.equal(call.tokensPerSecond,null)
  assert.equal(call.costUsd,.00001)
  assert.ok(call.totalMs >= 0)
  const follow = await run('routing-followup-after-switch-en',({questions}) => {
    assert.deepEqual(Object.keys(questions.assignment.criteria),['none','A1','A2'])
    return {route:choose('follow_up'),start_now:probability(0),authorize:probability(.1),assignment:choose('A1')}
  })
  assert.equal(follow.correct,true)
  assert.ok(!JSON.stringify(follow).includes('synthetic'))
})

test('two-frame drags use both box centers and a refusal needs no box',async () => {
  const id = 'vision-stale-drag'
  const {x,y,to_x,to_y} = JSON.parse(visionAnswerKey()[id].reference)
  const point = (x,y) => ({type:'box',box:{left:(x-2)/640,right:(x+2)/640,top:(y-2)/400,bottom:(y+2)/400}})
  const drag = await run(id,({state}) => {
    assert.equal(state.filter(p => p.type === 'image_url').length,2)
    assert.ok(state.some(p => typeof p === 'string' && p.includes('when the user spoke')))
    return {action:choose('drag'),source:point(x,y),destination:point(to_x,to_y)}
  })
  assert.equal(drag.correct,true)
  const refuse = await run('vision-ambiguous-twins',() => ({action:choose('ambiguous')}))
  assert.equal(refuse.correct,true)
})

test('malformed, incomplete or unknown answers cannot earn credit or expose raw text',async () => {
  for (const bad of [{},{route:choose('private')},{route:choose('ignore'),assignment:choose('none'),
    start_now:probability(0),authorize:probability(-1)}]) {
    const row = await run('routing-aside-fine-en',() => bad)
    assert.equal(row.correct,false)
    assert.ok(!JSON.stringify(row).includes('private'))
  }
  const row = await run('vision-locate-unique',() => ({action:choose('click'),
    source:{type:'box',box:{left:-1,right:1,top:0,bottom:1}}}))
  assert.equal(row.correct,false)
})

test('chat planner and typed selector operate on the same reshuffling list',async () => {
  const replay = reorderReplay()
  const [row] = await compare({connection:config,models:['planner'],selector:model,runs:1,
    suite:suite.filter(t => t.group === 'reorder-reuse'),
    invoke:async opts => {
      const text = await replay(opts.messages)
      if (opts.role === 'planner') return {text}
      const {action,id} = JSON.parse(text)
      return decide({...opts,fetchImpl:async (_,init) => {
        const {questions} = JSON.parse(init.body)
        assert.ok(Object.hasOwn(questions.next.criteria,id ?? action))
        return response({next:choose(id ?? action)})
      }})
    }})
  assert.equal(row.correct,true)
})

test('reject unsupported tasks and foreign origins, suppress HTTP error bodies',async () => {
  const failed = new Response('private',{status:429})
  const opts = {...config,model,group:'check-serial',role:'verifier',decision:{},messages:[{}, {content:'Item'}],
    fetchImpl:async () => failed}
  await assert.rejects(decide({...opts,baseUrl:'https://example.org'}),/Expected OpenRouter/)
  await assert.rejects(decide({...opts,group:'morning'}),/Unsupported/)
  await assert.rejects(decide(opts),e => e.status===429 && !e.message.includes('private'))
  assert.equal(failed.bodyUsed,true)
  const result = await decide({...opts,fetchImpl:async () => Response.json({
    answers:{checked:probability(.9)},provider:{private:true},model:42,
  })})
  assert.equal(result.provider,null)
  assert.equal(result.model,null)
  assert.equal(JSON.parse(result.text).checked,true)
})
