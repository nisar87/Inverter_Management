'use strict';
// Starts the real server (real authority, shared log, pairing) on a free local port for the Android unit tests, which talk to it
// over HTTP exactly as a phone does. Prints one JSON line {port, passcode}; stops when stdin closes. Test use only: no vendor key,
// no AI, journals in a throwaway directory (or the directory and port given as arguments, to restart the same server).
const fs = require('fs');
const os = require('os');
const path = require('path');
const { create } = require('../server');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');
const { MinuteHistory } = require('../minute-history');
const { BillingRegistry } = require('../billing-registry');
const { Pairing } = require('../pairing');
const { hashPasscode } = require('../auth');

const dir = process.argv[2] || fs.mkdtempSync(path.join(os.tmpdir(), 'harness-'));
const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), generation: () => authority.generation, intentGen: () => authority.intent.gen,
  isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy , accountOf: (m) => (typeof billing !== 'undefined' && billing ? billing.accountOf(m) : null) });
const pairing = new Pairing({ authority });
const history=new MinuteHistory({file:path.join(dir,'minute-history.jsonl'),
  isController:(id,gen)=>id===authority.controllerId&&gen===authority.generation&&authority.status().controllerHealthy});
const billing=new BillingRegistry({file:path.join(dir,'billing-evidence.jsonl'),streamId:history.streamId,
  isController:(id,gen)=>id===authority.controllerId&&gen===authority.generation&&authority.status().controllerHealthy&&authority.status().state==='active',
  lookupBill:(meter,date,account)=>shared.latestBillEvidence(meter,date,account)});
// HARNESS_TLS=1: the same server over local HTTPS with this directory's own pinned identity (the phone's local HTTPS tests).
const tls = process.env.HARNESS_TLS === '1' ? new (require('../tls').TlsIdentity)({ dir: path.join(dir, 'tls'), names: ['localhost', '127.0.0.1'] }) : null;
// HARNESS_TLS_ROTATE=1: the owner starts a key rotation due at once; the next start of the same directory completes it.
if (tls && process.env.HARNESS_TLS_ROTATE === '1') tls.startRotation(0);
const { server } = create({ apiKey: null, passcodeHash: hashPasscode('abcdef'), authority, shared, pairing, history, billing, publicUrl: null, tls });
server.listen(Number(process.argv[3] || 0), '127.0.0.1', () => {
  console.log(JSON.stringify({ port: server.address().port, passcode: 'abcdef', dir, ...(tls ? { pin: tls.pin, installation: tls.installation } : {}) }));
});
process.stdin.resume();
process.stdin.on('end', () => { server.close(); authority.close(); shared.close(); history.close(); billing.close(); process.exit(0); });
