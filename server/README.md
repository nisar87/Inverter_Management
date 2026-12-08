# Solar Master web server (M7)

A small Node.js server (no dependencies) that asks the solar provider for the inverter status once a minute
and shows it on a web page, so extra viewers never add load on the provider's 30-requests-a-minute limit.

Not deployed yet. Do not run it next to the phone app: both would ask the provider for the status and the requests would double. Use it only if the phone is changed to read from it. To run it on any machine with Node 18 or newer:

    node hash.js <passcode of 6 or more characters>      # prints the value for PASSCODE_HASH
    SOLAR_API_KEY=... PASSCODE_HASH=... PORT=8080 node server.js

* The API key is read only from the environment. It is never written to a file or a log.
* The passcode is stored as a salted scrypt hash. Wrong tries lock out like the phone app (5 tries: 1 min, then 5, then 15).
* After a 403 from the provider nothing is sent for 65 minutes.
* Put it behind HTTPS (for example a reverse proxy) before exposing it to the internet.
* The web page is read-only. Changing inverter settings stays in the phone app.
