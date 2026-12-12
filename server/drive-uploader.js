'use strict';
// Google Drive upload for the sealed backup bundle (the uploader plug-in of backup-bundle.js runBackup).
//
// Sign-in is the OAuth 2.0 DEVICE flow with ONE minimal scope, drive.file: the app can only see files it created itself.
// Only the refresh token is stored (private file, mode 0600, atomic write). Tokens and secrets are never printed or put in errors.
//
// SEALED ONLY: a bundle is already AES-256-GCM sealed (see backup-bundle.js) before it gets here. This module refuses any text that
// does not carry the sealed-bundle header, so nothing unsealed can ever be uploaded.
//
// A backup is reported ok only when Drive's own size AND md5Checksum, read back after the upload, equal the local bundle's.
const fs = require('fs');
const crypto = require('crypto');
const { writeAtomic } = require('./vault');

const SCOPE = 'https://www.googleapis.com/auth/drive.file';
const DEVICE_URL = 'https://oauth2.googleapis.com/device/code';
const TOKEN_URL = 'https://oauth2.googleapis.com/token';
const API = 'https://www.googleapis.com/drive/v3';
const UPLOAD = 'https://www.googleapis.com/upload/drive/v3';
const FOLDER_MIME = 'application/vnd.google-apps.folder';
const APP_TAG = { solarMaster: 'backup-bundle' };      // marks files this app made
const SEALED_HEADER = /^\{"v":1,"kind":"solar-master-backup-bundle",/;

/** Error with a stable code: not_signed_in, quota, network, mismatch, not_sealed, denied, expired, bad_request, failed. */
class DriveError extends Error {
  constructor(code, message) { super(message); this.name = 'DriveError'; this.code = code; }
}

const form = (o) => new URLSearchParams(o).toString();
const FORM = { 'content-type': 'application/x-www-form-urlencoded' };

async function call(fetchImpl, url, opts) {
  try { return await fetchImpl(url, opts); } catch (e) { throw new DriveError('network', 'could not reach Google'); }
}
async function json(res) { try { return await res.json(); } catch (e) { return {}; } }

/** Maps a failed Drive API answer to a clear code. Reads only Google's error reason, never echoes bodies. */
async function driveFailure(res) {
  const body = await json(res);
  const reasons = ((body.error && body.error.errors) || []).map((x) => x.reason);
  if (res.status === 401) return new DriveError('not_signed_in', 'Google rejected the sign-in; sign in again');
  if (res.status === 403 && reasons.some((r) => /quota|storageQuotaExceeded/i.test(r))) return new DriveError('quota', 'Google Drive is full or over quota');
  if (res.status === 403) return new DriveError('not_signed_in', 'Google refused access; sign in again');
  if (res.status === 429 || res.status >= 500) return new DriveError('network', `Google Drive is not available (${res.status})`);
  return new DriveError('failed', `Google Drive request failed (${res.status})`);
}

// ---- device flow ----------------------------------------------------------------------------------------------------

/** Starts sign-in. Show ONLY userCode and verificationUrl to the owner; deviceCode stays inside the program. */
async function startDeviceFlow({ clientId, clientSecret, fetchImpl = fetch }) {
  if (!clientId || !clientSecret) throw new DriveError('bad_request', 'the Google client id and secret are required');
  const res = await call(fetchImpl, DEVICE_URL, { method: 'POST', headers: FORM, body: form({ client_id: clientId, scope: SCOPE }) });
  const b = await json(res);
  if (!res.ok || !b.device_code || !b.user_code) throw new DriveError('failed', 'Google did not start the sign-in');
  return { deviceCode: b.device_code, userCode: b.user_code, verificationUrl: b.verification_url || b.verification_uri,
    expiresAt: Date.now() + (Number(b.expires_in) || 600) * 1000, intervalSec: Number(b.interval) || 5 };
}

/** Waits until the owner approves. Resolves { refreshToken }; rejects with code denied / expired / network / failed. */
async function pollDeviceFlow({ clientId, clientSecret, flow, fetchImpl = fetch, sleep = (ms) => new Promise((r) => setTimeout(r, ms)), now = Date.now }) {
  let wait = flow.intervalSec * 1000;
  for (;;) {
    if (now() >= flow.expiresAt) throw new DriveError('expired', 'the sign-in code ran out; start again');
    await sleep(wait);
    const res = await call(fetchImpl, TOKEN_URL, { method: 'POST', headers: FORM, body: form({
      client_id: clientId, client_secret: clientSecret, device_code: flow.deviceCode, grant_type: 'urn:ietf:params:oauth:grant-type:device_code' }) });
    const b = await json(res);
    if (res.ok && b.refresh_token) return { refreshToken: b.refresh_token };
    if (res.ok) throw new DriveError('failed', 'Google gave no refresh token');
    if (b.error === 'authorization_pending') continue;
    if (b.error === 'slow_down') { wait += 5000; continue; }
    if (b.error === 'access_denied') throw new DriveError('denied', 'the sign-in was refused');
    if (b.error === 'expired_token') throw new DriveError('expired', 'the sign-in code ran out; start again');
    throw new DriveError('failed', 'the sign-in failed');
  }
}

// ---- token file -----------------------------------------------------------------------------------------------------

/** Saves ONLY the refresh token: atomic, mode 0600. */
function saveToken(file, refreshToken) {
  writeAtomic(file, JSON.stringify({ refreshToken }), 0o600);
  fs.chmodSync(file, 0o600);
}
function loadToken(file) {
  try {
    const t = JSON.parse(fs.readFileSync(file, 'utf8')).refreshToken;
    if (typeof t === 'string' && t) return t;
  } catch (e) { /* missing or damaged */ }
  throw new DriveError('not_signed_in', 'not signed in to Google Drive');
}

/** Short-lived access token from the stored refresh token. */
async function refreshAccessToken({ clientId, clientSecret, refreshToken, fetchImpl = fetch }) {
  const res = await call(fetchImpl, TOKEN_URL, { method: 'POST', headers: FORM, body: form({
    client_id: clientId, client_secret: clientSecret, refresh_token: refreshToken, grant_type: 'refresh_token' }) });
  const b = await json(res);
  if (res.ok && b.access_token) return b.access_token;
  if (b.error === 'invalid_grant' || res.status === 400 || res.status === 401) throw new DriveError('not_signed_in', 'Google sign-in is no longer valid; sign in again');
  throw new DriveError(res.status >= 500 ? 'network' : 'failed', 'could not refresh the Google sign-in');
}

// ---- upload ---------------------------------------------------------------------------------------------------------

const q = (s) => String(s).replace(/\\/g, '\\\\').replace(/'/g, "\\'");

async function api(fetchImpl, token, url, opts = {}) {
  const res = await call(fetchImpl, url, { ...opts, headers: { authorization: `Bearer ${token}`, ...(opts.headers || {}) } });
  if (!res.ok) throw await driveFailure(res);
  return res;
}

/** Finds the folder this app made with that name, or makes it. (drive.file only shows files the app created.) */
async function ensureFolder(fetchImpl, token, name) {
  const query = `mimeType='${FOLDER_MIME}' and name='${q(name)}' and trashed=false`;
  const found = await json(await api(fetchImpl, token, `${API}/files?${form({ q: query, fields: 'files(id)', pageSize: '1' })}`));
  if (found.files && found.files[0]) return found.files[0].id;
  const made = await json(await api(fetchImpl, token, `${API}/files?fields=id`, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ name, mimeType: FOLDER_MIME }) }));
  if (!made.id) throw new DriveError('failed', 'could not create the Drive folder');
  return made.id;
}

/** Keeps the newest [keep] bundles (by name, which carries the sequence number); deletes only older files this app tagged. */
async function prune(fetchImpl, token, folderId, keep, newestId) {
  const query = `'${folderId}' in parents and trashed=false and appProperties has { key='solarMaster' and value='backup-bundle' }`;
  const list = await json(await api(fetchImpl, token, `${API}/files?${form({ q: query, fields: 'files(id,createdTime)', orderBy: 'createdTime desc', pageSize: '1000' })}`));
  const old = (list.files || []).filter((f) => f.id !== newestId).slice(Math.max(keep - 1, 0));
  for (const f of old) await api(fetchImpl, token, `${API}/files/${encodeURIComponent(f.id)}`, { method: 'DELETE' });
  return old.length;
}

/**
 * Returns the uploader for runBackup(options, uploader): async (bundleText, {seq, sha256, installation}) => {ok:true, sha256}.
 * Throws DriveError (runBackup then reports 'not_uploaded'); on success returns ok only if Drive's size and md5 match.
 */
function createUploader({ clientId, clientSecret, tokenFile, folderName, keep = 14, fetchImpl = fetch }) {
  return async function uploader(bundleText, { seq, sha256 } = {}) {
    if (typeof bundleText !== 'string' || !SEALED_HEADER.test(bundleText.slice(0, 80))) throw new DriveError('not_sealed', 'refusing to upload anything that is not a sealed bundle');
    const bytes = Buffer.from(bundleText);
    if (sha256 && crypto.createHash('sha256').update(bytes).digest('hex') !== sha256) throw new DriveError('mismatch', 'the bundle changed before upload');
    const md5 = crypto.createHash('md5').update(bytes).digest('hex');
    const token = await refreshAccessToken({ clientId, clientSecret, refreshToken: loadToken(tokenFile), fetchImpl });
    const folderId = await ensureFolder(fetchImpl, token, folderName);

    // Resumable upload: start a session with the metadata, then send the bytes in one request.
    const meta = { name: `solar-master-backup-${String(seq).padStart(16, '0')}.smb`, parents: [folderId], appProperties: APP_TAG };
    const start = await api(fetchImpl, token, `${UPLOAD}/files?uploadType=resumable`, { method: 'POST',
      headers: { 'content-type': 'application/json', 'x-upload-content-type': 'application/octet-stream', 'x-upload-content-length': String(bytes.length) }, body: JSON.stringify(meta) });
    const location = start.headers.get('location');
    if (!location) throw new DriveError('failed', 'Google gave no upload address');
    const put = await json(await api(fetchImpl, token, location, { method: 'PUT', headers: { 'content-type': 'application/octet-stream' }, body: bytes }));
    if (!put.id) throw new DriveError('failed', 'Google did not confirm the upload');

    // Read back what Drive actually holds.
    const back = await json(await api(fetchImpl, token, `${API}/files/${encodeURIComponent(put.id)}?fields=id,size,md5Checksum`));
    if (Number(back.size) !== bytes.length || String(back.md5Checksum || '').toLowerCase() !== md5) {
      throw new DriveError('mismatch', 'Drive holds a different file than the one sent');
    }
    try { await prune(fetchImpl, token, folderId, keep, put.id); } catch (e) { /* the backup is safe; cleanup is retried next time */ }
    return { ok: true, sha256: sha256 || crypto.createHash('sha256').update(bytes).digest('hex') };
  };
}

module.exports = { startDeviceFlow, pollDeviceFlow, saveToken, loadToken, refreshAccessToken, createUploader, DriveError, SCOPE };
