# Solar Master — owner setup (short)

Everything below is the owner's own action. Nothing here has been done for you. Switching of real equipment stays off in this
version: the app plans and explains, but never operates the breaker or the inverter.

## 1. Install the app

1. From the CI run named in `LAI_FINAL_REPORT.md`, download the artifact **`SolarMaster-apk`** (file `SolarMaster-1.0.<build>.apk`).
2. Check that the file is genuine before installing. It must match:
   - the `APK_SHA256` line in that run's log;
   - the signer certificate, `CN=Solar Master, O=Nisar Ahmad, C=PK`, with SHA-1 `FA:AC:6A:AF:83:14:11:4D:11:33:ED:51:9C:C2:8D:98:8A:E3:17:F3`.
3. Install it on the phone. Allow installation from this source when Android asks.
4. It installs over an earlier Solar Master signed with the same key. History and settings are kept.

## 2. Enter and confirm the battery maker's voltages

Settings → Battery. From the battery's data sheet, enter for the **whole bank**:
- bulk voltage;
- float voltage;
- equalisation voltage (flooded batteries);
- end-of-discharge voltage;
- the largest charging current the maker allows.

Then tap **Confirmed**.

Until this is done, battery health analysis is marked **provisional**. It can make planning more careful, but it will never
conclude that the battery holds more than assumed.

## 3. Optional: Google Drive backup

Follow `GOOGLE_DRIVE_SETUP.md`. In short:
1. Create a Google Cloud project.
2. Enable the Drive API.
3. Fill in the consent screen with app name and e-mail (no logo), and add only the `drive.file` scope.
4. Create an Android client for package `pk.nisar.solarmaster` with the SHA-1 above.
5. Publish the consent screen to **In production**. In Testing, access ends after seven days.
6. In the app: Data → Backup and recovery → **Set up backups**.
7. **Write down the 26-character recovery key** and keep it away from the phone. Without it, a new phone cannot open the backups.

Each backup belongs to this installation. A recovered backup continues only on a phone paired to the same installation.

## 4. Optional: AI-assisted learning

Follow `AI_CONFIGURATION.md`. On your own coordination server, set:
- the provider key;
- the model;
- the current prices;
- a **monthly cap**. For example, 5 USD covers the worst case at the example prices used there.

Then turn AI on in the app on the controlling phone. Requests already sent can be charged even if they are no longer used. The cap
always holds.

## 5. Maintenance, diagnostics and credentials

See `MAINTENANCE_SETUP.md` (one time): GitHub variables, the server configuration file, restricted diagnostics access, OpenAI on
the server, the scheduled maintenance task and the credential vault. The credential audit is in `SECURITY_AUDIT.md`.

## 6. Not part of this setup (needs separate approval)

- Physical commissioning and any real switching.
- Merging, release to others, or deployment.
