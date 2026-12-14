'use strict';
// IL-01 foundation. No production wiring: the campaign's durable authorization and cost gate must precede this provider.
// No tools, caching, streaming, redirects or automatic retries. Every potentially billed dispatch needs its own reservation.
const { readLimited } = require('./ai-openai');
const { PRINCIPLES } = require('./ai-advisor');
const URL = 'https://api.anthropic.com/v1/messages';
const MAX_REQUEST_BYTES = 64 * 1024, MAX_RESPONSE_BYTES = 256 * 1024;
const MAX_OUTPUT_TOKENS = 4096;
const fail = (code, notSent, extra = {}) => Object.assign(new Error(code), { notSent, ...extra });

/** Adapt the existing contract, not the accepted response: Anthropic does not support maxLength/maxItems or open objects.
 * All original constraints remain enforced by parseConsultation/parseConsultation2/parseReport/parseAnswer.
 */
function claudeSchema(schema) {
  if (!schema || typeof schema !== 'object' || Array.isArray(schema)) throw fail('invalid_schema', true);
  // consult-2's values object depends on its principle. Enumerate the existing allowlisted shapes exactly.
  const copy = JSON.parse(JSON.stringify(schema));
  if (copy.properties?.schema?.enum?.[0] === 'consult-2') {
    const proposals = copy.properties.proposals;
    if (!proposals?.items?.properties?.values) throw fail('invalid_consult_schema', true);
    const original = proposals.items;
    proposals.items = { anyOf: Object.entries(PRINCIPLES).map(([principle, bounds]) => ({
      type: 'object', additionalProperties: false, required: ['principle', 'values', 'appliesWhen'],
      properties: { principle: { type: 'string', enum: [principle] },
        values: { type: 'object', additionalProperties: false, required: Object.keys(bounds),
          properties: Object.fromEntries(Object.keys(bounds).map(k => [k, { type: 'number' }])) },
        appliesWhen: original.properties.appliesWhen }
    })) };
  }
  function visit(node) {
    const out = {};
    for (const [k, v] of Object.entries(node)) {
      if (['minLength', 'maxLength', 'maxItems', 'minimum', 'maximum', 'multipleOf'].includes(k)) continue;
      if (k === 'minItems' && v !== 0 && v !== 1) continue;
      if (k === 'properties') out[k] = Object.fromEntries(Object.entries(v).map(([name, child]) => [name, visit(child)]));
      else if (k === 'items') out[k] = visit(v);
      else if (k === 'anyOf') out[k] = v.map(visit);
      else out[k] = v;
    }
    if (out.type === 'object' && (!out.properties || out.additionalProperties !== false))
      throw fail('open_object_schema', true);
    if (Array.isArray(out.type)) {
      const { type, enum: choices, ...rest } = out;
      return { anyOf: type.map(t => ({
        ...rest, type: t,
        ...(choices ? { enum: choices.filter(v => t === 'null' ? v === null : typeof v === t) } : {})
      })) };
    }
    return out;
  }
  return visit(copy);
}

const token = n => Number.isSafeInteger(n) && n >= 0 && n <= 10_000_000;
function parseUsage(u) {
  if (!u || !token(u.input_tokens) || !token(u.output_tokens)) return undefined;
  const write = u.cache_creation_input_tokens ?? 0, read = u.cache_read_input_tokens ?? 0;
  if (!token(write) || !token(read)) return undefined;
  return { inputTokens: u.input_tokens, outputTokens: u.output_tokens,
    cacheCreationInputTokens: write, cacheReadInputTokens: read };
}

function createClaudeProvider({ apiKey, model, fetchImpl = fetch, timeoutMs = 60_000, now = Date.now,
  maxBodyBytes = MAX_RESPONSE_BYTES }) {
  if (typeof apiKey !== 'string' || !apiKey.trim() || typeof model !== 'string' ||
      !/^claude-[a-z0-9-]{1,100}$/.test(model) || !Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 120_000 ||
      !Number.isInteger(maxBodyBytes) || maxBodyBytes < 1 || maxBodyBytes > MAX_RESPONSE_BYTES)
    throw fail('invalid_claude_configuration', true);
  let retryAt = 0;
  return {
    async complete({ system, user, maxOutputTokens, schema, signal }) {
      if (signal?.aborted) throw fail('cancelled_before_dispatch', true);
      if (now() < retryAt) throw fail('provider_backoff', true, { retryAt });
      if (typeof system !== 'string' || typeof user !== 'string' || !Number.isInteger(maxOutputTokens) ||
          maxOutputTokens < 1 || maxOutputTokens > MAX_OUTPUT_TOKENS) throw fail('invalid_request', true);
      const format = claudeSchema(schema);
      const body = JSON.stringify({ model, system, messages: [{ role: 'user', content: user }],
        max_tokens: maxOutputTokens, output_config: { format: { type: 'json_schema', schema: format } } });
      if (Buffer.byteLength(body, 'utf8') > MAX_REQUEST_BYTES) throw fail('request_too_large', true);
      const ctl = new AbortController(), abort = () => ctl.abort();
      signal?.addEventListener('abort', abort, { once: true });
      const timer = setTimeout(abort, timeoutMs);
      try {
        if (signal?.aborted) throw fail('cancelled_before_dispatch', true);
        let res;
        try {
          res = await fetchImpl(URL, { method: 'POST', redirect: 'error', signal: ctl.signal,
            headers: { 'content-type': 'application/json', 'x-api-key': apiKey, 'anthropic-version': '2023-06-01' }, body });
        } catch (_) { throw fail('claude_transport_error', false); }
        if (!res.ok) {
          let spendLimit = false;
          if (res.status === 429 || res.status === 529) {
            const h = res.headers?.get?.('retry-after');
            const seconds = h && /^\d+$/.test(h) ? Number(h) : 60;
            retryAt = now() + Math.max(1, Number.isSafeInteger(seconds) && seconds <= 86400 ? seconds : 86400) * 1000;
          }
          try {
            const error = JSON.parse(await readLimited(res, maxBodyBytes));
            spendLimit = error?.error?.details?.error_code === 'enforced_spend_limit_reached';
            // Official subscriber-credit exhaustion message (never returned or logged).
            spendLimit ||= typeof error?.error?.message === 'string' && /credit balance is too low|credit balance too low/i.test(error.error.message);
          } catch (_) { /* No provider error text enters logs or the caller. */ }
          // Conservative until the campaign reconciles; no automatic repeat after any dispatched attempt.
          throw fail('claude_http_error', false, { statusCode: res.status, retryAt, spendLimit });
        }
        let response;
        try { response = JSON.parse(await readLimited(res, maxBodyBytes)); }
        catch (_) { throw fail('claude_invalid_response', false); }
        if (!response || response.type !== 'message') throw fail('claude_invalid_response', false);
        const reportedUsage = parseUsage(response.usage);
        const actualModel = typeof response.model === 'string' && /^claude-[a-z0-9-]{1,100}$/.test(response.model) ? response.model : null;
        // No cache requested. If a future service unexpectedly reports cache charges, require provider-specific
        // reconciliation; do not expose the old two-counter accounting as though it were exact.
        const usage = reportedUsage && reportedUsage.cacheCreationInputTokens === 0 && reportedUsage.cacheReadInputTokens === 0
          ? { inputTokens: reportedUsage.inputTokens, outputTokens: reportedUsage.outputTokens } : undefined;
        const content = Array.isArray(response.content) ? response.content : [];
        const textBlocks = content.filter(c => c?.type === 'text' && typeof c.text === 'string');
        const unexpected = content.some(c => !['text', 'thinking', 'redacted_thinking'].includes(c?.type));
        let text = '';
        if (response.stop_reason === 'end_turn' && actualModel && textBlocks.length === 1 && !unexpected) {
          try { const value = JSON.parse(textBlocks[0].text); if (value && typeof value === 'object' && !Array.isArray(value)) text = textBlocks[0].text; }
          catch (_) { /* Invalid structured output still costs money. */ }
        }
        return { text, usage, reportedUsage, provider: 'anthropic', model: actualModel, stopReason: typeof response.stop_reason === 'string' ? response.stop_reason.slice(0, 30) : null, blockTypes: content.map(c => String(c?.type).slice(0, 20)).slice(0, 8) };
      } finally { clearTimeout(timer); signal?.removeEventListener('abort', abort); }
    }
  };
}
module.exports = { createClaudeProvider, claudeSchema, parseUsage, MAX_REQUEST_BYTES, MAX_OUTPUT_TOKENS };
