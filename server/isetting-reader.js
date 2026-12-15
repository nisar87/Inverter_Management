'use strict';
// READ-ONLY look at the inverter's iSetting page. The only request ever made is: POST dev_id (the owner's saved device ID)
// to the one allowed URL. No password is sent, nothing is saved or applied. The result is a snapshot of the page layout and
// current values, with the device ID and anything that looks like a secret hidden.
const URL_OK = 'https://smartsolar.net.pk/isetting.php';
const SECRET_NAME = /pass|pwd|key|token|secret|auth|api/i;

const decode = (s) => String(s || '').replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&#0?39;/g, "'").replace(/&nbsp;/g, ' ');
const attr = (tag, name) => { const m = new RegExp('\\b' + name + '\\s*=\\s*(?:"([^"]*)"|\'([^\']*)\'|([^\\s>]+))', 'i').exec(tag); return m ? decode(m[1] ?? m[2] ?? m[3]) : ''; };

function makeMasker(deviceId) {
  return (s) => {
    let t = String(s == null ? '' : s);
    if (deviceId) t = t.split(deviceId).join('<device-id>');
    return t.replace(/[A-Za-z0-9_-]{20,}/g, '<hidden>');
  };
}

/** Turn page HTML into a snapshot. Pure function (no network). */
function parsePage(html, deviceId) {
  const mask = makeMasker(deviceId);
  const page = String(html || '').replace(/<script[\s\S]*?<\/script>/gi, ' ').replace(/<style[\s\S]*?<\/style>/gi, ' ');
  const forms = [];
  const formRe = /<form\b([^>]*)>([\s\S]*?)<\/form>/gi; let fm;
  while ((fm = formRe.exec(page))) {
    const fields = [];
    const body = fm[2];
    const re = /<(input|select|textarea|button)\b([^>]*)>(?:([\s\S]*?)<\/\1>)?/gi; let m;
    while ((m = re.exec(body))) {
      const tag = m[1].toLowerCase(), a = m[2];
      const name = attr(a, 'name'), type = (attr(a, 'type') || tag).toLowerCase();
      const f = { tag, type, name: mask(name) };
      if (tag === 'select') {
        f.options = []; const o = /<option\b([^>]*)>([\s\S]*?)(?=<option|$)/gi; let om;
        while ((om = o.exec(m[3] || ''))) f.options.push({ value: mask(attr(om[1], 'value')), text: mask(decode(om[2].replace(/<[^>]*>/g, '')).trim()), selected: /\bselected\b/i.test(om[1]) });
      } else if (tag === 'textarea') f.value = SECRET_NAME.test(name) ? '<hidden>' : mask(decode((m[3] || '').trim()));
      else if (tag === 'button') f.text = mask(decode((m[3] || '').replace(/<[^>]*>/g, '')).trim());
      else {
        const v = attr(a, 'value');
        f.value = type === 'password' || SECRET_NAME.test(name) ? (v ? '<hidden>' : '') : mask(v);
        const ph = attr(a, 'placeholder'); if (ph) f.placeholder = mask(ph);
        if (/\bchecked\b/i.test(a)) f.checked = true;
      }
      fields.push(f);
    }
    forms.push({ action: mask(attr(fm[1], 'action')), method: (attr(fm[1], 'method') || 'get').toLowerCase(), fields });
  }
  const text = mask(decode(page.replace(/<[^>]*>/g, ' ')).replace(/\s+/g, ' ').trim()).slice(0, 8000);
  return { forms, text };
}

/** One read. `fetchFn` is injectable for tests. Never throws. */
async function readSettings({ deviceId, fetchFn = fetch, now = Date.now }) {
  const at = new Date(now()).toISOString();
  if (!deviceId) return { at, ok: false, reason: 'no_device_id' };
  try {
    const res = await fetchFn(URL_OK, {
      method: 'POST', redirect: 'manual',
      headers: { 'content-type': 'application/x-www-form-urlencoded', 'user-agent': 'Mozilla/5.0 (SolarMaster read-only)' },
      body: 'dev_id=' + encodeURIComponent(deviceId) + '&submit=Go',
      signal: AbortSignal.timeout(20_000),
    });
    if (res.status >= 300 && res.status < 400) return { at, ok: false, reason: 'redirect', status: res.status };
    const html = await res.text();
    return { at, ok: res.ok, status: res.status, ...parsePage(html, deviceId) };
  } catch (e) { return { at, ok: false, reason: 'network', error: String((e && e.message) || e).slice(0, 120) }; }
}

module.exports = { readSettings, parsePage, URL_OK };
