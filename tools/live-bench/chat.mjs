// Streaming client for OpenAI-compatible chat completions, used to benchmark models for Dudan Live.
// Node 22+ built-ins only. Each call sends exactly one request: no retries and no redirects.
// Errors never carry the request, the API key or response text, so they are safe to log.

export class ChatError extends Error {
  constructor(code, message, { status = null, partial = false } = {}) {
    super(`chat ${code}: ${message}${partial ? ' (after partial output)' : ''}`);
    this.name = 'ChatError';
    this.code = code; // config | http | network | timeout | stream | incomplete
    this.status = status; // HTTP status when code is "http"
    this.partial = partial; // answer text had already arrived
  }
}

/**
 * Streams one chat completion and measures it. Times are milliseconds from just before the request.
 *
 * - firstTokenMs: first answer text arrives. Reasoning does not count.
 * - totalMs: the terminal `data: [DONE]` arrives.
 * - tokensPerSecond: decode speed. Output tokens after the first generated one, divided by the
 *   time from the first generated chunk (answer or streamed reasoning) to the last. Reasoning the
 *   provider does not stream happens before that window, so its tokens are left out. Providers
 *   that pack several tokens into the first chunk read slightly high.
 * - outputTokens, inputTokens, costUsd: from the usage chunk. `cost` is OpenRouter's.
 * - provider, model: what the response says served the request.
 * Unknown values are null.
 *
 * @param {object} options
 * @param {string} options.baseUrl API root ending in /v1, such as https://openrouter.ai/api/v1
 * @param {string} [options.apiKey] Bearer token. Omit for local servers without auth.
 * @param {string} options.model
 * @param {object} [options.provider] OpenRouter provider routing, passed through unchanged.
 * @param {object[]} options.messages
 */
export async function chat({ baseUrl, apiKey, model, provider, effort, messages, maxTokens = 256, timeoutMs = 30000, fetchImpl = fetch }) {
  const url = endpoint(baseUrl, apiKey);
  const init = {
    method: 'POST',
    redirect: 'manual',
    headers: { 'content-type': 'application/json', accept: 'text/event-stream', ...(apiKey && { authorization: `Bearer ${apiKey}` }) },
    body: JSON.stringify({ model, messages, max_tokens: maxTokens, stream: true, stream_options: { include_usage: true },
      ...(provider && { provider }), ...(effort && { reasoning: { effort } }) }),
  };

  const controller = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => { timedOut = true; controller.abort(); }, timeoutMs);
  // Settles every wait on timeout, even when fetchImpl ignores the abort signal.
  const aborted = new Promise((_, reject) => controller.signal.addEventListener('abort', reject, { once: true }));
  aborted.catch(() => {});
  const race = promise => Promise.race([promise, aborted]);

  const start = performance.now();
  const elapsed = () => performance.now() - start;
  let text = '', firstTokenMs = null, totalMs = null, firstGenerated = null, lastGenerated = null;
  let sawReasoning = false, usage = null, servedModel = null, servedBy = null;
  let response, reader, ended = false;
  const fail = (code, message, status) => new ChatError(code, message, { status, partial: text.length > 0 });

  function onEvent(event, data) {
    if (data === '[DONE]') { totalMs = elapsed(); return; }
    let chunk = null;
    try { chunk = JSON.parse(data); } catch {}
    if (event === 'error' || chunk?.error) throw fail('stream', `provider error${suffix(safeId(chunk?.error?.code, chunk?.error?.type))}`);
    if (typeof chunk !== 'object' || chunk === null) throw fail('stream', 'malformed event');
    servedModel ??= str(chunk.model);
    servedBy ??= str(chunk.provider);
    if (chunk.usage) usage = chunk.usage;
    const choice = chunk.choices?.[0];
    const delta = choice?.delta ?? {};
    const now = elapsed();
    if (str(delta.reasoning) ?? str(delta.reasoning_content)) {
      sawReasoning = true;
      firstGenerated ??= now;
      lastGenerated = now;
    }
    if (str(delta.content)) {
      text += delta.content;
      firstTokenMs ??= now;
      firstGenerated ??= now;
      lastGenerated = now;
    }
    if (choice?.finish_reason === 'error') throw fail('stream', 'provider error');
  }

  try {
    response = await race(fetchImpl(url, { ...init, signal: controller.signal }));
    if (!response.ok) {
      const detail = response.status < 400 ? 'redirect refused'
        : safeId(...await race(response.json()).then(body => [body?.error?.code, body?.error?.type], () => []));
      throw fail('http', `HTTP ${response.status}${suffix(detail)}`, response.status);
    }
    if (!response.body) throw fail('incomplete', 'empty response body');

    // Server-sent events. Bytes, lines and events can split anywhere between reads.
    reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '', event = '', data = [];
    while (totalMs === null) {
      const { value, done } = await race(reader.read());
      if (done) ended = true;
      buffer += done ? `${decoder.decode()}\n\n` : decoder.decode(value, { stream: true });
      const lines = buffer.split(/\r\n|\r(?=[^])|\n/); // a trailing \r may still pair with the next \n
      buffer = lines.pop();
      for (const line of lines) {
        if (line === '') {
          if (data.length && totalMs === null) onEvent(event, data.join('\n'));
          event = '';
          data = [];
        } else if (!line.startsWith(':')) {
          const colon = line.indexOf(':');
          const field = colon < 0 ? line : line.slice(0, colon);
          const content = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '');
          if (field === 'data') data.push(content);
          else if (field === 'event') event = content;
        }
      }
      if (done && totalMs === null) throw fail('incomplete', 'stream ended before [DONE]');
    }
  } catch (error) {
    if (error instanceof ChatError) throw error;
    throw timedOut
      ? fail('timeout', `no complete response within ${timeoutMs} ms`)
      : fail('network', `connection failed${suffix(safeId(error?.cause?.code, error?.code, error?.name))}`);
  } finally {
    clearTimeout(timer);
    if (totalMs === null) controller.abort();
    if (!ended) (reader ?? response?.body)?.cancel().catch(() => {});
  }

  const outputTokens = num(usage?.completion_tokens);
  const hiddenReasoning = sawReasoning ? 0 : num(usage?.completion_tokens_details?.reasoning_tokens) ?? 0;
  const counted = outputTokens === null ? 0 : outputTokens - hiddenReasoning - 1;
  const windowMs = lastGenerated - firstGenerated;
  return {
    text,
    firstTokenMs,
    totalMs,
    tokensPerSecond: counted > 0 && windowMs > 0 ? (counted * 1000) / windowMs : null,
    outputTokens,
    inputTokens: num(usage?.prompt_tokens),
    costUsd: num(usage?.cost),
    provider: servedBy,
    model: servedModel,
  };
}

function endpoint(baseUrl, apiKey) {
  if (!URL.canParse(baseUrl)) throw new ChatError('config', 'invalid baseUrl');
  const url = new URL(baseUrl);
  if (url.username || url.password) throw new ChatError('config', 'put credentials in apiKey, not baseUrl');
  const loopback = ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && (loopback || !apiKey))) {
    throw new ChatError('config', 'an API key needs https unless the server is on loopback');
  }
  url.pathname = `${url.pathname.replace(/\/+$/, '')}/chat/completions`;
  return url;
}

// Only short identifiers from a response or error reach a message, never free text.
function safeId(...values) {
  return values.map(value => (Number.isInteger(value) ? String(value) : value))
    .find(value => typeof value === 'string' && /^[\w.-]{1,64}$/.test(value)) ?? null;
}

const str = value => (typeof value === 'string' && value ? value : null);
const num = value => (Number.isFinite(value) ? value : null);
const suffix = detail => (detail ? ` (${detail})` : '');
