'use strict';
// Thin OpenAI Responses API adapter. NOT verified against the live service: CI uses a fake fetch only, and the first
// real request must be an owner-approved, supervised test. Request parameters follow the official API reference; whether
// a given model accepts structured outputs is unverified. Model and prices come from configuration, never defaults.
const URL = 'https://api.openai.com/v1/responses';
const MAX_BODY_BYTES = 256 * 1024;

const fail = (message, notSent) => { const e = new Error(message); e.notSent = notSent; return e; };

/** Reads at most [limit] bytes, so a hostile or broken server cannot exhaust memory. The caller's abort covers this read too. */
async function readLimited(res, limit) {
  const declared = Number(res.headers && res.headers.get && res.headers.get('content-length'));
  if (Number.isFinite(declared) && declared > limit) throw fail('OpenAI response too large', false);
  if (res.body && typeof res.body.getReader === 'function') {
    const reader = res.body.getReader(); const chunks = []; let total = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) { try { await reader.cancel(); } catch (e) { /* ignore */ } throw fail('OpenAI response too large', false); }
      chunks.push(Buffer.from(value));
    }
    return Buffer.concat(chunks).toString('utf8');
  }
  const text = await res.text();
  if (Buffer.byteLength(text, 'utf8') > limit) throw fail('OpenAI response too large', false);
  return text;
}

function createOpenAiProvider({ apiKey, model, fetchImpl = fetch, timeoutMs = 30_000, url = URL, structured = true, maxBodyBytes = MAX_BODY_BYTES }) {
  if (!apiKey || !model) throw new Error('OpenAI provider needs a key and model');
  return {
    async complete({ system, user, maxOutputTokens, schema }) {
      const ctl = new AbortController();
      // One deadline for connecting AND reading the whole body.
      const timer = setTimeout(() => ctl.abort(), timeoutMs);
      try {
        const body = { model, instructions: system, input: user, max_output_tokens: maxOutputTokens, store: false };
        if (structured && schema) body.text = { format: { type: 'json_schema', name: 'solar_report', strict: true, schema } };
        let res;
        try {
          res = await fetchImpl(url, {
            method: 'POST', signal: ctl.signal,
            headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` },
            body: JSON.stringify(body), // store:false keeps the evidence out of provider-side stored responses
          });
        } catch (e) { throw fail('OpenAI request failed', false); } // may have been processed and billed
        if (!res.ok) {
          // Rejected requests (bad key, bad request, rate limit) were not processed; server errors may have been.
          throw fail(`OpenAI HTTP ${res.status}`, [400, 401, 403, 404, 422, 429].includes(res.status));
        }
        let parsed;
        try { parsed = JSON.parse(await readLimited(res, maxBodyBytes)); }
        catch (e) { throw e && e.notSent === false && /too large/.test(e.message) ? e : fail('Unreadable OpenAI response', false); }
        const text = (Array.isArray(parsed.output) ? parsed.output : []).filter((o) => o && o.type === 'message')
          .flatMap((o) => (Array.isArray(o.content) ? o.content : [])).filter((c) => c && c.type === 'output_text' && typeof c.text === 'string')
          .map((c) => c.text).join('');
        const u = parsed.usage || {};
        const usage = Number.isInteger(u.input_tokens) && Number.isInteger(u.output_tokens)
          ? { inputTokens: u.input_tokens, outputTokens: u.output_tokens } : undefined;
        // An incomplete or failed response still consumed tokens; return no text so validation rejects it, but keep usage.
        return { text: parsed.status === 'completed' ? text : '', usage };
      } finally { clearTimeout(timer); }
    },
  };
}

module.exports = { createOpenAiProvider, readLimited, MAX_BODY_BYTES };
