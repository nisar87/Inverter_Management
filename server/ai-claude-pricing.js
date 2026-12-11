'use strict';
// Reviewed direct Claude Messages API standard rates, 2026-12-11.
// https://platform.claude.com/docs/en/about-claude/pricing
// https://platform.claude.com/docs/en/models/overview
// https://platform.claude.com/docs/en/build-with-claude/context-windows
// Not account-balance information. No automatic model selection, fast tier, region premium or tools.
const RATES = Object.freeze({
  'claude-sonnet-5-5': Object.freeze({ input: 2, output: 10, write5m: 2.5, write1h: 4, read: 0.1, context: 1000000 }),
  'claude-opus-5-5': Object.freeze({ input: 4, output: 20, write5m: 5, write1h: 8, read: 0.2, context: 1000000 })
});
const tok = n => Number.isSafeInteger(n) && n >= 0 && n <= 10000000;
function validUsage(u) {
  return !!u && [u.inputTokens, u.outputTokens, u.cacheCreationInputTokens, u.cacheReadInputTokens].every(tok);
}
function createClaudePricing({ model, confirmedInputUsdPerMTok, confirmedOutputUsdPerMTok, confirmedStandardPricing }) {
  if (!Object.hasOwn(RATES, model)) throw new Error('Unreviewed Claude model');
  const rate = RATES[model];
  if (confirmedStandardPricing !== true || confirmedInputUsdPerMTok !== rate.input || confirmedOutputUsdPerMTok !== rate.output)
    throw new Error('Owner must verify the current standard model price');
  return Object.freeze({
    model,
    // The count-tokens endpoint is an estimate, not a guaranteed bound. Reserve the documented context window
    // at the highest applicable input rate, plus requested output. Most calls settle far below this bound.
    reserve(maxOutputTokens) {
      if (!Number.isInteger(maxOutputTokens) || maxOutputTokens <= 0 || maxOutputTokens > 4096) throw new Error('Invalid output bound');
      return Math.ceil(rate.context * Math.max(rate.input, rate.write1h, rate.write5m, rate.read) + maxOutputTokens * rate.output);
    },
    actual(reply, maxOutputTokens) {
      const u = reply?.reportedUsage;
      if (reply?.provider !== 'anthropic' || reply?.model !== model || !validUsage(u)) return null;
      // No cache requested. Unexpected writes cannot be reconciled exactly without a TTL breakdown.
      // Preserve raw counters, charge at the conservative 1h write rate, mark an anomaly and stop.
      const microUsd = Math.ceil(u.inputTokens * rate.input + u.outputTokens * rate.output +
        u.cacheCreationInputTokens * rate.write1h + u.cacheReadInputTokens * rate.read);
      const estimated = u.cacheCreationInputTokens !== 0;
      const anomalous = estimated || u.cacheReadInputTokens !== 0 ||
        u.inputTokens + u.cacheCreationInputTokens + u.cacheReadInputTokens > rate.context || u.outputTokens > maxOutputTokens;
      return { microUsd, usage: { inputTokens:u.inputTokens, outputTokens:u.outputTokens,
        cacheCreationInputTokens:u.cacheCreationInputTokens, cacheReadInputTokens:u.cacheReadInputTokens }, anomalous, estimated };
    }
  });
}
module.exports = { createClaudePricing, RATES, validUsage };
