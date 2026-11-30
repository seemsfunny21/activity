# Activity — smartwatch and personal activity viewer

This project has three deliberately separate surfaces: a public demo, a private Android Health Connect app, and a private desktop import viewer. They are not a cloud-synchronized system.

## Privacy and data boundaries

- **Public GitHub Pages** (`https://seemsfunny21.github.io/activity/`) is demo-only. Real imports and exports are disabled outside the private loopback viewer. Do not enter real health data there.
- **Android** reads only Health Connect record types for which the user has granted permission. History is kept in app-private storage. The manifest explicitly removes the Android `INTERNET` permission; the merged APK permission list still needs build-time verification.
- **Desktop** runs a local server bound to `127.0.0.1:8765`. Imported records remain in memory for that session; they are not saved automatically. Export an encrypted `.activity` backup before closing the viewer.
- No personal health data is sent to Voltes, the shared Supabase project, the public repository, or the GitHub Pages demo. The links from the applications launcher and Voltes menu are navigation links to the public demo only.

Never commit real health records, exports, backups, passwords, or screenshots containing personal health information.

## Implemented

### Android / Health Connect

- Permission-gated reads for steps, heart-rate samples, resting heart rate, oxygen saturation, sleep-session duration, and active calories.
- Manual sync for the latest 7 or 30 days.
- Optional WorkManager background sync on a 24-hour interval, initially delayed toward 22:00 Europe/Athens. Android may defer execution; this is not an exact-time guarantee and does not cause the watch/vendor app to sync.
- Atomic app-private JSON history, a local read-only dashboard, and password-protected backup export.
- The Android bridge identifies a source by the originating app package, not by a verified physical watch model.
- Sleep is represented as session duration, not validated sleep stages.

### Desktop / file import

- Imports Activity JSON v1 and Apple Health `export.xml` (after the Apple ZIP is extracted).
- Imports password-protected `.activity` backups and can create new encrypted backups.
- Backup format: AES-256-GCM, 128-bit authentication tag, PBKDF2-HMAC-SHA256 with 600,000 iterations, random 16-byte salt and 12-byte IV. Use a unique password of at least 12 characters and keep it separately.
- Data is held in memory during the local viewer session; browser storage is not used.

### Cycling

- A private heart-rate comparison is available by entering a ride's start and end times and selecting the heart-rate source.
- This is a manual interval comparison. There is no automatic Strava OAuth/import or ride matching.
- The Android Health Connect reader does not currently import cycling distance or exercise sessions. Apple Health XML / JSON may contain cycling distance when the source export provides it.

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
gradle -p android :app:assembleDebug --no-daemon
```

The Android debug APK is expected at `android/app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the web regression tests and the Android debug build, then uploads the APK as an artifact.

## Not yet accepted as complete

- A successful CI run and downloadable APK must be confirmed.
- The merged APK must be checked to ensure it has no internet permission.
- Android installation, Health Connect permission flow, manual sync, background scheduling, backup interoperability, and actual watch data must be tested on a physical device.
- Watch-specific metric coverage is unknown until tested with the actual watch and its companion app.

This is a personal activity viewer, not a medical device.
