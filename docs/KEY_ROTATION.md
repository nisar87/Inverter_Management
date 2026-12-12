# Lost or revoked phone: how to change the equipment keys

The server can stop a lost phone from using the server (revoke it). It cannot take back the two equipment keys the phone already received while it was the master phone. Anyone holding that phone could still talk to the breaker on the home network or write inverter settings. Do these steps in order.

1. **Revoke the phone** on the server's owner page (Phones, Revoke). If it was the master phone, make another phone the master.
2. **Change the Tuya local key.** In the Tuya (or Smart Life) app remove the breaker and add it again. This creates a new local key and invalidates the old one. Then enter the new local key on the server vault (typed by you on the server, never in chat or a file in the repository).
3. **Change the Smart Solar key.** Ask the provider (smartsolar.net.pk) to issue a new inverter API key, or change the account password if the key follows it. Put the new key in the server vault the same way.
4. **Tell the phones.** Open the app on each remaining phone; the new keys arrive from the server when that phone is the master.
5. **Check.** The old phone's access must fail: the app on the other phone should show the breaker and inverter readings, and the lost phone should show "no longer enrolled".

Until step 2 and 3 are done the lost phone should be treated as holding working keys. This is a known limit; real breaker switching must not be enabled before this procedure has been tried once.
