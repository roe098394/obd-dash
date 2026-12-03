# C1 Dash (obd-dash)

Android dashboard for the 2007 Citroën C1, built for the Huawei P30 Pro mirrored onto the car's radio.

- Connects to a Bluetooth ELM327 dongle (pair it first, usually PIN 1234 or 0000).
- Shows speed (mph), revs, coolant, intake air, engine load, throttle and battery voltage.
- Today's miles, worked out from speed, resets itself at midnight (or with **Reset today**).
- **Faults** reads stored fault codes and can clear them (ignition on, engine off).
- **Wi-Fi symbol** button (top-left) joins the iPhone's Personal Hotspot: first press asks for its name and password (hold to change). With the auto-tap helper on (Setup), it switches Wi-Fi on, taps the hotspot and types the password itself. Green = on Wi-Fi, amber = looking.
- Phone battery percentage next to the clock (⚡ when charging).
- Landscape, full screen, keeps the screen awake, reconnects on its own.

Every push to `main` builds an APK through GitHub Actions and publishes it as a release.
