'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { readSettings, parsePage, URL_OK } = require('../isetting-reader');

const HTML = `<h1>Inverter</h1><form action="isetting.php" method="post">
<input type="hidden" name="dev_id" value="ABC123DEF456">
<label>Output source priority</label><select name="out_pri"><option value="0">Utility</option><option value="1" selected>Solar first</option></select>
<input type="text" name="max_chg" value="40"><input type="password" name="pwd" value="">
<input type="text" name="api_key" value="abcdefghijklmnopqrstuvwxyz123456">
<button>Apply</button></form><script>var x='ABC123DEF456'</script>`;

test('parses fields and values; hides the device id and secrets', () => {
  const p = parsePage(HTML, 'ABC123DEF456');
  const f = p.forms[0];
  assert.equal(f.action, 'isetting.php');
  const by = (n) => f.fields.find((x) => x.name === n);
  assert.equal(by('dev_id').value, '<device-id>');
  assert.equal(by('out_pri').options.find((o) => o.selected).text, 'Solar first');
  assert.equal(by('max_chg').value, '40');
  assert.equal(by('api_key').value, '<hidden>');
  const all = JSON.stringify(p);
  assert.equal(all.includes('ABC123DEF456'), false);
  assert.equal(all.includes('abcdefghijklmnop'), false);
});

test('sends only the device id to the one allowed URL, never follows redirects', async () => {
  const seen = [];
  const fetchFn = async (url, opt) => { seen.push({ url, opt }); return { ok: true, status: 200, text: async () => HTML }; };
  const r = await readSettings({ deviceId: 'ABC123DEF456', fetchFn });
  assert.equal(r.ok, true);
  assert.equal(seen.length, 1);
  assert.equal(seen[0].url, URL_OK);
  assert.equal(seen[0].opt.method, 'POST');
  assert.equal(seen[0].opt.redirect, 'manual');
  assert.match(seen[0].opt.body, /^dev_id=ABC123DEF456&submit=Go$/);
  assert.equal(JSON.stringify(r).includes('ABC123DEF456'), false);
});

test('no id, redirect and network errors are reported, not thrown', async () => {
  assert.equal((await readSettings({ deviceId: '' })).reason, 'no_device_id');
  assert.equal((await readSettings({ deviceId: 'X', fetchFn: async () => ({ ok: false, status: 302, text: async () => '' }) })).reason, 'redirect');
  assert.equal((await readSettings({ deviceId: 'X', fetchFn: async () => { throw new Error('boom'); } })).reason, 'network');
});
