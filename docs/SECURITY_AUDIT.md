# M07 — Public repository credential audit (10 Dec 2026)

Scope: every tracked file, the complete Git history (all branches, every blob, every commit message), the logs of every CI run
(371 runs, all jobs), the release APK, the server's HTTP endpoints, the new diagnostic uploads and the backups.
Tool: `scripts/secret_scan.py` (shapes of private keys, GitHub/OpenAI/Google/AWS/Slack tokens, JWTs, bearer headers, signing
passwords, credential-named assignments with high-entropy values, the server's credential variables, keystore files). It prints
only location, kind and a 10-character fingerprint — never a value. No value was printed during this audit.

## Result

| Area | Finding | Action |
|---|---|---|
| Source tree (all tracked files) | Clean. Only synthetic test fixtures, allowlisted by fingerprint in `scripts/secret_scan_allow.txt`. | none |
| Git history | **One exposure (retired):** the first commit `b0148f6` (8 Dec 2026) contained a fallback signing keystore `keystore/app.keystore` (PKCS12, `CN=Solar Master, O=Personal, C=PK`, SHA-1 `8E:C2:ED:AF:48:B0:ED:00:AD:4B:0D:6F:78:8E:95:A8:8B:E6:A2:7E`) with its password written in `app/build.gradle.kts`. Both were removed in `68d90eb` the same day. | **Not the release key** (release certificate SHA-1 `FA:AC:6A:AF:…:E3:17:F3`). Treat the old key as public: never sign with it again. A phone that still has a Solar Master signed by `8E:C2…` should uninstall it and install the current release. History is not rewritten (public clones exist; force-push is not permitted). |
| CI logs (371 runs) | No credential in any log. GitHub's masking (`***`) appears where expected (signing variables, tokens). **One weakness:** one of the three signing secrets (`KEYSTORE_PASSWORD`, `KEY_PASSWORD`, `KEY_ALIAS`) has a value equal to a word that also occurs in the app's own package and database names; GitHub therefore masks that word all over the public logs, which tells readers what the secret is. | If that secret is `KEY_ALIAS`: harmless. If it is either **password**: rotate it (below). The keystore file itself (`KEYSTORE_BASE64`) has never appeared anywhere. |
| APK | Checked in CI from now on: every build scans the unpacked APK (`Credential scan (APK contents)` step). The APK contains no inverter, Tuya, OpenAI or Google credential by design; the diagnostics key it carries is a public key. | none |
| Build artifacts | APKs, test reports, schema dumps and emulator screenshots made with demo or synthetic data. | none |
| Server endpoints | The only route that returns credentials is `GET /api/device/vendor/credentials`: device credential required, healthy controller only, never logged. `/api/hello` is credential-free. Console output never contains credentials. The OpenAI key exists only in the server environment. | none |
| Diagnostic uploads | Redacted on the phone (registered credentials, tokens, contact details, coordinates, IP addresses, long hex/base64 strings, credential-named fields), sealed with the intake's public key, re-screened at intake (lines that still look like a credential are dropped). Tested on the JVM, on the device and in Python. | none |
| Backups / vault | Archives: encrypted, keys and approvals excluded (unchanged). Vault: encrypted with its own recovery key; refuses authority, device credentials, commands and commissioning approvals. | none |

## Credentials requiring rotation
- **Confirmed exposed and still usable:** none.
- **Conditional:** the signing password(s), if one of them is the masked word (see above). Rotation keeps the certificate, so
  phones keep accepting updates:
  `keytool -storepasswd -keystore release.keystore` and `keytool -keypasswd -alias <alias> -keystore release.keystore`
  (PKCS12 keystores use one password for both), then update `KEYSTORE_PASSWORD`/`KEY_PASSWORD` (and `KEYSTORE_BASE64`) in
  GitHub Secrets. Use a long random password.
- **Retired:** the old fallback keystore above — do not use it.

## Kept in place
- CI scans the tree and the full history on every build, the APK of every build, and the added lines of every maintenance change.
- Recommended owner setting (free for public repositories): Settings → Code security → enable **Secret scanning** and **Push protection**.
