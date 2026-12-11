# Ownership, enrollment and recovery model (AUD-01, GAP-10)

Status: design accepted for implementation in step 7 together with local HTTPS pairing. Parts already in force are marked.

## What a server can and cannot fence

The optional host fences only actors that consult it. A phone that was never enrolled, was reinstalled (Android erases its
membership record and keystore), or is compromised, and that independently holds the inverter API key or the breaker's local
key, can call the vendor or the breaker without asking the host. No software on the host can stop that. The design therefore
reduces who holds credentials rather than claiming a fence it does not have.

## Roles

| Role | Holds vendor/breaker credentials | Calls vendor/breaker | Decides |
|---|---|---|---|
| Standalone phone (never joined) | yes | yes | yes, alone |
| Controller phone (member) | yes, until host custody is enabled | yes, under a fresh work lease | yes, under fresh authority |
| Viewer phone (member) | no (must not keep them) | no | no; submits requests |
| Host in custody mode (planned) | yes, only copy | yes, sole caller | no; enforces leases and budgets |

## Rules in force now

1. **A member is never standalone** (`DecisionAuthority`, used by the simulation controller, recovery planning and the
   command door). Membership survives token loss, keystore failure, lost connection, revocation, transfer and restart. Only the
   explicit "use standalone" action ends it.
2. A member without a fresh server confirmation has no instruction and holds; it does not fall back to its local choice.
3. Every breaker command, manual or automatic, passes the same interlocks (`CommandInterlocks`), including current authority
   and intent generation.
4. Inverter-setting writes are recorded with operation id, installation scope and authority generation before any lease or
   send; uncertain outcomes block further writes of that setting until the owner reviews them from a fresh reading.

## Planned (step 7)

1. **Host custody of credentials.** When the owner enables it, the vendor API key and breaker local key move to the host's
   secret store over the authenticated local channel; enrolled phones delete their copies and read shared observations. A
   reinstalled phone then holds nothing and cannot act until the owner enrolls it again. Custody is optional, needs no paid
   hosting, and can be reversed only by the owner on the host.
2. **Explicit standalone declaration.** Entering vendor or breaker credentials on a phone that is not a member requires the
   owner to confirm that no other phone or host controls this equipment. The declaration is stored locally and shown in
   Diagnostics. It is a statement by the owner, not a technical fence.
3. **Signals, not claims.** Provider 403/429 responses and breaker refresh contention are shown as "another client may be using
   these credentials". They are never treated as proof either way.
4. **Recovery.** If the controller phone is lost for good, the owner (host passcode) revokes it and enrolls a new phone, which
   becomes controller after the quiet period. Commands the old controller left uncertain are reviewed by the new controller from a
   fresh reading (`command.review`); they are recorded as reviewed, never as confirmed, and never resent automatically.

## Privacy

No credential-derived identifier leaves the phone. Installation scopes are local digests of the server origin and device id.
The host never receives raw account numbers, bills or coordinates beyond what the owner already shares with it.
