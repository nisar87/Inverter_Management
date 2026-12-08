'use strict';
// Thin OpenAI Responses API adapter. NOT verified against the live service: CI uses a fake fetch only, and the first
// real request must be an owner-approved, supervised test. Model and prices come from configuration, never defaults.
const URL = 'https://api.openai.com/v1/responses';

function createOpenAiProvider({ apiKey, model, fetchImpl = fetch, timeoutMs = 30_000, url = URL }) {
  if (!apiKey || !model) throw new Error('OpenAI provider needs a key and model');
  return {
    async complete({ system, user, maxOutputTokens }) {
      const ctl = new AbortController();
      const timer = setTimeout(() => ctl.abort(), timeoutMs);
      let res;
      try {
        res = await fetchImpl(url, {
          method: 'POST', signal: ctl.signal,
          headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` },
          // store:false keeps the summarised evidence out of provider-side stored responses.
          body: JSON.stringify({ model, instructions: system, input: user, max_output_tokens: maxOutputTokens, store: false }),
        });
      } catch (e) {
        // A dropped connection or timeout may have been processed and billed: the caller keeps the charge.
        const err = new Error('OpenAI request failed'); err.notSent = false; throw err;
      } finally { clearTimeout(timer); }
      if (!res.ok) {
        const err = new Error(`OpenAI HTTP ${res.status}`);
        // Rejected requests (bad key, bad request, rate limit) were not processed; server errors may have been.
        err.notSent = [400, 401, 403, 404, 422, 429].includes(res.status);
        throw err;
      }
      let body; try { body = await res.json(); } catch (e) { const err = new Error('Unreadable OpenAI response'); err.notSent = false; throw err; }
      const text = (Array.isArray(body.output) ? body.output : []).filter((o) => o && o.type === 'message')
        .flatMap((o) => (Array.isArray(o.content) ? o.content : [])).filter((c) => c && c.type === 'output_text' && typeof c.text === 'string')
        .map((c) => c.text).join('');
      const u = body.usage || {};
      const usage = Number.isFinite(u.input_tokens) && Number.isFinite(u.output_tokens)
        ? { inputTokens: u.input_tokens, outputTokens: u.output_tokens } : undefined;
      // An incomplete or failed response still consumed tokens; return no text so validation rejects it, but keep usage.
      return { text: body.status === 'completed' ? text : '', usage };
    },
  };
}

module.exports = { createOpenAiProvider };
