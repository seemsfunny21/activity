# Android APK signing — investigation and permanent notes

Last checked: 2026-12-17  
Repository: `seemsfunny21/activity`  
Workflow: `.github/workflows/checks.yml`

## Confirmed findings

1. The standalone Android app is built by this repository. Its Gradle signing configuration reads these environment variables:
   - `ACTIVITY_KEYSTORE_PATH`
   - `ACTIVITY_KEYSTORE_PASSWORD`
   - `ACTIVITY_KEY_ALIAS`
   - `ACTIVITY_KEY_PASSWORD`

2. The GitHub Actions workflow maps repository Actions secrets into those variables. It accepts either naming family:
   - `ANDROID_KEYSTORE_BASE64` or `ACTIVITY_KEYSTORE_BASE64`
   - `ANDROID_KEYSTORE_PASSWORD` or `ACTIVITY_KEYSTORE_PASSWORD`
   - `ANDROID_KEY_ALIAS` or `ACTIVITY_KEY_ALIAS`
   - `ANDROID_KEY_PASSWORD` or `ACTIVITY_KEY_PASSWORD`

3. **A GitHub Actions secret is scoped to its repository (or to an explicitly selected Environment); it is not automatically shared with another repository.** The signing secrets must be available to the workflow running in `seemsfunny21/activity`. If they were previously configured in `seemsfunny21/zeldatraveler` or another repository, that alone does not make them available here. If they were stored as Environment secrets, the job must select that Environment.

4. The Activity workflow run on 2026-12-17 (run #180, commit `ee7edb7203487066f7b598a99c9768c9a851fe83`) logged all four mapped signing environment variables as empty. It explicitly reported:
   `Stable signing key is not configured. Building a debug-signed APK for CI only; publishing is disabled.`
   The APK build and permission/signature checks passed, but the **Publish latest APK download** step was skipped.

5. The 2026-12-15 run for commit `772f17348c36ebdbea30b391471662d5e19dfe2e` showed the same missing-signing condition. This is not an Android compilation failure; it is a signing-secret availability/configuration issue for the Activity workflow.

6. The current workflow does **not** read an `ANDROID_RELEASE_SIGNING_ENABLED` variable. Setting that variable alone cannot supply the keystore or passwords and cannot enable publication.

7. The public `latest` release asset was last updated on 2026-12-14. The successful 2026-12-17 CI run did not replace it.

## Permanent safeguards

- Never create or rotate a signing key just to get CI green. Reuse the existing key that signed the installed Activity app.
- Never commit the keystore, passwords, Base64 key material, or secret values to the repository or logs.
- Do not ask the user to reinstall/uninstall the current APK or clear app data while signing continuity is unresolved.
- A new APK is safe to install as an update only after its signing certificate is verified to match the currently installed app's certificate.
- A successful debug build is not proof that a stable-signed APK was published. Check the workflow's signing step and the publish step separately.

## Resolution checklist

1. Make the already-existing signing secrets available to the `seemsfunny21/activity` Actions workflow (repository-level secrets, or an Environment explicitly selected by the job). Do not create a new key.
2. Run the workflow and confirm the stable-signing restore step reports all four values present without printing their contents.
3. Validate that the decoded keystore opens and contains the configured alias.
4. Build the APK, inspect its signing certificate SHA-256, and compare it with the certificate of the installed/known-good Activity APK.
5. Confirm **Publish latest APK download** succeeds and that the release asset timestamp/hash changes.
6. Only then perform the on-device update and login/step-sync acceptance tests.

## Status

**Root cause category confirmed; permanent fix not yet complete.** The 2026-12-17 logs prove the Activity workflow received no signing values. The actual location/scope of the user's existing secrets cannot be read through the GitHub integration, and their values must remain private. Do not mark signing resolved until a new Activity workflow run receives the existing key, validates its certificate, and publishes the matching signed APK.
