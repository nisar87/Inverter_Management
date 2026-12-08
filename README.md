# Solar Master

Personal Android app for a home solar inverter that reports to Smart Solar (smartsolar.net.pk).

- Live power-flow dashboard with a permanent notification showing whether grid is on or off
- Two-meter unit counting with a per-meter limit, forecast and change reminders
- Alerts for grid failure, overload, battery, temperature, faults, offline device and more
- Daily history and power curves
- Change inverter settings behind a passcode, with a settings advisor

## Install

Open the **Releases** page of this repository and download the newest `SolarMaster-*.apk` on the phone.
On first start, paste the API key from iSetting → API Access.

The API key is never stored in this repository; it is kept encrypted on the phone.

## Build

Every push to `main` builds the APK with GitHub Actions (`.github/workflows/build.yml`).
