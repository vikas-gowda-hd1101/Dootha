# DHOOTA — Milestone 6: Full-System Hardening, Security Audit, Regression Testing & Release Readiness Report

**Application:** DHOOTA One (`com.example` / `com.aistudio.dhoota.kxrvqm`)  
**Scope:** Milestone 6 Engineering Hardening, Security/Privacy Audit, M1–M5 Regression & Release-Readiness Assessment (post-M5)  
**Environment:** Windows PowerShell 5.1 host, JDK 21 (Android Studio JBR), Gradle 9.3.1, Robolectric 4.16.1 (`@Config(sdk = [36])`), `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`  
**Workspace status:** Not a Git repository; verified directly from workspace files on disk.

---

## 1. Executive Summary & Release-Readiness Verdict

**Verdict: PARTIALLY READY — SUITABLE FOR CONTROLLED TWO-DEVICE PROTOTYPE VALIDATION ONCE SIGNING KEYSTORES ARE PROVISIONED; NOT YET READY FOR UNCONTROLLED FIELD TRIALS OR PUBLIC RELEASE.**

### Rationale backed strictly by observed evidence
- **Strong software-level foundation verified across M1–M6:** All **156 automated JVM/Robolectric tests** across 11 test classes (147 existing M1–M5/core/UI tests plus 9 new M6 hardening tests) pass with **0 failures, 0 skipped, and 0 errors**, Android Lint passes on both debug and release (`0 errors`, `68 warnings`), `compileReleaseKotlin` / `lintVitalRelease` / `mergeDexRelease` succeed, and merged debug and release Android manifests confirm zero `android.permission.INTERNET`, `android:allowBackup="false"`, and full offline emergency/relay operation.
- **Six concrete defects identified and fixed in M6:** Including a real background IO coroutine teardown race in `DhootaStateRepository` (exposed by `m5_t07` after adding M6 tests), accidental Carrier opt-in & missing location/storage state propagation in `SosLaunchActivity`, unbounded endpoint tracking and incomplete job cleanup on pause/restart in `CarrierForegroundService`, leftover hardcoded preview coordinates (`injectDebugPreviewAlert`) in `DhootaStateRepository`, empty template comments in `app/proguard-rules.pro`, and misleading AI Studio `GEMINI_API_KEY` boilerplate in `README.md`.
- **Blocking gaps before field/production deployment:**
  1. **Zero physical-device or emulator execution (`NOT TESTED`):** `adb devices -l` reported `0` attached devices/emulators; only the default template `ExampleInstrumentedTest.kt` exists under `app/src/androidTest/` (`NOT EXECUTED`). Multi-phone Nearby Connections RF pairing, Android 14–16 OEM background throttling, hardware `AndroidKeyStore` TEE/StrongBox behavior, lock-screen alarm audio override, and real GPS fixes remain unverified on hardware.
  2. **Signed APK assembly not completed locally (`BLOCKED` on missing local keystores):** `:app:assembleDebug` failed at `:app:validateSigningDebug` (`debug.keystore` absent by design), and `:app:assembleRelease` failed at `:app:packageRelease` (`my-upload-key.jks` absent / `KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD` unset).
  3. **Release minification disabled (`isMinifyEnabled = false`):** ProGuard/R8 rules were added to `app/proguard-rules.pro`, but shrinking/obfuscation remains disabled and runtime-untested in `app/build.gradle.kts`.

---

## 2. Current System Architecture & Implemented Scope

DHOOTA One combines two locally-capable emergency roles on a single offline Android application without internet, SIM, Firebase, or backend servers:
- **SOS Mode (`SosHomeScreen`, `SosScreen`, `SosLaunchActivity`, `BystanderReportScreen`, `MyAlertsScreen`):** Guest-capable (no login required), countdown with abort, immediate self-SOS or third-party bystander report, truthful GPS badge (`LIVE`, `LAST KNOWN`, `USER-PROVIDED`, `UNAVAILABLE` with accuracy & timestamp), local history, and explicit cancellation propagation.
- **Carrier Mode (`CarrierHomeScreen`, `AlertScreen`, `AlertActivity`, `CarrierForegroundService`):** Explicit opt-in volunteer store-carry-forward relay using Google Nearby Connections `Strategy.P2P_CLUSTER`, cryptographic peer verification (4-digit SAS confirmation before `TRUSTED_PEER`), destination-policy routing, bounded Spray-and-Wait replication (`forwarding_budgets` / `budget_reservations`), verified hop attestation trails, offline compass radar (`CompassSensorTracker`), alarm-stream override (`AlarmFeedbackController`), and simultaneous SOS initiation without disabling carrier participation.
- **Explicitly Out of Scope / Fail-Closed:** DHOOTA Care responder portal, verified hospital CA/PKI credentialing (`AUTHORIZED_HEALTHCARE_RECIPIENT`, `HEALTHCARE_CLUSTER` disabled in `DestinationPolicyCatalog`), automated `112`/`108` exit-gateway dispatch (`UnprovisionedExitGatewayStub`), and ISL/sign-language features.

---

## 3. Milestone Regression Verification (M1–M5)

Every previous milestone was re-verified against current source code and current post-edit test execution (not prior reports alone):

| Milestone | Source Inspection | Automated Unit/Robolectric Tests | Deterministic Simulation / Trace | Emulator | Physical Device |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **M1 (Transport Reliability)** | Inspected `TransportDeliveryTracker.kt`, `MeshRouter.kt`, `CarrierForegroundService.kt` | **PASS** — `DhootaM1TransportReliabilityTest` (11/11) + `DhootaCoreUnitTest` (15/15) | N/A | NOT TESTED | NOT TESTED |
| **M2 (Room Storage & Custody)** | Inspected `DhootaDatabase.kt`, `DhootaPersistenceCoordinator.kt`, `LocalPayloadCipher.kt` | **PASS** — `DhootaM2PersistenceAndCustodyTest` (24/24) | N/A | NOT TESTED | NOT TESTED |
| **M3 (Identity, Trust, Crypto)** | Inspected `DeviceIdentityManager.kt`, `MessageSecurityEngine.kt`, `PeerTrustManager.kt` | **PASS** — `DhootaM3SecurityAndIdentityTest` (36/36) | N/A | NOT TESTED | NOT TESTED |
| **M4 (Controlled Relay & Lifecycle)** | Inspected `ControlledReplicationManager.kt`, `DestinationPolicyAndRoutingEngine.kt`, `EmergencyLifecycleManager.kt`, `NotificationAndFeedbackManager.kt`, `ExitGatewayContract.kt` | **PASS** — `DhootaM4ControlledRelayAndLifecycleTest` (35/35) | **PASS** — `DhootaM4RoutingExperimentsTest` (1/1 covering 8 deterministic multi-hop topology scenarios) | NOT TESTED | NOT TESTED |
| **M5 (End-to-End Workflows & UI)** | Inspected `MainActivity.kt`, `SosLaunchActivity.kt`, `AlertActivity.kt`, UI screens, `PermissionAndRadioHelper.kt` | **PASS** — `DhootaM5EndToEndIntegrationTest` (18/18) + `DhootaUiTest` (5/5) + sample tests (2/2) | N/A | NOT TESTED | NOT TESTED |

---

## 4. Files Inspected

- **Build & Config:** `app/build.gradle.kts`, `gradle/libs.versions.toml`, `gradle.properties`, `.gitignore`, `.env.example`, `README.md`, `app/proguard-rules.pro`
- **Manifests & XML:** `app/src/main/AndroidManifest.xml`, `app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml`, `app/build/intermediates/merged_manifests/release/processReleaseManifest/AndroidManifest.xml`, `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml`, `app/src/main/res/xml/shortcuts.xml`, `app/src/main/res/values/strings.xml`, `app/schemas/` (`2.json`, `4.json`)
- **Core & Transport:** `DhootaStateRepository.kt`, `DhootaModels.kt`, `TransportDeliveryTracker.kt`, `MeshRouter.kt`, `DhootaProtocol.kt`
- **Persistence & Migrations:** `DhootaDatabase.kt`, `DhootaPersistenceCoordinator.kt`, `LocalPayloadCipher.kt`
- **Security & Crypto:** `DeviceIdentityManager.kt`, `MessageSecurityEngine.kt`, `PeerTrustManager.kt`
- **Routing & Lifecycle:** `ControlledReplicationManager.kt`, `DestinationPolicyAndRoutingEngine.kt`, `EmergencyLifecycleManager.kt`, `ExitGatewayContract.kt`
- **Android Components & UI:** `MainActivity.kt`, `SosLaunchActivity.kt`, `AlertActivity.kt`, `CarrierForegroundService.kt`, `AlarmFeedbackController.kt`, `CompassSensorTracker.kt`, `PermissionAndRadioHelper.kt`, `AlertScreen.kt`
- **Prior Reports & Test Suites:** `docs/milestones/M1..M5`, `DhootaM2PersistenceAndCustodyTest.kt`, `DhootaM3SecurityAndIdentityTest.kt`, `DhootaM4ControlledRelayAndLifecycleTest.kt`, `DhootaM5EndToEndIntegrationTest.kt`

---

## 5. Files Modified or Created in M6

| File | Action | Summary of Change |
| :--- | :--- | :--- |
| `app/src/main/java/com/example/SosLaunchActivity.kt` | Modified | Switched side-key launcher from `CarrierForegroundService.start(...)` to `startForSos(...)`; added `locationUnavailableReason` lookup and `localStorageError` UI propagation. |
| `app/src/main/java/com/example/service/CarrierForegroundService.kt` | Modified | Added `MAX_TRACKED_ENDPOINTS = 256` cap in `onEndpointFound`, cleared stale discovered/pending maps and fallback jobs on `scheduleNearbyRestart`, and extracted `clearEndpointTrackingAndJobs()` invoked on `stopNearbyAndSelf()` and `onDestroy()`. |
| `app/src/main/java/com/example/core/DhootaStateRepository.kt` | Modified | Removed dead `injectDebugPreviewAlert()` (with hardcoded sample name & coordinates); cancelled in-flight `scope` children cleanly in `resetForTest()` and added closed-DB/cancellation guards on background async Room coroutines (`persistAttemptAsync`, `persistScheduledActionsAsync`, `onPeerConnected` flush). |
| `app/proguard-rules.pro` | Modified | Replaced commented template with DHOOTA R8/ProGuard keep rules for Room (`@Entity`, `@Dao`, `RoomDatabase`), Nearby (`com.google.android.gms.nearby.**`), Coroutines, enums, `DhootaMessage`, `ProtectedEmergencyPayload`, and stack-trace attributes. |
| `README.md` | Modified | Replaced AI Studio `GEMINI_API_KEY` / `.env` boilerplate with accurate DHOOTA One architecture, offline guarantee, Gradle test/lint commands, env-var release signing config, and hardware validation notice. |
| `app/src/test/java/com/example/DhootaM6HardeningAndReleaseAuditTest.kt` | Created | Added 9 M6 Robolectric/JVM audit & regression tests covering offline manifest, RSA-OAEP MGF1-SHA1 + 64-bit `nodeId` collision pinning, PII-free logs, concurrent copy-budget race, relay edge cases, full v1→v4 migration chain, keystore invalidation fail-closed behavior, FGS/side-key bounds, and production boundary checks. |
| `docs/milestones/M6_SYSTEM_HARDENING_AND_RELEASE_READINESS_REPORT.md` | Created | This formal M6 hardening, audit, and release-readiness report. |

---

## 6. Security & Privacy Audit Findings

- **Device Identity & Private Keys (`DeviceIdentityManager.kt`):**
  - **PASS:** ECDSA P-256 (`SHA256withECDSA`) and RSA-2048 keys live in `AndroidKeyStore`; Room `device_identity` stores only `nodeId`, Base64 public keys, and SHA-256 fingerprints.
  - **PASS:** Key invalidation (`KeyPermanentlyInvalidatedException`) or unexpected key replacement fails closed cleanly without silent regeneration or wiping stored encrypted data.
- **RSA-OAEP Parameter Compatibility (`DeviceIdentityManager.kt:107-122, 277-278`):**
  - **VERIFIED INTENTIONAL COMPATIBILITY CHOICE:** Cipher transformation `"RSA/ECB/OAEPWithSHA-256AndMGF1Padding"` uses `OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)` and keygen `.setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)` to preserve compatibility with Android Keystore Keymaster across API 26–34 (`setMgf1Digests` requires API 35+). Both wrap and unwrap specify identical parameters; wrapped payload is a single random 256-bit AES CEK and SHA-256 remains the main digest.
  - **Minor documentation discrepancy (Non-blocking):** Class docstrings in `DeviceIdentityManager.kt:217` and `MessageSecurityEngine.kt:356` plus lines 52 and 97 of `M3_SECURITY_AND_IDENTITY_REPORT.md` use `"RSA-2048 OAEP-SHA256"` shorthand without repeating `"MGF1-SHA1"` (whereas line 66 of M3 report states `MGF1ParameterSpec.SHA1` explicitly). Left crypto code untouched to maintain full protocol compatibility.
- **64-Bit Truncated `nodeId` Collision Evaluation (`DeviceIdentityManager.kt:140-145`):**
  - **VERIFIED & SAFE UNDER PINNING:** `deriveNodeId()` computes 8 bytes (64 bits / 16 lowercase hex chars) of `SHA-256("dhoota-node-v2:" || signingPublicKeyBytes)`. While birthday collisions over unpinned keys occur at ~$2^{32}$ keys (and `trusted_peers` uses `@PrimaryKey val nodeId: String`), impersonating an already-pinned peer or colliding on reconnect fails closed because `verifyAndPinPeerIdentity()` verifies **full 256-bit** `signingKeyFingerprint` and `encryptionKeyFingerprint` (`KeyMismatchRejected`), and `verifyOriginSignature()` validates full embedded public keys. Tested in `m6_02`.
- **Peer Trust & Authorization Separation (`PeerTrustManager.kt`, `DestinationPolicyAndRoutingEngine.kt`):**
  - **PASS:** Unknown peers trigger `RequireUserVerification` (manual 4-digit code confirmation); rejected/revoked peers trigger `RejectPeer`; `selfDeclaredRole` is ignored for encryption access, alert gating, and routing.
- **Message Integrity, Signatures, Encryption & Replay (`MessageSecurityEngine.kt`):**
  - **PASS:** Length-prefixed binary `CanonicalEnvelopeEncoder` prevents delimiter-collision ambiguity; `originSignature` covers core fields and excludes mutable `hops`/`relayTrail` so hop forwarding keeps origin signatures intact; AES-256-GCM E2EE binds header metadata via AAD and fails closed if recipient keys are missing; `ReplayProtectionEngine` enforces monotonic `eventSeq` per `sosId` in Room (`sos_sequence_state`, `replay_records`) and blocks cross-origin cancellation.
- **PII-Safe Logging & OS Data Protection:**
  - **PASS:** Only `LogcatTransportDiagnosticLogger` (`TransportDeliveryTracker.kt`) emits logs; `m6_03` verified live SOS logs contain zero victim names, GPS coordinates, or landmark text.
  - **PASS:** Merged debug & release manifests omit `INTERNET`, set `android:allowBackup="false"`, exclude databases/DataStore/prefs in `backup_rules.xml` & `data_extraction_rules.xml`, and privacy-safe Nearby advertising uses `"DHOOTA|<16hex>"`.

---

## 7. Persistence, Storage & Migration Audit Findings

- **Room v4 Architecture (`DhootaDatabase.kt`):**
  - **PASS:** 16 entities across 14 DAOs (`version = 4`, `exportSchema = true`). `fallbackToDestructiveMigration` is **absent**.
  - **PASS:** Explicit migrations `MIGRATION_1_2`, `MIGRATION_2_3`, and `MIGRATION_3_4` alter/create tables non-destructively. Both `test20` (`DhootaM2PersistenceAndCustodyTest`) and `m6_06a` (`DhootaM6HardeningAndReleaseAuditTest`) construct a genuine SQLite v1 database, migrate through `1 -> 2 -> 3 -> 4`, preserve v1 records intact, and confirm all 16 tables exist in `sqlite_master`.
  - **Observation (Minor):** `app/schemas/` currently stores `2.json` and `4.json` (intermediate `1.json` and `3.json` are not checked in).
- **Local Encryption at Rest & Fail-Closed Recovery (`LocalPayloadCipher.kt`, `DhootaPersistenceCoordinator.kt`):**
  - **PASS:** Sensitive fields serialize into `ProtectedEmergencyPayload` and encrypt via AndroidKeystore AES-256-GCM with fresh 12-byte IVs per row (`encrypted_payload_blob` + `payload_iv`). Simulated `LocalEncryptionException(keyInvalidated = true)` (`test11`, `m6_06b`) surfaces `storageError` without wiping or overwriting encrypted rows.
- **Custody & Retention (`DhootaPersistenceCoordinator.kt`):**
  - **PASS:** Outbox recovery resets abandoned `PENDING`/`TRANSPORT_IN_PROGRESS` rows to `RETRY_ELIGIBLE`. `runBoundedRetentionCleanup()` deletes expired records *only* when `outboxDao.countPendingForMessage() == 0` and `lifecycleState != ACTIVE_OWN`, and overflow eviction protects `ACTIVE_OWN`, `ACTIVE_INCOMING`, and pending outbox entries while logging `RETENTION_PRUNE_DECISION`.

---

## 8. Distributed-Relay & 20 Edge-Case Verification Findings

All 20 M6-C scenarios were audited against source code, deterministic simulation (`DhootaM4RoutingExperimentsTest`), M1–M5 unit tests, and M6 hardening tests (`m6_04`, `m6_05`):

| # | Scenario | Result | Verification Basis |
| :--- | :--- | :--- | :--- |
| 1 | Direct victim-to-carrier exchange (1 hop) | **PASS** | `DhootaM1`, `DhootaM4` `t10`, `DhootaM5` `m5_t05`, `DhootaM4RoutingExperiments` |
| 2 | Store-carry-forward without simultaneous connectivity | **PASS** | `DhootaM2` `test15`, `DhootaM5` `m5_t01`/`m5_t05`, `DhootaM4RoutingExperiments` |
| 3 | Multi-hop relay capped cleanly at `MAX_RELAY_HOPS = 3` | **PASS** | `DhootaCore` `threeHopRelayCap`, `DhootaM4` `t06`, `DestinationPolicyAndRoutingEngine.kt:280` |
| 4 | Loop prevention (`origin`, `localNodeId`, upstream excluding) | **PASS** | `DestinationPolicyAndRoutingEngine.kt:202`, `DhootaM4` `t14`, `m6_05` |
| 5 | Asymmetric trust (`B` trusts `C`, `C` rejects/revokes `D`) | **PASS** | `DestinationPolicyAndRoutingEngine.kt:221`, `DhootaM4` `t04`, `m6_05` |
| 6 | Carrier opts out (`carrierEnabled == false`) | **PASS** | `DhootaM4` `t05`, `DhootaM5` `m5_t09`, `DestinationPolicyAndRoutingEngine.kt` |
| 7 | Missing destination key / blocked policy fails closed | **PASS** | `DhootaM4` `t02`, `m6_08`, `DhootaM3` `test24` |
| 8 | Untrusted user claiming `"Doctor"`/`"ASHA"` role | **PASS** | `DhootaM4` `t03`, `DhootaM5` `m5_t15` |
| 9 | Duplicate arrival over two paths preserves budget | **PASS** | `DhootaM4` `t13`, `ControlledReplicationManager.kt:80-105` |
| 10 | Spray-and-Wait transition to wait phase (`remaining == 1`) | **PASS** | `DhootaM4` `t07`/`t08`, `m6_04` |
| 11 | Concurrent handoff reservations (`allocationMutex` + `withTransaction`) | **PASS** | `DhootaM4` `t09`, multi-threaded `m6_04` (`Dispatchers.Default`) |
| 12 | Transport `SUCCESS` vs missing `CUSTODY_ACK` retry | **PASS** | `DhootaM1` `t04`, `DhootaM2` `test06`/`test09`, `DhootaM5` `m5_t04` |
| 13 | Disconnect mid-transfer releases reservation & stays retry-eligible | **PASS** | `DhootaM1` `t08`, `DhootaM4` `t11`/`t12` |
| 14 | Process restart during pending transfer & pending ACK flush | **PASS** | `DhootaM2` `test13`/`test14`, `DhootaM4` `t12`, `DhootaM5` `m5_t14` |
| 15 | Out-of-order `SOS`, `UPDATE`, and `CANCEL` (`eventSeq`) | **PASS** | `DhootaM3` `test27`/`test31`, `DhootaM4` `t25`/`t29`, `DhootaM5` `m5_t17` |
| 16 | Late `CANCEL` after original SOS expiry propagates | **PASS** | `DhootaM4` `t28`, `m6_05` (`DestinationAwareRoutingEngine`) |
| 17 | Clock jump / skew quarantines message safely | **PASS** | `DhootaM4` `t24`, `m6_05` (`ClockConfidenceEvaluator`) |
| 18 | Flooding / peer connection & event spam capped safely | **PASS** | `DhootaM3` `test36`, `DhootaM4` `t20`/`t34`, `m6_05` |
| 19 | Responder feedback (`I'm going`) returns & stays idempotent | **PASS** | `DhootaM4` `t32`, `DhootaM5` `m5_t06`, `DhootaStateRepository.kt:2695` |
| 20 | Guest SOS + Bystander report + Carrier active concurrently | **PASS** | `DhootaM5` `m5_t09`/`m5_t11`, `MainActivity.kt:264-267` |

---

## 9. Android Lifecycle, UI, Permissions & Hardware Findings

- **Foreground Service Types & Android 14–16 Compatibility (`PermissionAndRadioHelper.kt`, `CarrierForegroundService.kt`):**
  - `ForegroundServiceTypeResolver` adds `FOREGROUND_SERVICE_TYPE_LOCATION` *only* when started from a visible screen with location permission (`fromVisibleScreen && hasLocationPermission`) and falls back to `connectedDevice`-only on `SecurityException`; sticky/background restarts strictly request `connectedDevice`. Verified by `m6_07` & `m5_t16`.
- **Side-Key Launcher Fix (`SosLaunchActivity.kt`):**
  - Fixed M6 defect where `SosLaunchActivity` still called `CarrierForegroundService.start(...)` (forcing third-party carrier opt-in) instead of `startForSos(...)`, and missed `locationUnavailableReason` / `localStorageError` propagation.
- **Sensor, Audio & Broadcast Lifecycle (`CompassSensorTracker.kt`, `AlarmFeedbackController.kt`, `CarrierForegroundService.kt`):**
  - `CompassSensorTracker` uses `callbackFlow { ... awaitClose { sm.unregisterListener(listener) } }` paired with `collectAsStateWithLifecycle()`, unregistering compass listeners on `ON_STOP`.
  - `AlarmFeedbackController` uses `USAGE_ALARM`, saves/restores `STREAM_ALARM` volume, stops vibrator/player cleanly in `stopForAlert()`/`stopAll()`.
  - `CarrierForegroundService` now bounds `discoveredEndpoints` (`256`), `recentIncomingPayloadIds` (`512`), clears endpoint maps/jobs on `scheduleNearbyRestart()`, `stopNearbyAndSelf()`, and `onDestroy()`, and unregisters `radioStateReceiver` with `RECEIVER_NOT_EXPORTED`.
- **Intentional External Intent Boundary (`AlertScreen.kt:438-462`):**
  - `"Open in Maps (needs internet)"` launches `geo:` Intent explicitly labelled `(needs internet)` so carrier expectations remain truthful offline.

---

## 10. Exact Build Commands Executed & Outcomes

All Gradle commands ran cleanly with `JAVA_HOME = C:\Program Files\Android\Android Studio\jbr` and Gradle `9.3.1`:

| Command | Outcome | Exit Code | Duration | Exact Details |
| :--- | :--- | :--- | :--- | :--- |
| `gradle :app:testDebugUnitTest :app:lintDebug --rerun-tasks --console=plain` | **PASS** | `0` | `2m 33s` | Compiled main + unit tests, ran all 156 tests (0 fail/skip), generated `lint-results-debug.html` (`0 errors`, `68 warnings`). |
| `gradle :app:compileReleaseKotlin :app:lintRelease --console=plain` | **PASS** | `0` | `3m 16s` | Compiled release Kotlin cleanly, generated `lint-results-release.html` (`0 errors`, `68 warnings`). |
| `gradle :app:assembleDebug --console=plain` | **FAIL (Signing keystore absent)** | `1` | `12s` | Failed at `:app:validateSigningDebug`: `Keystore file 'C:\Users\manju\Downloads\dhoota (1)\debug.keystore' not found for signing config 'debugConfig'.` Zero `.apk` produced. |
| `gradle :app:assembleRelease --console=plain` | **FAIL (Upload keystore absent)** | `1` | `2m 5s` | Passed `:app:lintVitalRelease`, `:app:mergeDexRelease`, and `:app:compileReleaseArtProfile`; failed at `:app:packageRelease` because `my-upload-key.jks` does not exist and env vars (`KEYSTORE_PATH`/`STORE_PASSWORD`/`KEY_PASSWORD`) are unset. Zero `.apk` produced. |

*(Non-blocking compiler warnings observed: 1 deprecated `authenticationToken` in `CarrierForegroundService.kt:561` kept for older Play Services Nearby compatibility; 15 unnecessary `!!` Kotlin compiler warnings in legacy M1/M5 test files; `:app:processDebugGoogleServices` / `processReleaseGoogleServices` log missing `google-services.json` warnings because `google-services` and `secrets` plugins remain applied in `app/build.gradle.kts` alongside `googleServices.missing.passthrough=true` in `gradle.properties`.)*

---

## 11. Exact Test Commands, Counts & Pass/Fail Results

From `app/build/test-results/testDebugUnitTest/*.xml` produced by `:app:testDebugUnitTest :app:lintDebug --rerun-tasks --console=plain` after final M6 edits:

| Test Suite | Tests | Passed | Skipped | Failures | Errors | XML Time |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `com.example.DhootaCoreUnitTest` | 15 | 15 | 0 | 0 | 0 | 0.117s |
| `com.example.DhootaM1TransportReliabilityTest` | 11 | 11 | 0 | 0 | 0 | 0.017s |
| `com.example.DhootaM2PersistenceAndCustodyTest` | 24 | 24 | 0 | 0 | 0 | 2.367s |
| `com.example.DhootaM3SecurityAndIdentityTest` | 36 | 36 | 0 | 0 | 0 | 14.283s |
| `com.example.DhootaM4ControlledRelayAndLifecycleTest` | 35 | 35 | 0 | 0 | 0 | 7.745s |
| `com.example.DhootaM4RoutingExperimentsTest` | 1 | 1 | 0 | 0 | 0 | 0.021s |
| `com.example.DhootaM5EndToEndIntegrationTest` | 18 | 18 | 0 | 0 | 0 | 26.899s |
| `com.example.DhootaM6HardeningAndReleaseAuditTest` | 9 | 9 | 0 | 0 | 0 | 2.068s |
| `com.example.DhootaUiTest` | 5 | 5 | 0 | 0 | 0 | 1.546s |
| `com.example.ExampleRobolectricTest` | 1 | 1 | 0 | 0 | 0 | 0.058s |
| `com.example.ExampleUnitTest` | 1 | 1 | 0 | 0 | 0 | 0.001s |
| **TOTAL (All Suites)** | **156** | **156** | **0** | **0** | **0** | **55.122s** |

- **Lint Debug (`:app:lintDebug`):** `0 errors`, `68 warnings`.  
- **Lint Release (`:app:lintRelease`):** `0 errors`, `68 warnings`.  
- **On-Device Instrumented Tests (`app/src/androidTest`):** Only template `ExampleInstrumentedTest.kt` present (**0 executed / `NOT TESTED`**).

---

## 12. Defects Found & Fixed in M6

1. **Background `DhootaStateRepository` Coroutine Teardown Race (Severity: High — Fixed):**
   - *Cause:* `onPeerConnected`, `persistAttemptAsync`, and `persistScheduledActionsAsync` fired `scope.launch` on `Dispatchers.IO`, while `resetForTest()` cleared `persistence` and `peerTrustManager` without cancelling in-flight `scope` jobs. When exposed during full-suite execution (`m5_t07`), a trailing `flushM4ThirdPartyAndFeedbackForPeer()` touched a closed SQLite connection pool and threw `UncaughtExceptionsBeforeTest` onto the uncaught exception handler.
   - *Fix:* Cancelled `scope.coroutineContext.cancelChildren()` inside `resetForTest()` and guarded shutdown/closed-pool `IllegalStateException` in background `scope.launch` persistence/flush coroutines while preserving `CancellationException` and real errors. Re-verified across all 156 tests.
2. **Side-Key Launcher Opting Victim Into Carrier Mode (`SosLaunchActivity.kt` — Fixed):**
   - *Cause:* `SosLaunchActivity` invoked `CarrierForegroundService.start(...)` rather than `startForSos(...)`, flipping `carrierOptedIn` on side-key SOS launches, and omitted `locationUnavailableReason` & `localStorageError`.
   - *Fix:* Updated to `startForSos(...)`, resolved unavailable location reasons cleanly, and wired `localStorageError`.
3. **Unbounded Nearby Endpoint Map & Incomplete Pause Cleanup (`CarrierForegroundService.kt` — Fixed):**
   - *Cause:* `discoveredEndpoints` lacked an upper bound, `scheduleNearbyRestart()` kept stale endpoints/jobs across radio toggles, and `stopNearbyAndSelf()` did not cancel `fallbackConnectJobs`/`reconnectJobs` or clear endpoint/payload tracking maps.
   - *Fix:* Bounded `discoveredEndpoints` (`256`), cleared stale discovery state on radio restart, and added `clearEndpointTrackingAndJobs()`.
4. **Unused Hardcoded Debug Preview Coordinates (`DhootaStateRepository.kt` — Fixed):**
   - *Cause:* Dead helper `injectDebugPreviewAlert()` contained hardcoded sample name `"Aarav Sharma"` and coordinates `12.971891, 77.594566`.
   - *Fix:* Deleted `injectDebugPreviewAlert()`, verified by `m6_08` reflection check.
5. **Empty `app/proguard-rules.pro` (Fixed):** Replaced placeholder comments with Room/Nearby/Coroutines/protocol keep rules.
6. **Stale `README.md` AI Studio Boilerplate (Fixed):** Rewrote `README.md` to accurately reflect offline architecture, test/lint commands, release signing env vars, and hardware validation status.

---

## 13. Performance & Resource-Usage Observations & Measurement Procedure

- **Honest Disclosure:** No live device CPU, memory, thermal, or battery discharge measurements were taken (`NOT TESTED` on hardware).
- **Verified Architectural Bounds (by Inspection & Automated Tests):**
  - Retry backoff bounds (`2,500ms` base up to `15,000ms` max, `MAX_AUTO_RETRIES_PER_CONNECTION = 3`) prevent tight failure loops (`DhootaM1`).
  - `LocationUpdateCoordinator` coalesces GPS updates (5s minimum interval unless displaced ≥ 15m or upgraded `last-known -> LIVE`; bounded per window) atop the 15s FGS SOS polling loop.
  - `CarrierForegroundService` caps `discoveredEndpoints` (`256`) and `recentIncomingPayloadIds` (`512`); Room retention caps `maxStoredMessages` (`DhootaM2`, `DhootaM4` `t34`).
  - Wire payload limit (`MAX_WIRE_MESSAGE_BYTES`) and diagnostic log ring buffer bounds (`BoundedDiagnosticLogBuffer`) prevent memory/buffer DoS.
- **Required Hardware Profiling Procedure Before Field Deployment:**
  1. Connect 3 physical Android phones (Android 10, 13, and 15/16) and run a 2-hour Airplane-Mode (BT+Wi-Fi on) soak test with Carrier mode active.
  2. Measure memory (`adb shell dumpsys meminfo com.aistudio.dhoota.kxrvqm`) and battery drain (`adb shell dumpsys batterystats`) at 0m, 30m, 60m, 120m.
  3. Capture Android Studio Profiler / Perfetto CPU trace during peer discovery churn and 10+ simultaneous stored alerts.

---

## 14. Release Build & APK Verification Status

- `app/build.gradle.kts` (`namespace = "com.example"`, `applicationId = "com.aistudio.dhoota.kxrvqm"`, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`).
- Zero secrets, private keys, or keystore passwords committed on disk (`.gitignore` excludes `.env`, `debug.keystore`, `local.properties`).
- `signingConfigs.release` reads `KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD` from environment variables.
- Release R8 minification (`isMinifyEnabled`) is currently `false`; `app/proguard-rules.pro` rules are authored but **not yet runtime-tested on a minified release APK**.
- **No APK (`debug` or `release`) exists locally** because both `debug.keystore` and `my-upload-key.jks` / signing env vars are absent.

---

## 15. Physical-Device Validation Status

- **`NOT TESTED`** (`adb devices -l` attached count = `0`; only template `ExampleInstrumentedTest.kt` in `app/src/androidTest/`, not executed).
- **Required Physical Pre-Trial Matrix (minimum 3 physical Android devices across OEMs & API levels):**
  1. Two-device BLE/Wi-Fi Direct (`P2P_CLUSTER`) pairing & 4-digit SAS verification -> reconnect key continuity check.
  2. Multi-hop (`Victim -> Carrier A -> Carrier B -> Authorized Destination`) store-carry-forward with airplane mode toggle + app swipe-kill restart recovery.
  3. Real Hardware `AndroidKeyStore` biometric/lock-screen change -> `LocalEncryptionException` recovery check without row loss.
  4. Lock-screen alarm volume override, vibration, `AlertActivity` wake over lock screen, and Samsung/OEM FGS background battery survival across 30+ minutes.
  5. Cold-start SOS outdoor GPS (`LIVE` accuracy/timestamp vs indoor fallback vs landmark-only) and side-key App Shortcut launch via `SosLaunchActivity`.

---

## 16. Known Limitations, Unresolved Defects & Residual Risks

1. **No Hardware / Emulator Execution (`BLOCKED` until physical phones provisioned):** Real Nearby RF behavior, OEM battery killers, and StrongBox Keystore invalidation cannot be proven by Robolectric alone.
2. **Signed APK Assembly Blocked Locally Until Keystores Provided (`BLOCKED`):** `debug.keystore` and `my-upload-key.jks` env vars are absent on this build host.
3. **`isMinifyEnabled = false` on Release:** Shrinking/obfuscation is off to avoid unverified R8 reflection regressions; enabling it requires testing every Room/Nearby/Crypto code path on a minified release APK.
4. **Gradle Windows Wrapper Script Absent (`gradlew.bat` missing):** `gradlew` and `gradle/wrapper/gradle-wrapper.jar` exist, while `gradlew.bat` is missing on disk; Windows builds must use an installed Gradle binary (`gradle`) until generated.
5. **Residual Build Plugins (`google-services`, `secrets`):** Kept in `app/build.gradle.kts` with `googleServices.missing.passthrough=true` (`gradle.properties`) for harness compatibility, emitting missing `google-services.json` warnings during resource tasks despite zero Firebase/cloud SDK usage.
6. **Minor Schema & Warning Items:** `app/schemas/` exports `2.json` and `4.json` (not `1.json`/`3.json`); 2 M3 docstrings + 2 M3 report lines omit MGF1-SHA1 clarification (actual cipher/implementation matches MGF1-SHA1); 68 non-blocking Lint warnings and 15 `!!` test warnings remain untouched outside M6 defect scope.
7. **Unimplemented Planned Capabilities:** DHOOTA Care, hospital PKI/CA key servers, `112`/`108` exit-gateway dispatch, and ISL/sign language are explicitly deferred and fail closed.

---

## 17. Final M6 Acceptance Checklist

| Checklist Item | Status | Evidence Summary |
| :--- | :---: | :--- |
| M6-A: Build, dependencies, signing & manifest audit | **PASS (with local signing note)** | Inspected `app/build.gradle.kts`, `libs.versions.toml`, merged manifests (`0` internet perm, `allowBackup=false`), added `app/proguard-rules.pro`. Keystores intentionally absent from VCS. |
| M6-B: Security, identity, trust, signatures, E2EE & privacy audit | **PASS** | Inspected Keystore/crypto/trust engines; verified RSA-OAEP MGF1-SHA1 compatibility & 256-bit pinning vs 64-bit `nodeId` (`m6_02`); verified zero PII in logs (`m6_03`). |
| M6-C: Distributed-relay & 20 edge-case verification | **PASS** | Verified all 20 scenarios across `DhootaM1`–`DhootaM6`, `DhootaM4RoutingExperimentsTest`, and multi-threaded `m6_04` & `m6_05`. |
| M6-D: Room v4 persistence, v1→v4 migrations & encryption failure | **PASS** | Verified `MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4` via `test20` + `m6_06a`, bounded cleanup `test21`/`t34`, and fail-closed invalidation `test11`/`m6_06b`. |
| M6-E: Android lifecycle, FGS types, sensors & Side-key fix | **PASS** | Fixed `SosLaunchActivity` (`startForSos`), `CarrierForegroundService` job/map bounds, verified `CompassSensorTracker`/`AlarmFeedbackController` & `m6_07`. |
| M6-F: Full automated regression + Lint verification | **PASS** | `156/156` tests passed (`0` failures/skips); `:app:lintDebug` & `:app:lintRelease` `0` errors (`68` warnings). |
| M6-G: Code-quality sweep (dead mock data, async race, bounds) | **PASS** | Removed `injectDebugPreviewAlert` (`m6_08`), fixed `DhootaStateRepository` teardown race, bounded Nearby endpoint maps. |
| M6-H: Offline & zero-network guarantee | **PASS** | Verified merged Debug & Release manifests omit `INTERNET`; `m6_01` confirms offline SOS & `allowBackup=false`. |
| M6-I: Live hardware performance / battery profiling | **NOT TESTED** | Zero physical devices attached (`adb devices -l` = 0); bounded queues/backoff verified in unit tests & procedure documented. |
| M6-J: Signed Debug/Release APK & physical multi-device validation | **BLOCKED / NOT TESTED** | `:app:assembleDebug` & `:app:assembleRelease` blocked by missing keystores; `0` physical/emulator runs performed. |
