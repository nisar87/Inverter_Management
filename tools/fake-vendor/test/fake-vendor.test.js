'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { createFakeVendor, reading, seedRows, updateText } = require('../server');

const KEY = ['made', 'up', 'test', 'value'].join('-');
const start = async (opts = {}) => {
  const fv = createFakeVendor({ apiKey: KEY, wait: async () => {}, ...opts });
  await new Promise((r) => fv.server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${fv.server.address().port}`;
  return { ...fv, base, stop: () => new Promise((r) => fv.server.close(r)) };
};
const get = (s, h = { 'X-API-KEY': KEY }) => fetch(s.base + '/api/inverter/status.php', { headers: h });
const mode = (s, m) => fetch(s.base + '/__mode', { method: 'POST', body: JSON.stringify({ mode: m }) });

test('the update text matches the vendor format in Karachi time', () => {
  assert.strictEqual(updateText(Date.UTC(2026, 11, 13, 2, 18)), 'Update: 07:18 13-Dec-26');
});
test('normal answers have the fields the app and the server read', async () => {
  const s = await start();
  const r = await get(s); assert.strictEqual(r.status, 200);
  const d = (await r.json()).data;
  for (const k of ['AC_Volt', 'AC_Freq', 'AC_Watt', 'AC_Amp', 'Output_Volt', 'Output_Freq', 'PV_Volt', 'PV_Watt', 'PV_Amp', 'PV_Efi', 'Output_Load_W', 'Output_Load_VA', 'Output_Load_P', 'Output_Load_A', 'Batt_Volt', 'Batt_Status', 'Batt_Charge_A', 'Batt_Charge_W', 'Batt_Discharge_A', 'Batt_Discharge_W', 'In_Mode', 'Inv_Temp', 'Inv_Fan', 'Dev_Error', 'Batt_Charg_Mode', 'Last_Update'])
    assert.ok(typeof d[k] === 'string' && d[k].length > 0, k);
  assert.match(d.Last_Update, /^Update: \d\d:\d\d \d{1,2}-[A-Z][a-z]{2}-\d\d$/);
  await s.stop();
});
test('a wrong key is refused', async () => { const s = await start(); assert.strictEqual((await get(s, { 'X-API-KEY': 'x' })).status, 401); assert.strictEqual((await get(s, {})).status, 401); await s.stop(); });
test('403 and 429 modes', async () => {
  const s = await start();
  await mode(s, '403'); assert.strictEqual((await get(s)).status, 403);
  await mode(s, '429'); const r = await get(s); assert.strictEqual(r.status, 429); assert.strictEqual(r.headers.get('retry-after'), '60');
  await s.stop();
});
test('gaps mode fails every other request, slow mode still answers', async () => {
  const s = await start();
  await mode(s, 'gaps'); const codes = []; for (let i = 0; i < 4; i++) codes.push((await get(s)).status);
  assert.deepStrictEqual(codes, [500, 200, 500, 200]);
  await mode(s, 'slow'); assert.strictEqual((await get(s)).status, 200);
  await s.stop();
});
test('anything but a status read is unexpected and logged', async () => {
  const s = await start();
  const r = await fetch(s.base + '/api/inverter/settings.php', { method: 'POST', body: '{}' });
  assert.strictEqual(r.status, 404);
  const log = (await (await fetch(s.base + '/__log')).json()).log;
  assert.ok(log.some((e) => e.unexpected && e.method === 'POST'));
  await s.stop();
});
test('seeded history differs over 1 h, 6 h and 24 h and every row has numbers', () => {
  const now = Date.UTC(2026, 11, 13, 9, 0);
  const rows = seedRows(now, 26);
  assert.ok(rows.length >= 26 * 60);
  const avg = (h) => { const r = rows.filter((x) => x.t > now - h * 3600_000); return r.reduce((a, x) => a + x.pv, 0) / r.length; };
  assert.notStrictEqual(Math.round(avg(1)), Math.round(avg(6)));
  assert.notStrictEqual(Math.round(avg(6)), Math.round(avg(24)));
  assert.ok(rows.every((x) => Number.isFinite(x.load) && Number.isFinite(x.pv) && Number.isFinite(x.row.Batt_Volt)));
  assert.ok(reading(now).Output_Load_W.endsWith(' W'));
});

test('overload and fault modes give the readings that raise the matching warnings', async () => {
  const s = await start();
  await mode(s, 'overload'); let d = (await (await get(s)).json()).data;
  assert.strictEqual(d.Output_Load_W, '3600 W');
  await mode(s, 'fault'); d = (await (await get(s)).json()).data;
  assert.strictEqual(d.Dev_Error, 'Fault 07');
  await mode(s, 'normal'); d = (await (await get(s)).json()).data;
  assert.strictEqual(d.Dev_Error, 'No Error');
  await s.stop();
});
