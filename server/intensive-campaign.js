'use strict';
// IL-02/03/04/08 foundation: a single installation-scoped, non-renewing campaign ledger.
// Reuses the existing fsynced AiBudget journal, lock, entry accounting and cache.
// Wired into the server through intensive-runtime.js. Only trusted server code may authorize, qualify observations or reserve.
const { AiBudget, validCap, monthOf } = require('./ai-budget');
const { randomUUID, createHash } = require('crypto');
const fs = require('fs');
const { writeAtomic } = require('./vault');
const { validReview,qualifiedReview,REVIEW_GRACE_MS } = require('./intensive-review');
const { validCompletion } = require('./intensive-summary');
const DAY = 86400000, SLOT = 30 * 60000, FRESH = 120000, DURATION = 25 * DAY;
const PHASES = ['household_discovery', 'battery_and_charging', 'energy_and_finance', 'advanced_decisions', 'knowledge_consolidation'];
const KINDS = new Set(['routine', 'event', 'daily']);
const REASONS = new Set(['duration_complete', 'credit_expired', 'allowance_exhausted', 'owner_stopped', 'provider_credit_unavailable', 'usage_exceeded_reservation', 'usage_unreconciled', 'insufficient_safe_reserve']);
const integer = n => Number.isSafeInteger(n) && n >= 0;
const timestamp = n => integer(n) && n <= 8640000000000000 - DURATION;
const installationId = s => typeof s === 'string' && s.length > 0 && s.length <= 160 && /^[a-zA-Z0-9._:-]+$/.test(s);
const campaignId = s => typeof s === 'string' && /^[0-9a-f-]{36}$/.test(s);
const keyOK = s => typeof s === 'string' && /^[a-zA-Z0-9:_-]{1,64}$/.test(s);
const token = n => integer(n) && n <= 10000000;
const hashOK = s => typeof s === 'string' && /^[a-f0-9]{64}$/.test(s);
const MAX_JOURNAL_BYTES = 32 * 1024 * 1024;
function journalDigest(file) {
  const s=fs.lstatSync(file);
  if(!s.isFile() || s.size>MAX_JOURNAL_BYTES || (process.platform!=='win32' && (s.mode&0o077)!==0)) throw Error('unsafe campaign journal');
  return createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}
function witnessMatches(file, guardFile) {
  try {
    const exists=fs.existsSync(file), witness=fs.existsSync(guardFile);
    if(!exists && !witness)return true; // initial setup only; owner must confirm this really is the first campaign
    if(!exists || !witness)return false;
    const s=fs.lstatSync(guardFile);
    if(!s.isFile() || s.size>200 || (process.platform!=='win32' && (s.mode&0o077)!==0))return false;
    const expected=fs.readFileSync(guardFile,'utf8').trim();
    return hashOK(expected) && journalDigest(file)===expected;
  } catch (_) { return false; }
}
const usageOK = u => u && typeof u === 'object' && !Array.isArray(u) &&
  Object.keys(u).sort().join() === 'cacheCreationInputTokens,cacheReadInputTokens,inputTokens,outputTokens' &&
  Object.values(u).every(token);

class IntensiveCampaign extends AiBudget {
  constructor({ file, installation, now = Date.now, guardFile = null }) {
    if (typeof file !== 'string' || !file || !installationId(installation)) throw new Error('Campaign requires a durable file and installation identity');
    // Base constructor replays via the overrides; their state is initialized by authorization, not overwritten here.
    super({ file, now });
    this.installation = installation;
    this.guardFile = guardFile;
    if (guardFile && (guardFile === file || !witnessMatches(file,guardFile))) this.corrupt = 'financial witness mismatch';
    this.liveQualifiedAt = null; // journal replay is evidence history, never proof of current live observation
    if (this.authorization && this.authorization.installation !== installation) this.corrupt = 'installation mismatch';
    // In-memory open reservations become unknown in AiBudget._load. Make that transition durable before accepting any
    // more work, including after repeated restarts. Never forgive a charge just because the process disappeared.
    if (this._healthy()) {
      try {
        for (const [id, v] of this.entries) if (v.status === 'unknown' && !v.uncertainDurable)
          this._append({ t: 'interrupted', id, at: this.now() });
      } catch (_) { this.fault = true; }
    }
  }

  get cap() { const a = this.authorization; return a ? a.allowanceMicroUsd - a.marginMicroUsd : 0; }
  spent() {
    let total = 0;
    for (const v of this.entries.values()) {
      if (v.status !== 'failed') total += v.status === 'settled' ? v.actual : v.reserved;
    }
    return total;
  }
  _healthy() { const n = this.now(); return !!this.lock && !this.corrupt && !this.fault && timestamp(n) && n >= (this.lastAt ?? 0); }
  checkIntegrity() {
    if (this.guardFile && ((this.authorization && (!fs.existsSync(this.file) || !fs.existsSync(this.guardFile))) ||
        !witnessMatches(this.file,this.guardFile))) this.fault = true;
    return this._healthy();
  }
  _append(e) {
    if (!this.checkIntegrity()) throw new Error('Campaign ledger unavailable');
    super._append(e);
    // Journal is durable first, then its independent local witness. A crash in between
    // fails closed on the next startup rather than refunding or replaying a paid request.
    if (this.guardFile) {
      try { writeAtomic(this.guardFile,journalDigest(this.file)+'\n'); }
      catch (_) { this.fault = true; throw new Error('Campaign financial witness unavailable'); }
    }
  }
  // Inherited mutable monthly settings are intentionally unavailable on the campaign.
  setCap() { throw new Error('Campaign allowance is immutable'); }
  resume() { throw new Error('Campaign cannot be silently resumed'); }

  _validate(e) {
    if (!timestamp(e.at) || e.at < (this.lastAt ?? 0)) return 'campaign clock';
    const a = this.authorization;
    switch (e.t) {
      case 'authorize':
        if (a || this.seq !== 0 || !installationId(e.installation) || !campaignId(e.campaignId) ||
            !validCap(e.allowanceMicroUsd) || e.allowanceMicroUsd <= 0 ||
            !validCap(e.marginMicroUsd) || e.marginMicroUsd >= e.allowanceMicroUsd ||
            !timestamp(e.creditExpiresAt) || e.creditExpiresAt <= e.at ||
            e.firstCampaignConfirmed !== true || e.eligibleCreditConfirmed !== true ||
            (e.binding !== undefined && (!hashOK(e.binding) || e.creditOnlyConfirmed !== true || typeof e.returnOpenAi !== 'boolean')))
          return 'invalid campaign authorization';
        return null;
      case 'start':
        return a && this.startedAt === undefined && !this.stopReason && e.at < a.creditExpiresAt &&
          timestamp(e.observedAt) && e.observedAt <= e.at && e.at - e.observedAt <= FRESH ? null : 'invalid campaign start';
      case 'observe':
        return this.startedAt !== undefined && !this.stopReason && e.at < this.deadline() &&
          timestamp(e.observedAt) && e.observedAt <= e.at && e.at - e.observedAt <= FRESH &&
          e.observedAt >= this.startedAt && Number.isInteger(e.slot) && e.slot === Math.floor((e.observedAt - this.startedAt) / SLOT) &&
          !this.slots.has(e.slot) ? null : 'invalid observation';
      case 'review':
        return a && this.startedAt!==undefined && validReview(e.review) && e.review.from===this.startedAt+(e.review.day-1)*DAY &&
          e.review.to<=Math.min(this.deadline(),this.stopReasonAt??e.at) && e.review.asOf===e.at &&
          !this.dailyReviews.has(e.review.day) ? null : 'invalid daily review';
      case 'review_refresh': {
        const r=e.review,prior=this.dailyReviews?.get(r?.day);
        // Preserve the original in the journal. Permit one qualified replacement
        // before any paid daily reservation, while still within the grace period.
        return a && validReview(r) && prior && this.canRefreshReview(prior,e.at) &&
          r.from===prior.from && r.to===prior.to && r.asOf===e.at &&
          qualifiedReview(r) &&
          ['pairedMinutes','loadMinutes','pvMinutes','batteryMinutes','chargeMinutes','dischargeMinutes']
            .every(k=>r[k]>=prior[k]) ? null : 'invalid daily review refresh';
      }
      case 'final_summary':
        return !this.finalSummary && validCompletion(e.summary,this,e.at) ? null : 'invalid completion summary';
      case 'archive_restore':
        return a && !this.archivalOnly && !this._open() && integer(e.sourceSeq) && e.sourceSeq>0 &&
          hashOK(e.sourceHash) ? null : 'invalid archive restore';
      case 'stop':
        return a && !this.stopReason && REASONS.has(e.reason) ? null : 'invalid campaign stop';
      case 'finish':
        return this.stopReason && this.completedAt === undefined && !this._open() ? null : 'invalid campaign finish';
      case 'interrupted': {
        const v = this.entries.get(e.id);
        return v && ['open', 'unknown'].includes(v.status) && !v.uncertainDurable ? null : 'invalid recovery record';
      }
      case 'reserve':
        if (!a || this.startedAt === undefined || this.stopReason || this.suspended || e.at >= this.deadline() ||
            !keyOK(e.key) || !KINDS.has(e.kind) || this.keys.has(e.key) || this._open() ||
            !integer(e.microUsd) || this.spent() + e.microUsd > this.cap || e.month !== monthOf(e.at))
          return 'invalid campaign reservation';
        return super._validate(e);
      case 'settle': {
        const v = this.entries.get(e.id);
        if (!a || !v || !integer(e.actualMicroUsd) || (e.usage !== null && !usageOK(e.usage)) ||
            (e.usage === null && e.actualMicroUsd !== v.reserved) || (e.anomaly !== undefined && typeof e.anomaly !== 'boolean') ||
            (e.report !== undefined && (!e.report || typeof e.report !== 'object' || Array.isArray(e.report))))
          return 'invalid campaign settlement';
        return super._validate(e);
      }
      case 'fail':
      case 'suspend':
        return a ? super._validate(e) : 'campaign not authorized';
      default: return 'unsupported campaign record';
    }
  }

  _apply(e) {
    if (e.t === 'authorize') {
      this.authorization = { installation: e.installation, campaignId: e.campaignId, allowanceMicroUsd: e.allowanceMicroUsd,
        marginMicroUsd: e.marginMicroUsd, creditExpiresAt: e.creditExpiresAt, authorizedAt: e.at,
        binding: e.binding ?? null, returnOpenAi: e.returnOpenAi === true };
      this.slots = new Set(); this.dailyAttempts = new Set(); this.dailyReviews=new Map();
    } else if (e.t === 'start') {
      this.startedAt = e.at; this.lastQualifiedAt = e.observedAt; this.slots.add(0);
    } else if (e.t === 'observe') {
      this.slots.add(e.slot); this.lastQualifiedAt = Math.max(this.lastQualifiedAt ?? 0, e.observedAt);
    } else if(e.t==='review'||e.t==='review_refresh') this.dailyReviews.set(e.review.day,e.review);
    else if(e.t==='final_summary')this.finalSummary=e.summary;
    else if(e.t==='archive_restore')this.archivalOnly=true;
    else if (e.t === 'stop') { this.stopReason = e.reason; this.stopReasonAt = e.at; }
    else if (e.t === 'finish') this.completedAt = e.at;
    else if (e.t === 'interrupted') {
      const v = this.entries.get(e.id); v.status = 'unknown'; v.uncertainDurable = true;
    } else {
      super._apply(e);
      if (e.t === 'reserve') {
        const v = this.entries.get(e.id); v.kind = e.kind; v.at = e.at;
        this.lastAttemptAt = e.at;
        if (e.kind === 'routine') this.lastRoutineAt = e.at;
        if (e.kind === 'event') this.lastEventAt=e.at;
        if (e.kind === 'daily') this.dailyAttempts.add(Math.floor((e.at - this.startedAt) / DAY));
      } else if (e.t === 'fail' && e.charged) this.entries.get(e.id).uncertainDurable = true;
      else if (e.t === 'settle') {
        const v = this.entries.get(e.id); v.usage = e.usage; v.anomaly = e.anomaly === true; v.uncertainDurable = false;
        // Atomic result and cost: there is no gap between recording a paid response and the cache entry.
        if (e.report !== undefined) this.reports.set(v.key, e.report);
        if (!this.stopReason && (e.actualMicroUsd > v.reserved || e.usage === null || e.anomaly === true)) {
          this.stopReason = e.actualMicroUsd > v.reserved ? 'usage_exceeded_reservation' : 'usage_unreconciled';
          this.stopReasonAt = e.at;
        }
      }
    }
    this.lastAt = e.at;
  }

  /** Only an authenticated owner/admin action may call this, never startup or a phone request. Missing financial
   * state is indistinguishable from a new installation here: a human must confirm this really is its first campaign.
   * If previously started, restore its original journal (no empty-ledger restart). */
  authorize({ ownerAuthorized, firstCampaignConfirmed, eligibleCreditConfirmed, allowanceMicroUsd, marginMicroUsd, creditExpiresAt,
    binding, creditOnlyConfirmed, returnOpenAi }) {
    if (ownerAuthorized !== true || firstCampaignConfirmed !== true || eligibleCreditConfirmed !== true)
      throw new Error('Explicit owner and eligible credit confirmation required');
    this._append({ t: 'authorize', at: this.now(), installation: this.installation, campaignId: randomUUID(),
      allowanceMicroUsd, marginMicroUsd, creditExpiresAt, firstCampaignConfirmed, eligibleCreditConfirmed,
      ...(binding === undefined ? {} : { binding, creditOnlyConfirmed, returnOpenAi }) });
    return this.status();
  }

  deadline() {
    return Math.min(this.authorization?.creditExpiresAt ?? Infinity,
      this.startedAt === undefined ? Infinity : this.startedAt + DURATION);
  }
  _open() { return [...this.entries.values()].some(v => v.status === 'open'); }

  /** Must be called from the authenticated server-side real-telemetry path, not with phone-supplied flags.
   * Counts distinct half-hour buckets containing a qualified observation, NOT minutes of continuous coverage. */
  observe({ atMs, real, qualified, authoritative } = {}) {
    if (!this._healthy() || !this.authorization || this.stopReason || this.archivalOnly) return false;
    this.refresh();
    const n = this.now();
    if (this.stopReason || real !== true || qualified !== true || authoritative !== true || !timestamp(atMs) ||
        atMs > n || n - atMs > FRESH) return false;
    if (this.startedAt === undefined) {
      this._append({ t: 'start', at: n, observedAt: atMs }); this.liveQualifiedAt = atMs; return true;
    }
    if (atMs < this.startedAt) return false;
    const slot = Math.floor((atMs - this.startedAt) / SLOT);
    if (!this.slots.has(slot)) this._append({ t: 'observe', at: n, observedAt: atMs, slot });
    else this.lastQualifiedAt = Math.max(this.lastQualifiedAt ?? 0, atMs);
    this.liveQualifiedAt = Math.max(this.liveQualifiedAt ?? 0, atMs);
    return true;
  }

  canRefreshReview(prior,at=this.now()){
    return !!prior&&!qualifiedReview(prior)&&!this.finalSummary&&!this.archivalOnly&&!this.stopReason&&
      !this.dailyAttempts?.has(prior.day)&&at>=prior.to&&at>prior.asOf&&
      at<=prior.to+REVIEW_GRACE_MS&&at<this.deadline();
  }

  recordReview(review) {
    const prior=this.dailyReviews?.get(review.day);
    if(prior){
      if(this.canRefreshReview(prior,review.asOf)&&qualifiedReview(review)&&
        ['pairedMinutes','loadMinutes','pvMinutes','batteryMinutes','chargeMinutes','dischargeMinutes']
          .every(k=>review[k]>=prior[k])){
        this._append({t:'review_refresh',at:review.asOf,review});return review;
      }
      return prior;
    }
    if(this.finalSummary||this.archivalOnly)return null;
    this._append({t:'review',at:review.asOf,review});return review;
  }

  markArchiveRestore(sourceSeq,sourceHash){
    if(this.archivalOnly)throw Error('financial archive already marked');
    this._append({t:'archive_restore',at:this.now(),sourceSeq,sourceHash});
  }

  recordFinalSummary(summary){
    if(this.finalSummary)return this.finalSummary;
    this._append({t:'final_summary',at:summary.asOf,summary});return summary;
  }

  stop(reason) {
    if (!this.authorization) throw new Error('No campaign');
    if (!this.stopReason) this._append({ t: 'stop', at: this.now(), reason });
    this.refresh();
  }

  /** Stop dispatch immediately; wait for live requests to settle. Unknown post-crash outcomes remain reserved. */
  refresh() {
    if (!this._healthy() || !this.authorization || this.archivalOnly) return;
    const n = this.now();
    if (!this.stopReason) {
      const end = this.startedAt === undefined ? Infinity : this.startedAt + DURATION;
      const credit = this.authorization.creditExpiresAt;
      const reason = n >= Math.min(end, credit) ? (end <= credit ? 'duration_complete' : 'credit_expired') :
        (!this._open() && this.remaining() === 0 ? 'allowance_exhausted' : null);
      if (reason) this._append({ t: 'stop', at: n, reason });
    }
    if (this.stopReason && this.completedAt === undefined && !this._open()) this._append({ t: 'finish', at: n });
  }

  reserve(key, microUsd, { kind = 'routine' } = {}) {
    const no = reason => ({ ok: false, reason });
    if (!this._healthy()) return no('campaign_ledger_unavailable');
    if(this.archivalOnly)return no('archive_only');
    if (!keyOK(key) || !integer(microUsd) || microUsd <= 0 || !KINDS.has(kind)) return no('invalid');
    this.refresh();
    if (this.reports.has(key)) return { ok: false, reason: 'cached', report: this.reports.get(key) };
    const owner = this.keys.get(key);
    if (owner) {
      const s = this.entries.get(owner).status;
      return no(s === 'open' ? 'in_flight' : s === 'unknown' ? 'unknown_outcome' : 'already_attempted');
    }
    if (!this.authorization) return no('campaign_not_authorized');
    if (this.stopReason || this.suspended) return no('campaign_stopped');
    if (this.startedAt === undefined) return no('awaiting_observation');
    const n = this.now();
    if (this.liveQualifiedAt === null || n < this.liveQualifiedAt || n - this.liveQualifiedAt > FRESH) return no('stale_observation');
    if (this._open()) return no('in_flight');
    if (n - (this.lastAttemptAt ?? -Infinity) < 60000) return no('rate_limited');
    if (kind === 'routine' && n - (this.lastRoutineAt ?? -Infinity) < SLOT) return no('routine_cooldown');
    if(kind==='event' && n-(this.lastEventAt??-Infinity)<5*60000)return no('event_cooldown');
    if (kind === 'daily' && this.dailyAttempts.has(Math.floor((n - this.startedAt) / DAY))) return no('daily_already_attempted');
    if (microUsd > this.remaining()) return no('over_cap');
    // Leave time for the bounded provider deadline to finish before expiry, including a small dispatch margin.
    if (this.deadline() - n <= 125000) return no('campaign_deadline_near');
    const id = 'r' + (this.seq + 1);
    this._append({ t: 'reserve', n: this.seq + 1, id, key, month: monthOf(n), microUsd, at: n, kind });
    return { ok: true, id };
  }

  /** The production advisor has a fixed reviewed reservation bound. No smaller unreviewed request may be tried.
   * An in-flight request may free its unused reservation; do not terminate while it is open. */
  completeIfUnfundable(minimumMicroUsd) {
    if (!this._healthy() || !integer(minimumMicroUsd) || minimumMicroUsd <= 0) return false;
    this.refresh();
    if (!this.authorization || this.startedAt === undefined || this.stopReason || this._open() || this.remaining() >= minimumMicroUsd) return false;
    this.stop('insufficient_safe_reserve');
    return true;
  }

  /** Call only with reconciled provider pricing and actual raw counters. Missing counters conservatively stop the campaign
   * and keep the full reservation. The caller must not turn a missing report into a zero-dollar settlement. */
  settle(id, actualMicroUsd, report, usage = null, anomaly = false) {
    const v = this.entries.get(id);
    if (!v || v.status === 'settled') return;
    if (usage !== null && !usageOK(usage)) throw new Error('Invalid token accounting');
    if (usage === null) actualMicroUsd = v.reserved;
    this._append({ t: 'settle', id, actualMicroUsd, usage, anomaly: anomaly === true, ...(report === undefined ? {} : { report }), at: this.now() });
    this.refresh();
  }

  fail(id, charged) {
    super.fail(id, charged);
    this.refresh();
  }

  status() {
    this.refresh();
    const n = this.now(), a = this.authorization;
    const elapsed = this.startedAt === undefined ? 0 : Math.max(0, Math.min(DURATION, Math.min(this.deadline(), this.stopReasonAt ?? n) - this.startedAt));
    const day = this.startedAt === undefined ? 0 : Math.min(25, Math.floor(elapsed / DAY) + 1);
    const entries = [...this.entries.values()];
    const observedSlots = this.slots?.size ?? 0;
    return {
      state: !this._healthy() || this.archivalOnly ? 'reconciliation_required' : !a ? 'not_authorized' :
        this.completedAt !== undefined ? 'complete' : this.stopReason ? 'finishing' : this.suspended ? 'suspended' :
        this.startedAt === undefined ? 'awaiting_observation' : 'active',
      campaignId: a?.campaignId ?? null, authorizedAt: a?.authorizedAt ?? null, startedAt: this.startedAt ?? null,
      plannedEndAt: this.startedAt === undefined ? null : this.startedAt + DURATION,
      creditExpiresAt: a?.creditExpiresAt ?? null, completedAt: this.completedAt ?? null,
      completionReason: this.stopReason ?? null, day, daysCompleted: Math.floor(elapsed / DAY),
      phase: day ? PHASES[Math.min(4, Math.floor((day - 1) / 5))] : null,
      observedSlots, possibleSlots: this.startedAt === undefined ? 0 : Math.min(1200, Math.floor(elapsed / SLOT) + 1),
      allowanceMicroUsd: a?.allowanceMicroUsd ?? 0, marginMicroUsd: a?.marginMicroUsd ?? 0,
      consumedMicroUsd: entries.filter(v => v.status === 'settled').reduce((s, v) => s + v.actual, 0),
      reservedMicroUsd: entries.filter(v => ['open', 'unknown'].includes(v.status)).reduce((s, v) => s + v.reserved, 0),
      remainingMicroUsd: this.remaining(), attempts: entries.length, settled: entries.filter(v => v.status === 'settled').length,
      dailyReviews:this.dailyReviews?.size??0, dailyAnalyses:[...this.reports.values()].filter(v=>v.reviewDay!==undefined&&!v.validationHold).length,
      responses: this.reports.size, usableResponses: [...this.reports.values()].filter(v => !v.validationHold).length,
      heldResponses: [...this.reports.values()].filter(v => !!v.validationHold).length, uncertain: entries.filter(v => v.status === 'unknown' || (v.status === 'settled' && (v.usage === null || v.anomaly))).length
    };
  }
}
module.exports = { IntensiveCampaign, DAY, SLOT, FRESH, DURATION, PHASES };
