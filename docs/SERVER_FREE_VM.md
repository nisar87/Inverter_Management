# Server on the free Google Cloud machine

Plain steps. Nothing here costs money on the free tier (one e2-micro in a US region, Standard disk, 10 GB). A budget alert is set at $1 a month.
No key is ever typed into chat. Each secret is typed by the owner on the server itself.

## What the install script does (already prepared)
`server/deploy/bootstrap-debian.sh` installs Node, OpenSSL and Git, makes the `solar-master` account, downloads this public repository, writes an
empty settings file `/etc/solar-master/server.env` (chmod 600) and installs the service. It does not start the service. It sets no secret.
The server makes its own HTTPS certificate (`TLS_MODE=local`). The phone checks the certificate by its fingerprint when it is paired, so no domain name or
third-party service is needed.

## One-time steps for the owner
1. Open the firewall for the server port: Google Cloud > VPC network > Firewall > create rule, allow `tcp:8443`, target the VM's network tag
   (the VM already has the http/https tags; add `solar-server` or use "all instances"). No cost.
2. Reserve the VM's address as static (VPC network > IP addresses > Reserve). It is free while attached to the running VM.
3. Open the VM's browser SSH. Type on the server (these are your own values, never paste them into chat):
   - `sudo nano /etc/solar-master/server.env`
     - add `SOLAR_API_KEY=` your Smart Solar provider key
     - add `PASSCODE_HASH=` the output of `cd /opt/solar-master/server && node hash.js 'your passcode'`
   - `sudo -u solar-master env VAULT_STATE_FILE=/var/lib/solar-master/vault-state.json node /opt/solar-master/server/vault.js init`
     This shows the vault key once. Write it on paper.
   - `sudo systemctl enable --now solar-master`
4. Pair the phone from the server's pairing link (shows the full fingerprint to compare).

## Rules that stay in force
- The phone and the server must not both ask the provider for readings. Switch the phone to read through the server, then stop the duplicate.
- AI is OFF. `INTENSIVE_LIVE_ENABLED` and `ANTHROPIC_API_KEY` are not set. They are added only after the owner separately approves spending
  and authorizes an allowance in the server dashboard.
- No electrical control. The server only records and advises.
