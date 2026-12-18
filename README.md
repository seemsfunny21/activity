# Activity — smartwatch and personal activity viewer

This project has three surfaces: a public demo, an Android Health Connect app that can securely pair with a signed-in Voltes cycling profile, and a desktop import viewer.

## Privacy and data boundaries

- **Public GitHub Pages** (`https://seemsfunny21.github.io/activity/`) is demo-only. Real imports and exports are disabled outside the private loopback viewer. Do not enter real health data there.
- **Android** reads only Health Connect record types for which the user has granted permission. Local history is kept encrypted in app-private storage. The user explicitly pairs each destination separately; manual sync reads deduplicated daily step totals and sends them to authorized destinations. After a successful manual sync or pairing, opt-in background sync is scheduled every 6 hours when network connectivity is available, provided the required Health Connect background permission remains granted. Only daily aggregate steps are uploaded; heart rate, sleep, oxygen saturation, calories, GPS routes and other private history are not uploaded.
- **Desktop** runs a local server bound to `127.0.0.1:8765`. Imported records remain in memory for that session; they are not saved automatically. Export an encrypted `.activity` backup before closing the viewer.
- Pairing uses a random, single-use code that expires after five minutes. The APK exchanges it for a member session and stores that session encrypted with Android Keystore. No member password is sent to or stored in Activity.

Never commit real health records, exports, backups, passwords, or screenshots containing personal health information.

## Implemented

### Android / Health Connect

- The native Activity launcher includes direct buttons for the existing Voltes and Zelda Traveler web apps. Each opens inside its own Android WebView screen; the app repositories and web interfaces remain independent. Android Back returns through page history and then to Activity. The native **Συγχρονισμός** button continues to use the existing Health Connect flow for all destinations the user has explicitly paired.

- Permission-gated reads for steps, heart-rate samples, resting heart rate, oxygen saturation, sleep-session duration, active calories, and exercise/distance records.
- Manual local sync for the latest 7 or 30 days; when paired with Voltes, daily aggregate step totals are uploaded for automatic rewards.
- Manual sync: one user action reads the last 7 days of Health Connect aggregate steps once and sends the same daily rows to all authorized destinations. After a successful manual sync or pairing, the app opts in to a unique WorkManager job that repeats every 6 hours with a network constraint. The worker checks that background sync remains enabled, at least one destination is connected, Health Connect is available, and the background steps permission is granted; it uploads only the same 7-day daily-step aggregates. Clearing local history cancels the scheduled worker. Pairing a Zelda destination does not immediately upload data; the first user-triggered sync is still required.
- Atomic app-private JSON history, a local read-only dashboard, and password-protected backup export.
- Activity update check (v2.2): checks the GitHub `latest` release at most every 6 hours on app open, once daily in the background with a network constraint, and manually from Settings. A newer version shows a dialog/notification; one tap downloads it, verifies SHA-256, package, version and the same signing certificate as the installed app, then opens Android installation over the existing app keeping data.
- Zelda widget logout clear (v2.2): the native bridge handles `clearWidgetState`, and `clearPlayerToken` (logout) also clears the previous player's widget goal, chapter, area, bonuses, map/fog, battle and Chronicle. Device steps and the per-widget transparent option stay; appearance and battery behaviour are unchanged.
- Daily step totals use Health Connect aggregation across authorized sources, allowing Health Connect to apply its source-priority and overlap-deduplication rules. Other raw health records retain their originating app package as source metadata; this does not verify a physical watch model.
- Sleep is represented as session duration, not validated sleep stages.

### Desktop / file import

- Imports Activity JSON v1 and Apple Health `export.xml` (after the Apple ZIP is extracted).
- Imports password-protected `.activity` backups and can create new encrypted backups.
- Backup format: AES-256-GCM, 128-bit authentication tag, PBKDF2-HMAC-SHA256 with 600,000 iterations, random 16-byte salt and 12-byte IV. Use a unique password of at least 12 characters and keep it separately.
- Data is held in memory during the local viewer session; browser storage is not used.

### Cycling

- Health Connect Biking sessions are imported locally when the source app publishes them. The Activity dashboard lists those sessions and can fill the ride interval automatically.
- Heart-rate samples are matched to the selected ride interval using a separately selected source (for example, GloryFit). Manual start/end entry remains available as a fallback.
- To connect Strava on Android: Strava → You → Settings → Manage Apps and Devices → Health Connect, then enable the connection and grant the relevant permissions. Strava documents syncing GPS activity time, distance, and calories to Health Connect. Activity still depends on Health Connect exposing a Biking session and associated distance records for that activity.
- Only Biking sessions are classified as cycling; walking/running are not included. No exercise GPS route is read. There is no direct Strava OAuth/API connection. Only daily aggregate steps are sent to Voltes for the steps reward.
- Apple Health XML / JSON may contain cycling distance when the source export provides it; Apple Health import remains file-based.

## Watch compatibility

This is **not yet verified for every watch brand**. A watch can contribute data only when its companion app writes the supported record types to Android Health Connect or provides a supported export file. Direct Bluetooth pairing and brand-specific cloud APIs (including direct Garmin, Huawei, Zepp, Mi Fitness, Samsung Health, Fitbit or GloryFit integrations) are not implemented. GloryFit is supported indirectly when it writes step records into Health Connect. Apple Health is currently file-export based; there is no native iOS app or automatic Apple Health connection.

## Tests and build

Run from the repository root:

```sh
node tests/core.test.cjs
node tests/vault.test.cjs
node --check core.js
node --check adapters.js
node --check sw.js
node --check vault.js
node tests/index-syntax.test.cjs
gradle -p android :app:assembleDebug --no-daemon
```

**CI verification (2026-12-02):**
- The web job passed: 26 core regression checks, 7 encrypted-backup checks, JavaScript syntax checks, and inline dashboard script parsing.
- The Android debug APK built successfully using Android Gradle Plugin 8.10.1, Gradle 8.11.1, and compile SDK 36.
- The generated APK was inspected with `aapt dump permissions`: it contains `android.permission.INTERNET` for the authenticated Voltes daily-step sync, plus the required Health Connect permissions.
- GitHub Actions uploads the APK as the `activity-bridge-debug` artifact and publishes it as the `latest` public GitHub Release asset. It is a debug build for device testing, not a Play Store/release-signed package.

The Android debug APK is built at `android/app/build/outputs/apk/debug/app-debug.apk`. Every successful push to `main` also publishes the latest build as a public GitHub Release asset: [Download Activity APK](https://github.com/seemsfunny21/activity/releases/download/latest/activity.apk).

## Still requires physical-device acceptance

- Install the debug APK on the Android phone and verify the app opens.
- Grant only the Health Connect data permissions you want to share with Activity.
- Confirm the watch's companion app has synced data into Health Connect, then verify actual steps, heart rate, resting heart rate, SpO2, sleep and calories against the source app. Not all watches expose every metric.
- Verify immediate sync, Health Connect deduplication against the watch and phone, local history retention, and encrypted backup/restore on real devices.
- Watch-specific metric coverage is unknown until tested with the actual watch and its companion app.

Signing continuity is required for safe in-place updates. Do not generate a replacement key or uninstall the installed app to work around a signing failure. Verify the signing certificate matches the installed app before installing an update. See [Android APK signing notes](ANDROID_SIGNING_NOTES.md).

This is a personal activity viewer, not a medical device.
