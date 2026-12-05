# DHOOTA One (Offline Emergency SOS & Controlled Store-Carry-Forward Mesh)

DHOOTA One is an offline-first Android emergency SOS and volunteer carrier relay application built with Kotlin, Jetpack Compose, Room (with AES-256-GCM local encryption backed by Android Keystore), ECDSA P-256 / RSA-2048-OAEP cryptographic messaging, and Google Nearby Connections (`Strategy.P2P_CLUSTER`).

## Offline Guarantee & Scope

- **No `INTERNET` permission** in the merged APK manifest: guest SOS creation, nearby peer discovery/handshake, cryptographic signing/encryption, local Room custody persistence, and store-carry-forward relay operate with zero internet, SIM, Firebase, or cloud dependency.
- **Included roles:** **SOS mode** (victim self-SOS, guest initiation without login, bystander reporting, real GPS status `LIVE` / `LAST KNOWN` / `UNAVAILABLE` / `USER-PROVIDED`) and **Carrier mode** (opt-in volunteer store-carry-forward relay with bounded Spray-and-Wait replication, destination policy checks, and off-grid compass radar).
- **Not implemented yet (future milestones):** DHOOTA Care institutional PHC/responder portal, hospital CA/PKI key servers, automated `112`/`108` exit-gateway dispatch, and ISL/sign-language guidance.

## Prerequisites

- JDK 21 (bundled Android Studio JBR works cleanly)
- Android SDK `compileSdk = 36`, `minSdk = 26`, `targetSdk = 36`
- Local Gradle distribution or Android Studio Gradle sync

## Running Automated Tests & Lint (Local JVM / Robolectric)

From the project root in PowerShell or a shell with JDK 21 on `JAVA_HOME`:

```powershell
# Run full M1-M6 unit, Room/Keystore, Compose UI, and routing experiment suite + Android Lint
gradle :app:testDebugUnitTest :app:lintDebug --rerun-tasks --console=plain
```

No `.env` file or `GEMINI_API_KEY` is used or required by DHOOTA One. (Any leftover `.env.example` is only a neutral placeholder from the original template.)

## Debug & Release Signing Configuration

- **Debug builds (`assembleDebug`):** Configured in `app/build.gradle.kts` (`signingConfigs.debugConfig`) to expect `debug.keystore` at the repository root (not committed to source control). When building locally outside Android Studio without that keystore, either provide a local `debug.keystore` or configure local Android Studio debug signing.
- **Release builds (`assembleRelease`):** Never commit `.jks`/`.keystore` files or passwords. Provide release signing credentials solely via environment variables at build time:
  - `KEYSTORE_PATH`
  - `STORE_PASSWORD`
  - `KEY_PASSWORD`
- **Backup & OS Privacy:** `android:allowBackup="false"`, `backup_rules.xml`, and `data_extraction_rules.xml` exclude local databases, DataStore preferences, and shared preferences from cloud/device backups.

## Physical-Device Validation Notice

All automated M1-M6 tests run on JVM + Robolectric + Room SQLite. Physical multi-device RF behavior (BLE/Wi-Fi Direct peer discovery, Android OEM background restrictions, hardware `AndroidKeyStore` StrongBox/TEE behavior, audio alarm over lock screen, and real GPS fixes) requires physical Android hardware testing prior to field trials.
