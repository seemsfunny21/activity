# Δραστηριότητα / Activity

Universal smartwatch data viewer — initial local-only prototype.

Open `index.html` from a local web server or GitHub Pages when enabled. No account or network is required for importing data. Personal health data must never be committed to this public repository. Browser storage is device/browser-specific and is not encrypted by this app; use a trusted personal device. Export JSON backups to transfer manually between devices. Clearing browser data removes local records. No cloud, Bluetooth, native Health Connect or Apple Health connection is implemented yet.

## Import contract (v1)

JSON object: `{ "version": 1, "records": [...] }`. Each record has `source` (stable unique source label, e.g. `GloryFit/R10`), `type`, `start` and `end` (ISO timestamps with timezone), `value` (number), optional `id` (stable source record ID). Types and fixed units: `steps` count, `heart_rate` bpm, `resting_heart_rate` bpm, `spo2` percent, `sleep` minutes, `active_calories` kcal, `cycling_distance` km. Use nonoverlapping interval totals for steps, sleep, calories and distance. Sleep is attributed to the date of awakening; other records to their start date, Europe/Athens. Intervals spanning days should be split upstream, except sleep. Each summary uses one source at a time; no sums across overlapping sources. Overlapping totals from one source are flagged instead of summed. Heart rate uses sample mean, not time-weighted average.

Planned: Android Health Connect native bridge, Apple Health native bridge, brand-specific adapters where permitted, private authenticated multi-device sync, cycling integration with explicit consent. Compatibility depends on the source actually writing/exporting the data. No actual watch compatibility has been verified. This is not a medical device.

## Version 0.3 status

Web: compact four-tab interface, date navigation, per-metric daily graphs, PWA shell, JSON and Apple Health export.xml import (20 MB cap; unzip manually). Apple sleep stages are imported individually, attributed to the date each interval ends; night-level grouping is not implemented. Unsupported records are reported as skipped. Source labels are not a guarantee of distinct physical devices. No cross-source deduplication.

Android: source project in android/ reads permitted Health Connect records for 7 or 30 days and exports JSON via Android's file picker. It does not have network permission. Sleep records represent session duration rather than confirmed time asleep. Native build is configured in GitHub Actions but must be verified before APK use. No automatic/background read, direct Bluetooth, cycling-distance import from Health Connect or cloud sync yet.

Privacy blocker: GitHub Pages projects under seemsfunny21.github.io share an origin. This prototype must be used only with synthetic data until a dedicated isolated origin or a suitably isolated native app is provided. No real health data in repository, CI, or shared apps. Local browser quota and multi-tab concurrency are not fully tested. Automatic sync and native Apple Health integration are future work.

Tests: run node tests/core.test.cjs (24 regression checks); GitHub Actions also defines an Android debug build. Physical watch data availability remains unverified.

## Version 0.4 — current status (supersedes earlier status)

Public Pages is demo-only; real imports are disabled. The private desktop viewer runs from a trusted local copy using Python 3: download repository ZIP, extract, run `python desktop.py`, use http://127.0.0.1:8765/ . Imports stay in memory, not browser storage. Save an encrypted .activity backup before closing or refreshing. Do not upload health data to the repository. Older prototypes may have left unencrypted localStorage records; clear only the specific activity.records.v1 key after making a backup if required. Public and local viewers are not automatically synchronized.

Android source now has app-private atomic JSON history (OS sandbox and device encryption, not app-level encryption), manual 7/30-day reads, opt-in WorkManager 24-hour periodic read starting approximately 22:00 Athens, local-only dashboard, and password-protected backup. Background timing is inexact and does not guarantee watch-to-vendor-app sync. Data origin is package-based, not physical watch identity. Source deletions are not automatically propagated. Android build, native interop, physical devices, cancellation/deletion races and large history remain to be verified. No automatic cloud sync, no native iOS app and no direct vendor Bluetooth integration. iOS export.xml is file-based only.

Portable backup: AES-256-GCM, 128-bit tag, 16-byte random salt, 12-byte random IV, PBKDF2-HMAC-SHA256 600000 iterations, UTF-8 AAD activity-vault-v1, hex fields. Password at least 12 characters. Browser crypto tests passed in Node 22 on the exact vault.js blob; Android interoperability requires a build/device check. Desktop is a manual encrypted transfer, not automatic cloud synchronization. Run node tests/core.test.cjs and node tests/vault.test.cjs.
