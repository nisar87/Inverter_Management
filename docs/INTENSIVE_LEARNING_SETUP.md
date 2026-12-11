# Owner setup and recovery (development branch; not live-authorized)

This is a setup checklist, not permission to enable a live provider. No key, provider call, electrical command, paid service, deployment or account balance has been verified by development.

## Before authorizing

1. Complete and accept the integration/device tests. Keep electrical actuation and commissioning restrictions unchanged.
2. On the server, initialize the existing encrypted credential vault using the documented private-state setup. Retain the vault recovery key separately from the phone, server and Drive. Never put it in a command-line argument, Git, chat or logs.
3. Verify the current Anthropic model access and standard rates, actual eligible API credit, exact billing-cycle expiration, and credit-only isolation in the provider account. This application cannot independently see the provider credit balance or enforce the provider's own billing behavior. If isolation cannot be verified, do not authorize. The configured server-only Claude credentials, model and rates must be explicitly reviewed; use the existing private environment file. Do not restore the live enable flag from a vault.
4. Pair the controlling phone and connect the existing Drive archive only if desired and explicitly authorized. The owner dashboard reports vault readiness; the Android Learning card reports a verified off-host copy only after checksum verification. Do not confuse these two statuses.
5. Sign in to the coordination server's owner dashboard. Fill in the verified eligible credit to allocate (maximum US$100), an explicit unused safety margin, and the exact expiration in the browser's local time. Verify the UTC instant shown by confirmation. Confirm each credit/account condition. The reviewed worst-case reservation may leave a portion of the allowance unused. Select the separate OpenAI return checkbox only if normal advisor spending is desired and separately configured.
6. Authorize once. Qualified live telemetry starts the 25-day window; expiration or exhaustion may end it earlier. Uncheck/leave OpenAI unselected for local-only completion. Never repeat authorization to replace missing spending history.

## Financial backup

The separate \`SolarMaster-finance\` folder uses the same installation scope hash as the credential vault, but contains only encrypted \`.smf\` files. The server seals the journal under a domain-separated key; the phone never receives the recovery key or readable financial journal. The current controller stages the ciphertext in bounded chunks and uploads via the already-authorized Drive service. Copies are retained rather than silently deleted. Automatic capture is approximately every six hours, subject to connectivity, authority and successful transfer, plus a terminal capture. A missing or failed copy is not evidence of completed backup.

## Restore after server loss

- Stop the old service if it is still accessible; do not run two coordinating servers for one installation. Download the newest verified financial copy from the owner's authorized archive. An older authenticated copy may omit later charges; its contents do not prove that a credit balance is unspent.
- Restore configuration separately through the existing vault procedure. It does not restore spending or device/control authority. Use an empty private destination on the rebuilt host with mode 0600 files and its original logical installation identity. Keep the live-enable flag disabled.
- With the service stopped, run \`node intensive-backup.js restore <private-backup.smf> <installation> <absolute-ledger-path>\` and enter the vault recovery key via stdin, not a command-line argument. The downloaded envelope must be private (chmod 600). The restore authenticates the key, installation, sequence and contents and replays a temporary copy before creating the destination.
- Recovery is **archive-only**. It preserves known reservations and recorded responses, including unknown outcomes. A durable journal marker and separate hold prohibit reauthorization or paid provider transition. Never remove these controls to resume a campaign. Reconcile subsequent invoices/charges against the actual provider account. An operator-assisted independent reconciliation design is still required if paid service is to resume after total state loss.
- Re-enroll the phones as required by the normal recovery procedure. Restore the permanent knowledge archive separately. Recovered AI suggestions are not electrical instructions or automatically validated planning knowledge.

The final acceptance gates include the full Android build/device suites, fake-provider recovery and authority tests, and an authorized owner-controlled real backup/restore drill with no live paid requests.

### Read-only recovery inspection

Before restoring, run `node intensive-backup.js inspect <private-backup.smf> <installation>` with the recovery key on stdin. It authenticates and replays a temporary private copy at the capture instant and prints only historical accounting, review/response counts, token counters and the source digest. It does not mutate the backup, start a provider, infer later charges, or create a new completion report. A missing checkpoint after authorization blocks paid consultations and provider transition even after a restart. An older checkpoint replacing the current process's authenticated checkpoint also blocks further learning; simultaneous rollback/loss of all independent evidence still requires manual reconciliation.
