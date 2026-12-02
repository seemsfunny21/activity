# Activity — smartwatch and personal activity viewer

This project has three surfaces: a public demo, an Android Health Connect app that can securely pair with a signed-in Voltes cycling profile, and a desktop import viewer.

## Privacy and data boundaries

- **Public GitHub Pages** (`https://seemsfunny21.github.io/activity/`) is demo-only. Real imports and exports are disabled outside the private loopback viewer. Do not enter real health data there.
- **Android** reads only Health Connect record types for which the user has granted permission. Local history is kept in app-private storage. When the user explicitly pairs Activity from their signed-in Voltes profile, only daily aggregate step totals are sent to Voltes for rewards; heart rate, sleep, oxygen saturation, calories, GPS routes and other private history are not uploaded.
- **Desktop** runs a local server bound to `127.0.0.1:8765`. Imported records remain in memory for that session; they are not saved automatically. Export an encrypted `.activity` backup before closing the viewer.
- Pairing uses a random, single-use code that expires after five minutes. The APK exchanges it for a member session and stores that session encrypted with Android Keystore. No member password is sent to or stored in Activity.

Never commit real health records, exports, backups, passwords, or screenshots containing personal health information.

## Implemented

### Android / Health Connect

- Permission-gated reads for steps, heart-rate samples, resting heart rate, oxygen saturation, sleep-session duration, active calories, and exercise/distance records.
- Manual local sync for the latest 7 or 30 days; when paired with Voltes, daily aggregate step totals are uploaded for automatic rewards.
- Optional WorkManager background sync on a 24-hour interval, initially delayed toward 22:00 Europe/Athens. When a Voltes account is paired and Health Connect background permission is granted, the worker also syncs daily aggregate steps to the matching member. Android may defer execution; this is not an exact-time guarantee and does not cause the watch/vendor app to sync.
- Atomic app-private JSON history, a local read-only dashboard, and password-protected backup export.
- The Android bridge identifies a source by the originating app package, not by a verified physical watch model.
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

This is **not yet verified for every watch brand**. A watch can contribute data only when its companion app writes the supported record types to Android Health Connect or provides a supported export file. Direct Bluetooth pairing and brand-specific cloud APIs (including direct Garmin, Huawei, Zepp, Mi Fitness, Samsung Health, Fitbit or GloryFit integrations) are not implemented. Apple Health is currently file-export based; there is no native iOS app or automatic Apple Health connection.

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

**CI verification (2026-11-30):**
- The web job passed: 26 core regression checks, 7 encrypted-backup checks, JavaScript syntax checks, and inline dashboard script parsing.
- The Android debug APK built successfully using Android Gradle Plugin 8.10.1, Gradle 8.11.1, and compile SDK 36.
- The generated APK was inspected with `aapt dump permissions`: it contains the required Health Connect permissions and **does not contain `android.permission.INTERNET`**. `ACCESS_NETWORK_STATE` is present, but that permission does not grant internet access.
- GitHub Actions uploaded the APK as the `activity-bridge-debug` artifact. It is a debug build for device testing, not a Play Store/release-signed package.

The Android debug APK is built at `android/app/build/outputs/apk/debug/app-debug.apk`. Every successful push to `main` also publishes the latest build as a public GitHub Release asset: [Download Activity APK](https://github.com/seemsfunny21/activity/releases/download/latest/activity.apk).

## Still requires physical-device acceptance

- Install the debug APK on the Android phone and verify the app opens.
- Grant only the Health Connect data permissions you want to share with Activity.
- Confirm the watch's companion app has synced data into Health Connect, then verify actual steps, heart rate, resting heart rate, SpO2, sleep and calories against the source app. Not all watches expose every metric.
- Verify manual sync, the approximate background schedule, local history retention, and encrypted backup/restore on real devices.
- Watch-specific metric coverage is unknown until tested with the actual watch and its companion app.

The published APK is currently debug-signed for direct testing and installation. For Google Play distribution, configure a private release-signing key and a production release build.

This is a personal activity viewer, not a medical device.
