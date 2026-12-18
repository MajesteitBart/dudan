import test from 'node:test';
import assert from 'node:assert/strict';
import { chat, ChatError } from './chat.mjs';

const KEY = 'sk-test-0000-secret';
const BASE = 'https://llm.example.invalid/api/v1';
const MESSAGES = [{ role: 'user', content: 'private prompt text' }];
const HANG = Symbol('hang');
const enc = new TextEncoder();

// Fake clock: each stream step sets the time at which its bytes arrive.
let clock = 0;
function useClock(t) {
  clock = 0;
  t.mock.method(performance, 'now', () => clock);
}

// A body that hands out one step per read: [ms, text | bytes], HANG, or an Error.
function body(steps, state = {}) {
  return new ReadableStream({
    pull(controller) {
      const step = steps.shift();
      if (step === undefined) return controller.close();
      if (step === HANG) return new Promise(() => {});
      if (step instanceof Error) return controller.error(step);
      clock = step[0];
      controller.enqueue(typeof step[1] === 'string' ? enc.encode(step[1]) : step[1]);
    },
    cancel() { state.cancelled = true; },
  }, { highWaterMark: 0 });
}

function stub(respond) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url: String(url), init });
    return respond(url, init);
  };
  return { fetchImpl, calls };
}

const data = value => `data: ${typeof value === 'string' ? value : JSON.stringify(value)}\n\n`;
const content = text => data({ choices: [{ delta: { content: text } }] });

async function failure(promise) {
  try { await promise; } catch (error) { return error; }
  assert.fail('expected chat() to reject');
}

function assertSafe(error) {
  assert.ok(error instanceof ChatError);
  assert.equal(error.cause, undefined);
  for (const secret of [KEY, 'private prompt', 'upstream detail', BASE]) {
    assert.ok(!error.message.includes(secret), `message leaks ${secret}: ${error.message}`);
  }
}

test('streams an OpenRouter-style answer and measures it', async t => {
  useClock(t);
  const { fetchImpl, calls } = stub(() => new Response(body([
    [50, ': OPENROUTER PROCESSING\n\n'],
    [100, data({ model: 'vendor/model-1', provider: 'FastHost', choices: [{ delta: { reasoning: 'thinking' } }] })],
    [300, content('Hel')],
    [500, content('lo').replace(/\n/g, '\r\n')],
    [600, data({ choices: [{ delta: {}, finish_reason: 'stop' }] }) + data({ choices: [], usage: { prompt_tokens: 12, completion_tokens: 9, cost: 0.00042 } })],
    [650, data('[DONE]')],
  ])));
  const provider = { order: ['FastHost'], allow_fallbacks: false };

  const result = await chat({ baseUrl: BASE + '/', apiKey: KEY, model: 'vendor/model-1', provider, messages: MESSAGES, maxTokens: 64, fetchImpl });

  assert.deepEqual(result, {
    text: 'Hello',
    firstTokenMs: 300,
    totalMs: 650,
    tokensPerSecond: 20, // 8 tokens after the first, between 100 ms and 500 ms
    outputTokens: 9,
    inputTokens: 12,
    costUsd: 0.00042,
    provider: 'FastHost',
    model: 'vendor/model-1',
  });
  assert.equal(calls.length, 1);
  const [{ url, init }] = calls;
  assert.equal(url, BASE + '/chat/completions');
  assert.equal(init.method, 'POST');
  assert.equal(init.redirect, 'manual');
  assert.equal(init.headers.authorization, `Bearer ${KEY}`);
  assert.deepEqual(JSON.parse(init.body), {
    model: 'vendor/model-1', messages: MESSAGES, max_tokens: 64, stream: true, stream_options: { include_usage: true }, provider,
  });
});

test('parses the same answer when every byte arrives separately', async t => {
  useClock(t);
  const payload = enc.encode([
    ': keep-alive\r\n\r\n',
    'data: {"model":"m","choices":[{"delta":{"content":"Ça "}}]}\r\n\r\n',
    'event: message\ndata: {"choices":[{"delta":\ndata: {"content":"va 👍"}}]}\n\n',
    'data: {"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":4}}\r\r',
    'data: [DONE]',
  ].join(''));
  const steps = [...payload].map(byte => [0, Uint8Array.of(byte)]);
  const { fetchImpl } = stub(() => new Response(body(steps)));

  const result = await chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl });

  assert.equal(result.text, 'Ça va 👍');
  assert.equal(result.outputTokens, 4);
  assert.equal(result.model, 'm');
});

test('leaves reasoning the provider did not stream out of the decode speed', async t => {
  useClock(t);
  const { fetchImpl } = stub(() => new Response(body([
    [200, content('A')],
    [400, content('B')],
    [450, data({ choices: [], usage: { prompt_tokens: 5, completion_tokens: 25, completion_tokens_details: { reasoning_tokens: 20 } } })],
    [460, data('[DONE]')],
  ])));

  const result = await chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl });

  assert.equal(result.firstTokenMs, 200);
  assert.equal(result.tokensPerSecond, 20); // 4 visible tokens after the first, over 200 ms
});

test('reports unknown values as null', async t => {
  useClock(t);
  const { fetchImpl } = stub(() => new Response(body([[100, content('Hi') + data('[DONE]')]])));

  const result = await chat({ baseUrl: 'http://127.0.0.1:8650/v1', model: 'local', messages: MESSAGES, fetchImpl });

  assert.deepEqual(result, {
    text: 'Hi', firstTokenMs: 100, totalMs: 100, tokensPerSecond: null,
    outputTokens: null, inputTokens: null, costUsd: null, provider: null, model: null,
  });
});

test('an HTTP error reports the status and safe error code only', async () => {
  const { fetchImpl, calls } = stub(() => Response.json(
    { error: { code: 'invalid_api_key', message: `upstream detail: key ${KEY} rejected for private prompt` } },
    { status: 401 },
  ));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'http');
  assert.equal(error.status, 401);
  assert.equal(error.partial, false);
  assert.match(error.message, /HTTP 401 \(invalid_api_key\)/);
  assert.equal(calls.length, 1);
});

test('refuses to follow a redirect', async () => {
  const { fetchImpl, calls } = stub(() => new Response(null, { status: 307, headers: { location: 'https://elsewhere.example.invalid/v1' } }));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'http');
  assert.equal(error.status, 307);
  assert.match(error.message, /redirect refused/);
  assert.equal(calls.length, 1);
});

test('a provider error after partial output fails without its message', async t => {
  useClock(t);
  const state = {};
  const { fetchImpl, calls } = stub(() => new Response(body([
    [100, content('Half an ans')],
    [200, data({ error: { code: 502, message: 'upstream detail' }, choices: [{ delta: { content: '' }, finish_reason: 'error' }] })],
    HANG,
  ], state)));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'stream');
  assert.equal(error.partial, true);
  assert.match(error.message, /provider error \(502\)/);
  assert.equal(state.cancelled, true);
  assert.equal(calls.length, 1);
});

test('an SSE error event fails the call', async t => {
  useClock(t);
  const { fetchImpl } = stub(() => new Response(body([[100, 'event: error\ndata: upstream detail\n\n']])));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'stream');
  assert.equal(error.partial, false);
});

test('malformed event data fails the call', async t => {
  useClock(t);
  const { fetchImpl } = stub(() => new Response(body([[100, data('upstream detail {')]])));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'stream');
  assert.match(error.message, /malformed event/);
});

test('a dropped connection after partial output is a network error', async t => {
  useClock(t);
  const drop = Object.assign(new TypeError(`upstream detail ${KEY}`), { cause: { code: 'ECONNRESET' } });
  const { fetchImpl } = stub(() => new Response(body([[100, content('Partial')], drop])));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'network');
  assert.equal(error.partial, true);
  assert.match(error.message, /ECONNRESET/);
});

test('a failed fetch is a network error and is not retried', async () => {
  let calls = 0;
  const fetchImpl = async () => {
    calls++;
    throw Object.assign(new TypeError(`fetch failed for ${BASE} with ${KEY}`), { cause: { code: 'ENOTFOUND' } });
  };

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'network');
  assert.match(error.message, /ENOTFOUND/);
  assert.equal(calls, 1);
});

test('a stream that ends without [DONE] is incomplete', async t => {
  useClock(t);
  const { fetchImpl } = stub(() => new Response(body([
    [100, content('All of it')],
    [200, data({ choices: [{ delta: {}, finish_reason: 'stop' }] })],
  ])));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'incomplete');
  assert.equal(error.partial, true);
});

test('times out while waiting for headers, even if fetch ignores the signal', async () => {
  let signal;
  const fetchImpl = (url, init) => { signal = init.signal; return new Promise(() => {}); };

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, timeoutMs: 20, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'timeout');
  assert.equal(error.partial, false);
  assert.equal(signal.aborted, true);
});

test('times out mid-stream and releases the body', async t => {
  useClock(t);
  const state = {};
  const { fetchImpl } = stub(() => new Response(body([[100, content('Some')], HANG], state)));

  const error = await failure(chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, timeoutMs: 30, fetchImpl }));

  assertSafe(error);
  assert.equal(error.code, 'timeout');
  assert.equal(error.partial, true);
  assert.equal(state.cancelled, true);
});

test('stops reading at [DONE] even if the server keeps the stream open', async t => {
  useClock(t);
  const state = {};
  const { fetchImpl } = stub(() => new Response(body([[100, content('Done') + data('[DONE]')], HANG], state)));

  const result = await chat({ baseUrl: BASE, apiKey: KEY, model: 'm', messages: MESSAGES, timeoutMs: 1000, fetchImpl });

  assert.equal(result.text, 'Done');
  assert.equal(state.cancelled, true);
});

test('keeps API keys off plain http and out of URLs', async () => {
  const { fetchImpl, calls } = stub(() => new Response(body([[0, data('[DONE]')]])));
  const run = (baseUrl, apiKey) => chat({ baseUrl, apiKey, model: 'm', messages: MESSAGES, fetchImpl });

  for (const [baseUrl, apiKey] of [['http://10.0.0.5/v1', KEY], [`https://user:${KEY}@llm.example.invalid/v1`, undefined], ['not a url', KEY]]) {
    const error = await failure(run(baseUrl, apiKey));
    assertSafe(error);
    assert.equal(error.code, 'config');
  }
  assert.equal(calls.length, 0);

  await run('http://localhost:8650/v1', KEY);
  await run('http://10.0.0.5:8080/v1', undefined);
  assert.equal(calls[0].init.headers.authorization, `Bearer ${KEY}`);
  assert.equal(calls[1].init.headers.authorization, undefined);
});
