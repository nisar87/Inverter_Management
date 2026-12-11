# Checkpoint 3: completion report

Branch `chatgpt/v2-final-integration` at `9780177`. CI run 48459940670 (build number 271) passed both jobs.

| Check | Result |
|---|---|
| Server (Node) | 174 / 174 |
| JVM unit tests | 720 / 720 (96 suites) |
| Emulator, main | 73 / 73 |
| Emulator, isolated Room↔Node | 8 / 8 |
| Lint | 0 errors. 27 warnings, every one triaged in `scripts/lint_baseline.tsv`; any new warning fails CI |
| Schema history | Versions 1 to 14 verified |
| APK | `SolarMaster-1.0.271.apk`, release build signed with the owner's key from the repository secrets (artifact `SolarMaster-apk`). Not published: releases come only from `main` |

## Since Checkpoint 2

- **CP1-07 completed.**
  - Authoritative opaque account digest; a bound slot is never re-bound.
  - Explicit replacement that names the exact predecessor.
  - Each bill keeps the authority that confirmed it and its status.
  - A new master is tested through the real client and server.
- **Step 7, local HTTPS, with all 11 amendments.**
  - OpenSSL host identity with the full SPKI pin, which the owner confirms on the phone.
  - The installation is checked before any credential is sent.
  - Rotation is signed and replay-protected.
  - A refusal is distinguished from a request that may have reached the server.
  - `TLS_MODE` is local or proxy (proxy is the compatible mode for public HTTPS installations).
  - Tests include the real host over HTTPS.
- **Step 8, shared data.** Every phone receives the master's alerts (GAP-04), and the equipment book is shared (GAP-18).
- **Step 9, one decision.** One snapshot per tick; Home shows one Decision card with the action, the reason and what would change it (GAP-09).
- **Step 10, budget exception.** The owner's audited budget exception for Keep ON: one meter, at most 200 kWh and 48 hours. It lifts the budget check only (GAP-07).
- **Step 11, tariff renewal.** After 31 Dec 2026 the app says the tariff is "not yet verified" and never guesses. No 2027 IESCO notification exists yet (GAP-08).
- **Step 12, reports without AI.** A no-cost summary made on the phone when AI is unavailable (AUD-11).
- **Step 13, recovery package.** Encrypted with AES-256-GCM and PBKDF2, holding no secrets (GAP-15). Updates are authenticated by signer (IMP-10), and the decision log is kept for 180 days (IMP-11).
- **Step 14, navigation.** Energy has 3 tabs and Activity 4 (GAP-19).
- **Clean-up.**
  - The automatic network sweep is removed (GAP-17).
  - Dead meter code is removed (GAP-20).
  - The intermittent test has its second cause fixed: background syncs are quiesced in tests (CP1-08).
- **Step 15.** `docs/REQUIREMENTS_AUDIT.md`.

## Remaining owner and physical gates (no software work)

1. Commissioning and any actuation (step 16; `NoActuator` is unchanged).
2. The official 2027 IESCO tariff, once notified.
3. Optional paid AI.
4. Real-device lifecycle, visual and performance acceptance.
5. Moving credential custody.
6. Merging and a release on `main`.

The project's safety constraints still hold:
- no live vendor, Tuya, AI or paid API was used;
- nothing was deployed, released or commissioned;
- no equipment was operated;
- no history was rewritten and nothing was merged to `main` or `dev`;
- no private data or secrets were committed.
