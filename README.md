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
- **Rusty**, the car AI companion, lives on the dash where the rev dial was: an animated mechanic (idle with his doughnut, hand to his ear when listening, chatting when he answers, glowing amber/red on car warnings, dimmed at night). Tap him to talk, long-press for his settings (wake mode, Claude and ElevenLabs keys, voice, mic, name, voice-note comments, swearing). Claude is the brain and gets the live car data with every question.
- **📱 Car / 📱 iPhone** button (top-left, under the Wi-Fi button): hands the car radio's Bluetooth to the iPhone and back. The OBD dongle stays connected.
- Phone battery percentage next to the clock (⚡ when charging), with the live charging current (+mA gaining, −mA in amber = losing charge on the cable).
- **Battery saver**: if the car cable can't keep up for ~30 s, the dongle is read once a second (Rusty keeps animating); it switches back once it's charging properly again.
- **Where we are** (GPS, while the car's on): a round **speed-limit sign** next to the clock (amber when you're over; tap it for the street, camera and cheapest-fuel info). Rusty says **"Camera in 300 yards, it's a 30"** for fixed speed cameras ahead (OpenStreetMap data – no mobile vans), knows the street and area, and notices when you're stuck at **traffic lights**, a **level crossing** or in **stop-start traffic**, and passes comment. He nags if you stay over the limit. Turn the camera warnings and comments off in Setup.
- **Cheapest fuel**: with a free Fuel Finder developer login (Setup → Cheapest fuel), Rusty knows today's cheapest unleaded nearby and tells you when the fuel light comes on.
- **Screen off when the car is off**: about 20 seconds after the phone stops charging, the screen switches off (needs the C1 Dash USB pop-up helper switched on in Accessibility). The wait rides out the power blip while the engine cranks.
- **Dim phone screen everywhere while charging** (Setup, on by default): sets the phone's own brightness to the lowest and auto-brightness off while it's charging in the car, and puts it back when unplugged. The radio's mirrored picture isn't affected. Needs "Modify system settings" allowed for C1 Dash (asked once).
- **Get Claude app** (Setup): the car phone has no Play Store, so this opens the Claude by Anthropic APK download page (APKCombo, looked up by package name) in the browser; tap the downloaded APK to install. Once installed it says **Open Claude app** instead.
- Landscape, full screen, keeps the screen awake, reconnects on its own.

Every push to `main` builds an APK through GitHub Actions and publishes it as a release.
