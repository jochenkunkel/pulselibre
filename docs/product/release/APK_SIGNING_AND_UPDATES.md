# Android APK signing and in-place updates

## Observed on Samsung Galaxy S25 (2026-11-15)

The user reported that installing the CI debug APK over an existing PulseLibre installation failed with Android's generic "App nicht installiert" message. Uninstalling PulseLibre and installing the new APK succeeded. A signing-certificate mismatch is plausible, **not confirmed**; Android's installer message alone cannot distinguish this from all other installation failures.

## Cause to investigate

GitHub Actions currently builds `assembleDebug` on ephemeral Ubuntu runners. The Android debug signing key is generated in the runner's local Android configuration and is not intentionally persisted between CI runs. Different certificates prevent Android from installing an APK over the same application ID, even if `versionCode` increases.

## Safe production-ready strategy

1. Create a dedicated PulseLibre signing key **locally**, outside Git, and store its encrypted backup securely. Never commit the keystore, passwords, private keys or signing credentials.
2. Configure a **separate** signed distribution build with GitHub Actions encrypted secrets and an explicitly configured Gradle signingConfig; do not embed any secrets in workflow logs or artifacts.
3. Verify the signing certificate SHA-256 fingerprint on consecutive artifacts using `apksigner verify --print-certs`, and verify that `versionCode` increases.
4. Because existing debug APKs may use different certificates, the **first** switch to a stable certificate may still require one uninstall, with explicit warning that app-local data is erased. Subsequent releases signed with the same key should permit in-place updates.
5. Keep debug CI build/emulator tests working independently of release-signing secrets. Do not publish an unsigned or unverified release artifact as an update.

**Status (2026-11-30):** The Gradle build now supports a conditional `stableCi` signing configuration when all four `PULSELIBRE_SIGNING_*` environment variables are present. The Android CI workflow restores the keystore from GitHub Actions secrets for non-PR runs and uploads the signed release APK only when its signing diagnostics report readiness. A signed release-update APK artifact was recorded in [workflow run #45642399702](https://github.com/jochenkunkel/pulselibre/actions/runs/45642399702) (2026-11-25). This demonstrates that signing was available for that run, **not** that the certificate remains identical across runs or that in-place updates work on the S25. Verify consecutive certificate SHA-256 fingerprints, increasing `versionCode`, and an actual in-place installation before claiming update compatibility.

## Current pre-release APK path (2027-01-01)

There is no public release channel or stable release yet. Test builds are **pre-release** artifacts only:

- Successful Android CI builds with verified signing readiness upload `pulselibre-signed-release-update-apk` (the signed release APK). The artifact is available on the corresponding GitHub Actions run page and expires after 7 days (`retention-days: 7`).
- Pull-request runs provide only the build/unit-test checks and normally do not upload the signed update APK; debug APKs are not guaranteed to share a signing certificate and are not update-compatible.
- For a local build, supply the signing configuration documented in the build workflow/secrets outside Git; never commit keystores, passwords or signing credentials.
- Verify the certificate fingerprint and `versionCode` of any downloaded artifact before using it as an update, and create a backup first.

The installation guide ([`INSTALLATION.md`](../user/INSTALLATION.md) / [`INSTALLATION.en.md`](../user/INSTALLATION.en.md)) documents this path for users.
