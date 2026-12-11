# Google Drive backup — owner setup guide

This is a one-time setup, done by the owner in the owner's own Google account. Solar Master never sees the owner's Google password
and never asks for it. Nothing in this guide has been done on the owner's behalf.

## What the app asks Google for, and why that is enough

- **Scope: `https://www.googleapis.com/auth/drive.file` only.** With this scope the app can create files and work with the files it
  created. It cannot see the owner's other documents, photos or e-mail. Google classifies `drive.file` as a *non-sensitive* scope and
  recommends it: <https://developers.google.com/workspace/drive/api/guides/api-specific-auth>.
- **Authorisation on the phone** uses Google Play services' `AuthorizationClient`. Access tokens last about an hour; the app asks
  again without bothering the owner. A rejected token is cleared from Play services' cache and asked for once more. The app stores
  no Google token or refresh token. See <https://developer.android.com/identity/authorization>.
- **Uploads are resumable**, in 1 MiB slices (Google requires multiples of 256 KiB). An interrupted upload resumes where Google says
  it stands. An expired session (Google keeps a session for one week; a 404 or other 4xx answer) starts again cleanly. See
  <https://developers.google.com/workspace/drive/api/guides/manage-uploads>.
- **Cost.** The Drive API's Standard Tier is free, and its usage creates no Google Cloud charges. The app makes a handful of
  requests a day, far below the per-user limit. Files count against the owner's normal Google storage (the owner has about 400 GB).
  See <https://developers.google.com/workspace/drive/api/guides/quotas>. No billing account is needed for this setup.

## Steps in Google Cloud Console (about 15 minutes)

1. Sign in at <https://console.cloud.google.com> with the Google account that will hold the backups.
2. **Create a project**, for example "Solar Master backup". No billing account is needed.
3. **Enable the Google Drive API**: APIs & Services → Library → "Google Drive API" → Enable.
4. **Google Auth Platform → Branding** (the consent screen):
   - App name: "Solar Master".
   - User support email and developer contact email: the owner's address.
   - Leave the logo empty. Uploading a logo makes Google require brand verification first.
5. **Google Auth Platform → Audience**:
   - User type: **External** (a personal Gmail account has no organisation).
   - While setting up, keep **Testing** and add the owner's address as a **test user**.
   - **Important:** in Testing, Google ends every authorisation **seven days** after consent. Backups would then stop each week
     and ask for authorisation again.
   - Once backups work, choose **Publish app** to move to **In production**. With only the non-sensitive `drive.file` scope and no
     logo, Google normally does not require verification for this. Follow what the console's Verification Center says.
6. **Google Auth Platform → Data access**: add the scope `.../auth/drive.file`. Add nothing else.
7. **Google Auth Platform → Clients → Create client → Android**:
   - Package name: `pk.nisar.solarmaster`.
   - SHA-1 certificate fingerprint of the key that signs the release APK:
     `FA:AC:6A:AF:83:14:11:4D:11:33:ED:51:9C:C2:8D:98:8A:E3:17:F3` (certificate `CN=Solar Master, O=Nisar Ahmad, C=PK`).
     Every CI build prints it in the job log (`APK_SIGNING … SHA-1 digest`). It can also be read from the release keystore with
     `keytool -list -v -keystore release.keystore -alias <alias>` (the `SHA1:` line).
   - The debug or benchmark builds used for testing are signed with a different key; they would need their own Android client.
     Only the signed release APK is meant for the phone.
   - No client secret or client ID has to be typed into the app. Google matches the installed app by its package name and signing
     certificate.

## Steps on the phone

1. Install the **signed release APK** (CI artifact `SolarMaster-apk`, file `SolarMaster-1.0.<build>.apk`; its SHA-256 is printed
   as `APK_SHA256`).
2. Data → **Backup and recovery** → **Set up**. Google's own screen asks the owner to choose the account and allow access to "files
   this app creates". The app never sees the password.
3. The app shows a **recovery key** once: 26 characters, written in groups of four. Write it on paper and keep it away from the
   phone (for example with the house papers).
   - The key is not stored anywhere by the app or sent anywhere.
   - Without it, an archive cannot be opened on a new phone.
   - The archive key itself is random. Only a copy wrapped under the recovery key is kept on Drive (`keyring.json`), and it is
     useless without the recovery key.
4. Backups then run on their own once a day on the controlling phone:
   - a full snapshot weekly, and incremental archives otherwise;
   - each archive is encrypted before it leaves the phone.

   The Data screen and the Home attention centre show:
   - the last verified backup;
   - what the backup covers;
   - any problem (for example, access withdrawn or no connection).

## Recovering on a replacement phone

1. Install the signed release APK and open Data → Backup and recovery → **Recover**. Authorise Google as above.
2. Enter the recovery key. The app:
   - lists this account's archives (opaque names);
   - checks every record and part;
   - shows what will be restored and for which installation, and asks for confirmation.
3. Nothing is restored if any part is missing, damaged or unverifiable.
4. Credentials, approvals, leases and pending commands are never in a backup. Pair the phone with the installation again to get
   authority. The archive then continues on the paired phone.

## Revoking access

- In the app: Data → Backup and recovery → **Disconnect**. Backups pause and everything else keeps working.
- At Google: <https://myaccount.google.com/permissions> → Solar Master → Remove access. The app notices on its next backup, reports
  "access withdrawn", and keeps working locally.

## What remains for the owner (not done in this delivery)

- Creating the Google Cloud project and the Android OAuth client as above, and the first authorisation on the phone.
- Choosing whether to publish the consent screen to In production. Without it, authorisation lasts seven days.
