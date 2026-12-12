#!/usr/bin/env node
'use strict';
// Owner-only terminal tool: sign the server in to Google Drive (device flow, scope drive.file only).
//   node scripts/google_drive_signin.js ~/solar-master-private/google.env [token-file]
// Prints only the verification URL and a short code. You type that code into YOUR OWN browser and sign in to Google there;
// this tool never asks for or sees your Google password. Only the refresh token is saved (mode 0600); it is never printed.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { startDeviceFlow, pollDeviceFlow, saveToken, DriveError } = require('../server/drive-uploader');

function readEnv(file) {
  const out = {};
  for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
    const m = /^([A-Z_]+)=(.*)$/.exec(line.trim());
    if (m) out[m[1]] = m[2];
  }
  return out;
}

async function main() {
  const envFile = process.argv[2];
  if (!envFile) { console.error('Usage: node scripts/google_drive_signin.js <google.env> [token-file]'); process.exit(2); }
  const tokenFile = process.argv[3] || path.join(path.dirname(envFile), 'google-token.json');
  const env = readEnv(envFile);
  const creds = { clientId: env.GOOGLE_CLIENT_ID, clientSecret: env.GOOGLE_CLIENT_SECRET };
  const flow = await startDeviceFlow(creds);
  console.log(`Open ${flow.verificationUrl} in your own browser and type this code: ${flow.userCode}`);
  console.log('Waiting for you to approve...');
  const { refreshToken } = await pollDeviceFlow({ ...creds, flow });
  saveToken(tokenFile, refreshToken);
  console.log(`Signed in. Token saved to ${tokenFile} (mode 600).`);
}

main().catch((e) => {
  console.error(e instanceof DriveError ? `Sign-in failed (${e.code}): ${e.message}` : 'Sign-in failed.');
  process.exit(1);
});
