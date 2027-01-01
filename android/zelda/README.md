# Ζelda — standalone Android app (v4.0, rebuilt from scratch)

Separate program from the Activity launcher. Activity (`:app`,
`gr.seemsfunny.activitybridge`, v2.5) is unchanged and stays the app-choice
launcher (ποδηλασία / Zelda / τρέξιμο / υγεία). This module (`:zelda`) is
only Zelda Traveler.

- **Package:** `gr.seemsfunny.zelda` · **Label:** `Ζelda` (Greek Ζ) ·
  **versionCode 31 / versionName 4.0** (upgrades the published 30 / 3.0).
- **Opens straight into** `https://seemsfunny21.github.io/zeldatraveler/`.
- **Same signing key** as the previous zelda.apk (zeldatraveler release
  secrets), v1+v2 schemes, so it installs **over** the old Ζelda keeping
  WebView storage (account/progress), paired-device and player tokens,
  widgets and the encrypted local health history. Storage file
  names, preference keys, Keystore aliases, component class names and the
  `ZeldaNative` web-bridge messages are intentionally identical to v3.0.
- **First opening** asks Health Connect permissions **before** the game
  page loads (no intro/login first). Refusal still opens the game and is
  not re-asked on launch; grant later from Ρυθμίσεις → Βήματα in the game.
- **Steps** sync as before: Health Connect daily aggregates → `zelda-account`
  (`zeldaDeviceSync`) when paired, on launch, from the steps deep link, and
  every 6 hours in the background (with background permission). Only daily
  step totals leave the phone.
- **Sleep and other metrics** are collected into the encrypted local
  history and exposed to the game page through the origin-scoped bridge
  message `getHealthSummary`. They are never uploaded.
- Widgets (1x4/2x4/4x4/battle) and the verified self-updater
  (zelda-update.json → zelda.apk only) are preserved. Battle reminder
  notifications were removed end-to-end (web bridge, worker and the
  battle-only permission request); legacy reminder work/notification/
  channel are cancelled on upgrade. Owed battles stay as map avatars.

## Health Connect permissions asked (read-only, each optional)

| Permission | Why |
|---|---|
| Steps | Game progress |
| Distance | Walking distance |
| Floors climbed | Stairs |
| Elevation gained | Hills/ascent |
| Active calories | Activity energy |
| Total calories | Daily energy |
| Exercise | Workout type + duration (never GPS route) |
| Speed | Walking/running pace |
| Sleep | Sleep duration |
| Heart rate | Watch heart rate |
| Resting heart rate | Recovery baseline |
| Heart rate variability (RMSSD) | Recovery |
| Oxygen saturation (SpO2) | Watch vitals |
| Respiratory rate | Breathing rate in sleep |
| VO2 max | Fitness level |
| Read health data in background | 6-hour step sync + widget refresh while closed |

Not asked: GPS exercise routes, weight/body composition, blood pressure,
blood glucose, body temperature, nutrition, hydration, menstrual data,
health-data history, and any write permission.

Plus `INTERNET` (game + step upload + update check), `POST_NOTIFICATIONS`
(update notice only) and `REQUEST_INSTALL_PACKAGES`
(verified self-update), as in the previous version.

## Build

```sh
gradle -p android :zelda:assembleRelease --no-daemon
# Published by .github/workflows/zelda-apk.yml in seemsfunny21/zeldatraveler
# to its "latest" release: zelda.apk + zelda.apk.sha256 + zelda-update.json
# output: android/zelda/build/outputs/apk/release/zelda-release.apk
```

Release signing comes from the zeldatraveler repository secrets
(`ANDROID_KEYSTORE_*`, exposed to Gradle as `ACTIVITY_KEYSTORE_*`).
Without them the build is unsigned/debug-signed and must not be published.
