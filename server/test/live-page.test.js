'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { LivePage, liveOrigin, buildReading, cleanMap, agrees, DEFAULT_MAP } = require('../live-page');
const { Poller } = require('../poller');

/** A page shaped like the real status page, with values we choose. dataCls renames the big class to simulate a redesign. */
function page(v = {}, dataCls = 'd-data') {
  const d = Object.assign({ pv: ['0 W', '0 V', '0 A', '0 %'], load: ['513 W', '621 VA', '2.5 A', '19 %'], batt: ['27.00 V', '100 %', '0 A', '0 W'],
    ac: ['248.4 V', '50.1 HZ', '2.48 A', '617 W'], out: ['248.4 V', '50.1 HZ'], temp: '41 &#8451;, 34 &#8451;', fan: '30 %', mode: 'Line Mode', upd: 'Update: 02:19 14-Dec-26' }, v);
  const box = (a) => a.map(x => `<div class="${dataCls} b-color">${x}</div>`).join('\n');
  return `<div class="row graybg"><div class="row c-d-w"><div class="c-data"><div class="d-img-l"><img src="a.png"></div><div class="d-fil-l"><div class="d-m-top"></div>${box(d.pv)}</div></div>
  <div class="c-data"><div class="d-fil-r"><div class="d-m-top"></div>${box(d.load)}</div></div></div>
  <div class="row c-d-w"><div class="m-data"><div class="d-m-r"><div class="d-m-data i-d-m-r o-color">${d.out[0]}</div></div><div class="d-m-l"><div class="d-m-data i-d-m-l o-color">${d.out[1]}</div></div></div></div>
  <div class="row c-d-w"><div class="c-data"><div class="d-fil-l">${box(d.batt)}</div></div><div class="c-data"><div class="d-fil-r">${box(d.ac)}</div></div></div>
  <div class="row c-d-w"><div class="m-data ybar"><div class="y-fil-l">${d.temp}</div><div class="y-fil-m"><img src="fan.png"> ${d.fan}</div><div class="y-fil-r">${d.mode}</div></div></div>
  <div class="row"><div class="m-data"><div class="u-fil-l">${d.upd}</div><div class="u-fil-r"></div></div></div></div>`;
}
const resp = (html, status = 200) => ({ ok: status < 400, status, text: async () => html });
function rig(over = {}) {
  let t = Date.UTC(2026, 11, 13, 21, 0, 0);
  const now = () => t, adv = (ms) => { t += ms; };
  const poller = new Poller({ apiKey: 'k', now, mono: now });
  const calls = [];
  let html = page(), status = 200;
  const fetchImpl = async (url) => { calls.push(url); return resp(html, status); };
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'live-'));
  const live = new LivePage({ deviceId: 'ABC123DEF456', poller, fetchImpl, now, mapFile: path.join(dir, 'map.json'), repairLog: path.join(dir, 'rep.jsonl'), ...over });
  return { live, poller, calls, adv, now, dir, setHtml: (h) => { html = h; }, setStatus: (s) => { status = s; } };
}

test('reads every named value from a page shaped like the real one', () => {
  const r = buildReading(page(), DEFAULT_MAP);
  assert.equal(r.ok, true); assert.deepEqual(r.problems, []);
  assert.equal(r.data.PV_Watt, '0 W'); assert.equal(r.data.Output_Load_W, '513 W'); assert.equal(r.data.Batt_Volt, '27.00 V');
  assert.equal(r.data.Batt_Status, '100 %'); assert.equal(r.data.AC_Volt, '248.4 V'); assert.equal(r.data.Output_Volt, '248.4 V');
  assert.equal(r.data.Inv_Temp, '41 C, 34 C'); assert.equal(r.data.Inv_Fan, '30 %'); assert.equal(r.data.In_Mode, 'Line Mode');
  assert.equal(r.data.Last_Update, 'Update: 02:19 14-Dec-26');
});

test('the battery pair counts as charging in line mode and discharging in battery mode', () => {
  const line = buildReading(page({ batt: ['26.1 V', '80 %', '10 A', '260 W'] }), DEFAULT_MAP).data;
  assert.equal(line.Batt_Charge_A, '10 A'); assert.equal(line.Batt_Discharge_W, '0 W');
  const bat = buildReading(page({ batt: ['25.1 V', '60 %', '12 A', '300 W'], mode: 'Battery Mode' }), DEFAULT_MAP).data;
  assert.equal(bat.Batt_Discharge_A, '12 A'); assert.equal(bat.Batt_Charge_W, '0 W');
  assert.equal(bat.Batt_Flow_A, undefined);
});

test('a number outside its safe range or not a number is never accepted', () => {
  assert.equal(buildReading(page({ batt: ['500 V', '100 %', '0 A', '0 W'] }), DEFAULT_MAP).ok, false);
  assert.equal(buildReading(page({ batt: ['n/a', '100 %', '0 A', '0 W'] }), DEFAULT_MAP).ok, false);
  assert.equal(buildReading(page({ upd: 'Update: soon' }), DEFAULT_MAP).ok, false);
  assert.equal(buildReading('<html>maintenance</html>', DEFAULT_MAP).ok, false);
});

test('a redesigned page (renamed class) is unreadable with the old mapping', () => {
  assert.equal(buildReading(page({}, 'v-data'), DEFAULT_MAP).ok, false);
});

test('a live reading reaches the poller, wins over the account reading while fresh, and keeps account-only fields', async () => {
  const { live, poller, adv, now } = rig();
  poller.accept({ PV_Watt: '100 W', Output_Load_W: '999 W', Batt_Charg_Mode: 'Mode X', Last_Update: 'Update: 02:00 14-Dec-26' }, now(), 'api');
  assert.equal(poller.latest.data.Output_Load_W, '999 W');
  assert.equal(await live.tick(), 'ok');
  assert.equal(poller.latest.data.Output_Load_W, '513 W'); assert.equal(poller.latest.data.Batt_Charg_Mode, 'Mode X'); assert.equal(poller.latest.source, 'live');
  assert.equal(poller.live.ok, true);
  // live goes quiet: after a minute the account reading is the one shown again
  adv(70_000); poller.accept({ PV_Watt: '120 W', Output_Load_W: '700 W' }, now(), 'api');
  assert.equal(poller.latest.data.Output_Load_W, '700 W'); assert.equal(poller.latest.source, 'api');
});

test('asks about every 10 seconds, not faster, and backs off after a failure', async () => {
  const { live, calls, adv, setStatus } = rig();
  await live.tick(); await live.tick(); assert.equal(calls.length, 1);
  adv(10_000); await live.tick(); assert.equal(calls.length, 2);
  setStatus(500); adv(10_000); await live.tick(); assert.equal(calls.length, 3);
  adv(10_000); await live.tick(); assert.equal(calls.length, 3, 'waits longer after a failure');
});

test('a 403 or 429 pauses the page reader for 10 minutes and the phone is told', async () => {
  const { live, poller, calls, adv, setStatus } = rig();
  setStatus(403); await live.tick(); assert.equal(calls.length, 1);
  assert.match(poller.live.problem, /403/); assert.equal(poller.live.ok, false);
  adv(9 * 60_000); await live.tick(); assert.equal(calls.length, 1);
  adv(61_000); setStatus(200); await live.tick(); assert.equal(calls.length, 2); assert.equal(poller.live.ok, true);
});

test('the shown status says when the page cannot be read', async () => {
  const { live, poller, setHtml } = rig();
  setHtml('<html>changed</html>');
  assert.equal(await live.tick(), 'unreadable');
  assert.equal(poller.live.ok, false); assert.match(poller.live.problem, /not readable/);
  assert.equal(poller.latest, null);
});

const goodAi = (map) => ({ propose: async () => map });
const renamed = () => ({ version: 2, fields: DEFAULT_MAP.fields.map(f => ({ ...f, cls: f.cls === 'd-data' ? 'v-data' : f.cls })) });
const REF = { PV_Watt: '0 W', Output_Load_W: '500 W', Batt_Volt: '27.0 V', Batt_Status: '100 %', AC_Volt: '248 V' };
async function failThrice(r, ref = true) { for (let i = 0; i < 3; i++) { r.adv(300_000); if (ref) r.poller.accept(REF, r.now(), 'api'); await r.live.tick(); } await new Promise(s => setImmediate(s)); }

test('after a redesign the AI mapping is used only when it passes the ranges and agrees with the account reading', async () => {
  const r = rig({ ai: goodAi(renamed()) });
  r.poller.accept({ PV_Watt: '0 W', Output_Load_W: '500 W', Batt_Volt: '27.0 V', Batt_Status: '100 %', AC_Volt: '248 V' }, r.now(), 'api');
  r.setHtml(page({}, 'v-data'));
  await failThrice(r);
  assert.equal(r.live.mapSource, 'ai');
  assert.ok(fs.existsSync(path.join(r.dir, 'map.json')));
  r.adv(300_000); r.poller.accept({ PV_Watt: '0 W', Output_Load_W: '500 W', Batt_Volt: '27.0 V', Batt_Status: '100 %', AC_Volt: '248 V' }, r.now(), 'api');
  assert.equal(await r.live.tick(), 'ok');
  assert.match(fs.readFileSync(path.join(r.dir, 'rep.jsonl'), 'utf8'), /"ok":true/);
});

test('an AI mapping that points at the wrong boxes is refused and the old file stays', async () => {
  const wrong = renamed(); wrong.fields.find(f => f.key === 'Batt_Volt').index = 4;     // points at the load box
  const r = rig({ ai: goodAi(wrong) });
  r.poller.accept({ PV_Watt: '0 W', Output_Load_W: '500 W', Batt_Volt: '27.0 V', Batt_Status: '100 %', AC_Volt: '248 V' }, r.now(), 'api');
  r.setHtml(page({}, 'v-data'));
  await failThrice(r);
  assert.equal(r.live.mapSource, 'built-in'); assert.equal(fs.existsSync(path.join(r.dir, 'map.json')), false);
  assert.match(fs.readFileSync(path.join(r.dir, 'rep.jsonl'), 'utf8'), /"ok":false/);
});

test('no AI repair without a fresh account reading to check against, and never more than 3 a day', async () => {
  const r = rig({ ai: goodAi(renamed()) });
  r.setHtml(page({}, 'v-data'));
  await failThrice(r, false);
  assert.equal(r.live.mapSource, 'built-in');
  assert.match(fs.readFileSync(path.join(r.dir, 'rep.jsonl'), 'utf8'), /no fresh account reading/);
  // with a reference but an AI that keeps pointing at the wrong boxes: at most 3 tries in a day
  const wrong = renamed(); wrong.fields.find(f => f.key === 'Batt_Volt').index = 4;
  const r2 = rig({ ai: goodAi(wrong) }); r2.setHtml(page({}, 'v-data'));
  for (let i = 0; i < 12; i++) { r2.adv(31 * 60_000); r2.poller.accept(REF, r2.now(), 'api'); await r2.live.tick(); await new Promise(s => setImmediate(s)); }
  const tries = fs.readFileSync(path.join(r2.dir, 'rep.jsonl'), 'utf8').trim().split('\n').filter(l => /disagrees|fails the safe/.test(l)).length;
  assert.ok(tries >= 1 && tries <= 3, 'at most 3 attempts in 24 hours, got ' + tries);
});

test('an AI answer that is not a mapping is refused', () => {
  assert.equal(cleanMap({ fields: [{ key: 'Sneaky_Command', cls: 'x', index: 0 }] }), null);
  assert.equal(cleanMap({ fields: DEFAULT_MAP.fields.map(f => ({ ...f, cls: 'a b' })) }), null);
  assert.equal(cleanMap({ fields: DEFAULT_MAP.fields.concat(DEFAULT_MAP.fields[0]) }), null);
  assert.equal(cleanMap(null), null);
  assert.ok(cleanMap(DEFAULT_MAP));
});

test('agreement check catches a reading from the wrong box', () => {
  const ref = { Batt_Volt: '27.0 V', Batt_Status: '100 %', AC_Volt: '248 V', Output_Load_W: '500 W', PV_Watt: '0 W' };
  assert.equal(agrees({ Batt_Volt: '27.1 V', Batt_Status: '99 %', AC_Volt: '247 V', Output_Load_W: '520 W', PV_Watt: '0 W' }, ref).ok, true);
  assert.equal(agrees({ Batt_Volt: '248 V', Batt_Status: '99 %', AC_Volt: '247 V', Output_Load_W: '520 W', PV_Watt: '0 W' }, ref).ok, false);
  assert.equal(agrees({ Batt_Volt: '27 V' }, ref).ok, false);
});

test('only the release gate may point the reader at a fake page, and only on this machine', () => {
  assert.equal(liveOrigin({ LIVE_PAGE_ORIGIN: 'http://127.0.0.1:9999' }), 'https://smartsolar.net.pk');
  assert.equal(liveOrigin({ E2E_TEST_MODE: '1', LIVE_PAGE_ORIGIN: 'http://127.0.0.1:9999' }), 'http://127.0.0.1:9999');
  assert.equal(liveOrigin({ E2E_TEST_MODE: '1', LIVE_PAGE_ORIGIN: 'http://evil.example' }), 'https://smartsolar.net.pk');
});

test('an invalid page id is refused', () => {
  assert.throws(() => new LivePage({ deviceId: 'a/b', poller: new Poller({ apiKey: 'k' }) }));
});
