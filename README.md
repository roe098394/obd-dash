# C1 Dash (obd-dash)

Android dashboard for the 2007 Citroën C1, built for the Huawei P30 Pro mirrored onto the car's radio.

- Connects to a Bluetooth ELM327 dongle (pair it first, usually PIN 1234 or 0000).
- Shows speed (mph), revs, coolant, intake air, engine load, throttle and battery voltage.
- Today's miles, worked out from speed, resets itself at midnight (or with **Reset today**).
- **Faults** reads stored fault codes and can clear them (ignition on, engine off).
- **WhatsApp photos**: when someone sends you a picture on WhatsApp it fills the dash screen for 1 minute, with who sent it along the bottom. Tap the big see-through X (top right) to close it sooner. Uses the same file access as voice notes.
- **Radio** button streams your chosen station over the hotspot through the Bluetooth speaker; tap to start/stop, hold (or Setup → Radio presets) for 6 presets: tap one to play it, tap an empty one (or Change a preset) to search for a station by name.
- **Turbo** button plays a sporty V8-style engine sound through the media audio (Bluetooth speaker) that follows the revs, with a turbo "pssh" when you lift off at high revs. Tap again to stop; amber line = on.
- **Send miles to stats page** (Setup): with a GitHub key (fine-grained, Contents read & write on obd-dash), today's miles, drive/idle time and fuel go to `days/YYYY-MM-DD.json` on the `stats` branch when the engine goes off and every 10 minutes while driving. A scheduled job copies them onto the Daily stats page. The `stats` branch never triggers a build.
- **Wi-Fi symbol** button (top-left) joins the iPhone's Personal Hotspot: first press asks for its name and password (hold to change). With the auto-tap helper on (Setup), it switches Wi-Fi on, taps the hotspot and types the password itself. Green = on Wi-Fi, amber = looking.
- **Rusty** button (also its own app, *C1 Rusty*, to pin on C1 Home): the car AI companion. Big animated eyes, a strip with fuel miles left and today's earnings (tap the £ to add a job), and a big Talk button. Claude is the brain: it gets the live car data with every question, so it can act as a C1 mechanic, warn about fuel and keep a tally when you say what a job paid. ⚙ settings: how it wakes (tap to talk, wake word = its name, or always listening, with the mic muted while it talks), Claude key, optional ElevenLabs key (natural voice + hearing that works without Google), voice picker and name. Keys are typed in on the phone and never go into the app.
- **📱 Car / 📱 iPhone** button (top-left, under the Wi-Fi button): hands the car radio's Bluetooth to the iPhone and back. The OBD dongle stays connected.
- Phone battery percentage next to the clock (⚡ when charging).
- Landscape, full screen, keeps the screen awake, reconnects on its own.

Every push to `main` builds an APK through GitHub Actions and publishes it as a release.
