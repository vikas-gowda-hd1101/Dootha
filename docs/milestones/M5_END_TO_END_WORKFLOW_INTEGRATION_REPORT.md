# DHOOTA Milestone 5 — End-to-End Workflow Integration, SOS Operations and Carrier Experience Report

**Project:** DHOOTA One (Offline-First Emergency Mesh Android App)  
**Package / Application ID:** `com.example` (`com.aistudio.dhoota.kxrvqm`)  
**SDK Levels:** `minSdk = 26`, `targetSdk = 36`, `compileSdk = 36`  
**Report Path:** [`docs/milestones/M5_END_TO_END_WORKFLOW_INTEGRATION_REPORT.md`](file:///c:/Users/manju/Downloads/dhoota%20(1)/docs/milestones/M5_END_TO_END_WORKFLOW_INTEGRATION_REPORT.md)

---

## 1. Mandatory Preflight: M1–M4 Verification and Defect Repairs

Before writing any Milestone 5 features, the repository, existing milestone reports (`M1`–`M4`), source implementations, build setup, and existing tests were inspected and executed. Several blocking build, DAO, test, and runtime-wiring defects were found in M1–M4 and repaired first:

### 1.1 Environment, Build & Workspace Conflicts Repaired
1. **SDK Version Block (`app/build.gradle.kts`):** `app/build.gradle.kts` specified `compileSdk { version = release(36) { minorApiLevel = 1 } }`, which failed Gradle builds (`Warning: License for package Android SDK Platform 36.1 not accepted`). With explicit user confirmation, updated to `compileSdk = 36` matching locally installed `android-36` and `targetSdk = 36`.
2. **Conflicting `2026-12-05` Prototype Removal:** The workspace contained 38 leftover files from an earlier 5-role simulator prototype (`data/local/*`, `domain/*`, `ui/components/*`, `ui/navigation/*`, `ui/state/*`, 13 superseded screen files under `ui/screens/`, and 5 superseded test files) referencing nonexistent theme tokens (`EmergencyRedBright`, `StatusAmber`, `StatusAmberContainer`, `StatusEmerald`) and duplicate Room/model definitions. With explicit user confirmation, these 38 conflicting files were removed cleanly, leaving the active M1–M4 architecture intact.

### 1.2 M1–M4 Compilation & Test Fixes
1. **`DhootaStateRepository.kt`:** Replaced nonexistent `updatedRecord.key.asStableKey()` calls with `updatedRecord.key.keyString` (`TransferMessageKey.keyString`) when releasing `ControlledReplicationManager` reservations on transport failure/cancel.
2. **`EmergencyLifecycleManager.kt` (`CancellationLifecycleCoordinator`):** Repaired 8 mismatched Room DAO/entity references (`database.replayProtectionDao()`, `getSosSequence`, `getBySosId`, `getReplayRecord`, `insertReplayRecord`, `upsertSosSequence`, `updateLifecycleBySosId`, and exact `ReplayRecordEntity` / `SosSequenceEntity` field names).
3. **`NotificationAndFeedbackManager.kt` (`ResourceAndSpamGuard`):** Replaced nonexistent `messageDao.getAllMessages()` with `messageDao.getOldestFirst()` in `enforceSafeStorageCap`.
4. **`DhootaM4ControlledRelayAndLifecycleTest.kt` & `DhootaM4RoutingExperimentsTest.kt`:**
   - Replaced nonexistent `PeerTrustState.UNVERIFIED_PEER` with `PeerTrustState.UNKNOWN_PEER`.
   - Fixed `t29` to call `db.replayProtectionDao().upsertSosSequence(...)` with exact `SosSequenceEntity` fields.
   - Aligned `t35` manual SQLite v3 DDL with `DhootaDatabase.MIGRATION_2_3` columns/indices and updated Compose matcher in `t35` to scroll `home_held_alert_sos_ui_exp` / `home_held_alert_sos_ui_unc` and inspect unmerged child badges (`useUnmergedTree = true`) merged by `.clickable`.
   - Fixed `S3_PARTITIONED_FERRY` encounter sequence (`O -> A1`, `O -> FERRY`, `O -> A2`) in `DhootaM4RoutingExperimentsTest.kt` so binary Spray-and-Wait (`L = 4`) matches its documented trade-off vs `L = 2`.

### 1.3 Critical Live M1–M4 Wiring Repairs
1. **Single Pre-Signed Envelope & Monotonic `eventSeq` for Multi-Peer SOS / UPDATE / CANCEL:**
   - Previously, `DhootaStateRepository` built unsigned `v = 1` own messages inside `MeshRouter` with `eventSeq = 0L`, then signed them separately per target inside `dispatchActions()`, which could generate mismatched `messageId`s across peers and cause `UPDATE` / `CANCEL` packets to fail v2 `ReplayProtectionEngine` checks (`StaleSequenceRejected`).
   - **Fix:** Added `initSosSequence` and `nextSequence` on `LocationUpdateCoordinator`, added `eventSeq` + `signedWireEnvelope` on `ActiveSosState`, added optional `preparedMessage` parameters on `MeshRouter.startOwnSosBroadcast` / `sendOwnSosUpdate` / `cancelOwnSos`, and introduced `buildOwnMessageWithSecurity(...)` in `DhootaStateRepository` so every event (`SOS` at `eventSeq = 1`, coalesced `UPDATE` at monotonic `>= 2`, `CANCEL` at `nextSequence`) is signed **once** and shared identically across connected peers, Room persistence, and future reconnect retries.
2. **Offline / Deferred Cancellation Propagation (`pendingCancelEnvelopesBySos`):**
   - Previously, cancelling an SOS while zero peers were connected created no outbound attempts, so a peer reconnecting later never received `CANCEL`. `MeshRouter` now retains `pendingCancelEnvelopesBySos` and dispatches signed `CANCEL` envelopes to reconnecting peers until acknowledged.
3. **Live M4 Routing, Copy Budget, Anti-Spam, & Feedback Flush:**
   - Wired `DestinationAwareRoutingEngine.evaluateForwarding`, `ControlledReplicationManager.reserveCopiesForHandoff`, `ResourceAndSpamGuard` (`checkAndRecordOriginEventRate`, `checkAndRecordPeerTransferRate`, `enforceSafeStorageCap`), `ClockConfidenceEvaluator` freshness checks, and `ResponderFeedbackManager` pending return-path relay into `DhootaStateRepository` whenever M4 components are attached (`init(context)` or `attachM4RoutingForTest`), AND triggered `flushM4ThirdPartyAndFeedbackForPeer` immediately after `IDENTITY_HANDSHAKE` confirms `TRUSTED_PEER`.

---

## 2. Summary of Milestone 5 Changes & Modified Files

| File | Role of M5 Change |
| :--- | :--- |
| `app/build.gradle.kts` | Set `compileSdk = 36` matching installed local SDK (`android-36`). |
| [`DhootaModels.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/core/DhootaModels.kt) | Added `EmergencyOriginType`, `EmergencyCategory`, `AffectedPersonIdentity`, `AffectedCountRange`, `LocationSourceKind`, `BlockedDeliveryReason`, `CarrierQueueBucket`, `CarrierQueueItemSummary`, `LocalEmergencyHistoryItem`, plus M5 provenance, custody, authorized-recipient, and Carrier opt-in/service state fields on `ActiveSosState`, `HeldAlert`, and `DhootaAppState`. |
| [`UserPreferencesStore.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/core/UserPreferencesStore.kt) | Persisted explicit `CARRIER_OPTED_IN` consent (`false` by default) and `REQUESTED_PERMS` scope history for permanent-denial detection. |
| [`MeshRouter.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/core/MeshRouter.kt) | Added `preparedMessage` support, `pendingCancelEnvelopesBySos` reconnect propagation, `allowThirdPartyRelay` pause flag, and expiry/freshness gating in `onPeerConnected` / `isAttemptStillRelevant`. |
| [`DhootaStateRepository.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/core/DhootaStateRepository.kt) | Integrated Guest SOS defaults, `submitBystanderReport` with 60s duplicate guard, explicit `setCarrierOptedIn` / `setCarrierServiceRunning` / `pauseCarrierWithoutDeletingPendingCustody`, live `CarrierQueueItemSummary` and `BlockedDeliveryReason` derivation in `syncStateLocked()`, local emergency history across restarts, M4 routing/rate/storage enforcement, and post-handshake flush. |
| [`EmergencyLifecycleManager.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/routing/EmergencyLifecycleManager.kt) | Fixed `CancellationLifecycleCoordinator` Room calls; added `initSosSequence` and `nextSequence` on `LocationUpdateCoordinator`. |
| [`NotificationAndFeedbackManager.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/routing/NotificationAndFeedbackManager.kt) | Fixed `enforceSafeStorageCap` DAO query (`getOldestFirst()`). |
| [`PermissionAndRadioHelper.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/service/PermissionAndRadioHelper.kt) | Added `resolveLocationUnavailableReason`, `isPermissionGroupPermanentlyDenied`, and `createAppSettingsIntent`. |
| [`AlertNotificationHelper.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/service/AlertNotificationHelper.kt) | Set `SOS_ALERT_CHANNEL_ID` and notifications to `VISIBILITY_PRIVATE` with generic redacted `.setPublicVersion(...)` for lock screens; redacted titles/text for `payloadEncryptedForOthers` alerts; deduped soundless updates (`setOnlyAlertOnce(true)`). |
| [`CarrierForegroundService.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/service/CarrierForegroundService.kt) | Added `ACTION_START_SOS_TRANSPORT` (`startForSos`) so Guest SOS runs transport without forcing third-party carrier opt-in; tracked `carrierServiceRunning`; preserved persisted rows on stop/pause; ensured `radioStateReceiver` handles radio recovery cleanly. |
| [`MainActivity.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/MainActivity.kt) | Changed entry route to `SOS_HOME` (usable Guest SOS without setup/login gate), wired `BystanderReportScreen`, `MyAlertsScreen`, `CarrierHomeScreen`, and `SosScreen`, respected explicit `carrierOptedIn` consent on launch, removed debug preview trigger, and kept SOS accessible from Carrier mode without disabling Carrier mode. |
| [`SosHomeScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/SosHomeScreen.kt) | New M5-A Guest-ready emergency entry screen (category chips, `I NEED HELP` hero CTA, `Someone Else Needs Help`, optional `USER-PROVIDED` landmark field, factual location & Bluetooth/Nearby availability, permission + settings recovery, and Carrier mode switch). |
| [`BystanderReportScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/BystanderReportScreen.kt) | New M5-D bystander reporting screen (category, victim identity known/unknown, affected count, unverified-reporter note, factual location status, 60s accidental duplicate warning & override). |
| [`MyAlertsScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/MyAlertsScreen.kt) | New local SOS/bystander history screen displaying active, cancelled, and ended reports persisted on device. |
| [`SosScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/SosScreen.kt) | Added bystander distinction banner, 4-state location provenance (`LIVE`, `LAST KNOWN`, `USER-PROVIDED`, `UNAVAILABLE`) with accuracy and formatted timestamp, aligned `15 seconds` update interval copy, authorized recipient vs carrier custody distinction, last confirmed event + timestamp, and blocked-delivery reason cards. |
| [`CarrierHomeScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/CarrierHomeScreen.kt) | Added explicit consent/role & E2EE privacy disclosures, `Carrier service` Running/Stopped pill, paused-custody preservation notice, live forwarding queue breakdown (`Waiting`, `Forwarding`, `Failed`, `Durably handed off`), permanent-denial `App Settings` button, bystander link, and removed debug preview dialog & launch debug banner. |
| [`AlertScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/AlertScreen.kt) | Added explicit `Bystander report · Unverified reporter` vs `Victim-originated SOS` distinction, `Encrypted payload` notice, and formatted fix timestamp. |
| [`SetupScreen.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/main/java/com/example/ui/screens/SetupScreen.kt) | Preserved optional setup checklist while adding `onSkipAsGuest` callback support. |
| [`DhootaM5EndToEndIntegrationTest.kt`](file:///c:/Users/manju/Downloads/dhoota%20(1)/app/src/test/java/com/example/DhootaM5EndToEndIntegrationTest.kt) | Added 18 end-to-end M5 unit, Robolectric, Room, security, routing, permission/service/notification, and Compose UI tests. |

---

## 3. End-to-End SOS Workflow Behavior

1. **Immediate Emergency Entry (`MainActivity` -> `SosHomeScreen`):** Launches directly into emergency-first `SOS_HOME`. Users do not have to register, log in, or fill out an onboarding name to send an SOS (`userName` defaults safely to `"Guest SOS"`).
2. **Location Capture & Provenance (`DeviceLocationProvider` + `PermissionAndRadioHelper`):**
   - Requests genuine fresh/last-known GPS/Network fixes when permitted; attaches real latitude, longitude, accuracy (`±Xm`), and fix timestamp (`HH:mm:ss`).
   - Classifies every SOS explicitly as `LIVE`, `LAST KNOWN`, `USER-PROVIDED` (when a user types a text landmark), or `UNAVAILABLE` with specific failure explanation (`"Location permission denied..."`, `"Location services are turned off..."`, or `"GPS fix unavailable yet..."`).
3. **Persistence, Security & Recovery:** `activateAndBroadcastOwnSos` / `activateAndBroadcastOwnSosPersisted` signs the v2 message once (`eventSeq = 1`), initializes `ControlledReplicationManager` copy budget, commits encrypted local state to Room (`savedLocally = true`), records `MyAlertsScreen` local history, queues sends via `MeshRouter`, and recovers cleanly across process recreation (`recoverFromPersistenceNow()`), backgrounding, and offline intervals.

---

## 4. Truthful Emergency Status Presentation

`SosScreen`, `MyAlertsScreen`, and `CarrierHomeScreen` keep all lifecycle events strictly distinct and never conflate Nearby payload transfer completion with responder receipt or final resolution:

- **Distinct Events Shown:**
  1. `Saved on this phone` (explicitly states *"local creation does not confirm delivery to another person"*).
  2. `Waiting for a nearby peer`.
  3. `Nearby connection established (<N> peer(s))`.
  4. `Sending to nearby phone` (transport in progress).
  5. `Transfer completed (<N> nearby phone(s))` (transport finished).
  6. `Transport transfer completed — awaiting custody acknowledgement`.
  7. `Custody acknowledgement received` — shows verified peer IDs and explicit scope: *"Stored by nearby app (unauthenticated peer) — not a healthcare responder"*.
  8. `Forwarded to <N> eligible peer(s)` & `Verified relay path` (PII-free node trail).
  9. `Received by authorized recipient (<N>)` — displayed **only** when a pinned peer with `isAuthorizedRecipient = true` returns a confirmed `CUSTODY_ACK`.
  10. `Peer responded` / `Responder feedback` (`"Reported heading over — arrival & healthcare role unverified"`).
  11. `Ended / Cancelled` in `MyAlertsScreen` and `"Cancelling saves locally right away and propagates cancellation to nearby peers as they connect"` on `SosScreen`.
- **Blocked-Delivery Reasons (`sos_blocked_reasons_card`):** Surfaces active blockers dynamically (`NO_ELIGIBLE_PEERS`, `PERMISSION_DENIED`, `RADIOS_UNAVAILABLE`, `PEER_NOT_TRUSTED`, `DESTINATION_KEY_NOT_PROVISIONED`, `BUDGET_EXHAUSTED`, `AWAITING_CUSTODY_ACK`, `MESSAGE_EXPIRED`).
- **Last Confirmed Event:** Displays the latest confirmed event description alongside its formatted timestamp (`sos_last_confirmed_event`).

---

## 5. Carrier Mode Workflow & Pause Semantics

1. **Explicit Consent & Service Separation:** Launching the app no longer auto-enables third-party carrying. Users must opt in (`carrierOptedIn` persisted in DataStore) or explicitly toggle Carrying ON (`CarrierHomeScreen`).
2. **Service Liveness & Queue Visibility:** `CarrierHomeScreen` distinguishes **Carrier service `Running`/`Stopped`** (`home_service_status_badge`) from Nearby radio connection state and shows real per-task forwarding queue counts (`Waiting`, `Forwarding`, `Failed`, `Durably handed off`) from `carrierQueueItems`.
3. **Safe Pause Without Deleting Pending Custody:** Disabling Carrying (`pauseCarrierWithoutDeletingPendingCustody`) stops third-party relaying and displays *"Carrying paused — N alert(s) and M pending forwarding task(s) remain safely stored locally"* without deleting Room messages, outbox entries, or custody obligations.
4. **SOS Access Without Disabling Carrier Mode:** Persistent `I NEED HELP` in `CarrierHomeScreen`'s header and footer navigates to SOS flows while leaving `carrierOptedIn` / `carryingEnabled` intact (`m5_t09`).
5. **E2EE Confidentiality:** Ordinary carriers holding `E2EE_AUTHORIZED_RECIPIENTS` packets see `"Protected SOS (Encrypted)"`, `lat = null`, and `"Encrypted payload · Private details hidden from carriers"`, forwarding intact envelopes without decryption.

---

## 6. Bystander Workflow (`BystanderReportScreen`)

- Dedicated flow reachable from `SosHomeScreen` (`"Someone Else Needs Help"`) and `CarrierHomeScreen`.
- Collects emergency category, affected person identity (`Unknown / Unconscious` or `Known to Reporter`), approximate count (`1 person`, `2–5 people`, `More than 5 people`), optional unverified observation notes, and factual location availability.
- Wire identifier uses `"Bystander: <category> (<count>, <identity>)"`, keeping reporter identity separate from the victim and never representing the bystander as a verified healthcare responder (`AlertScreen` renders `"Bystander report · Unverified reporter (not victim)"`).
- 60-second accidental duplicate-tap guard (`lastBystanderDuplicateBlocked`) warns before submitting identical consecutive reports while allowing explicit override (`"Submit new incident"`) for genuine separate emergencies.

---

## 7. Permissions, Foreground Service & Notification Handling

- **SDK Permission Mapping (`PermissionAndRadioHelper` & `AndroidManifest.xml`):** Handles Android 13+ (`BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `NEARBY_WIFI_DEVICES` with `neverForLocation`, `POST_NOTIFICATIONS`), Android 12 (`BLUETOOTH_*` + `ACCESS_FINE_LOCATION`), and Android 8–11 (`ACCESS_FINE_LOCATION`, legacy `BLUETOOTH` `maxSdkVersion="30"`).
- **Permanent Denial Recovery:** Tracks permission requests in `UserPreferencesStore`; when a permission group is denied with `shouldShowRequestPermissionRationale == false` (`isPermissionGroupPermanentlyDenied`), `SosHomeScreen` and `CarrierHomeScreen` expose `"Open App Settings"` / `"App Settings"` intents cleanly.
- **Foreground Service Types (`ForegroundServiceTypeResolver`):** `CarrierForegroundService` uses `connectedDevice | location` only when started from a visible Activity with location permission, uses `connectedDevice` alone on sticky/background restarts or missing location permission, and catches `SecurityException` with `connectedDevice` fallback; `startForSos(...)` supports Guest SOS transport without forcing carrier opt-in.
- **Privacy-Safe Notifications (`AlertNotificationHelper`):** Alarm notifications use `NotificationCompat.VISIBILITY_PRIVATE` + a generic `VISIBILITY_PUBLIC` lock-screen notification (`"DHOOTA Emergency Alert / Unlock device to view details"`), omit victim PII when `payloadEncryptedForOthers == true`, and suppress duplicate alert rings via `setOnlyAlertOnce(true)` and M4's `NotificationGatePolicy`.

---

## 8. Prototype & Demo Artifact Removal

- Removed all 38 stale `2026-12-05` prototype files (`data/local`, `domain`, `ui/components`, `ui/navigation`, `ui/state`, 13 old screens, 5 old tests).
- Removed the long-press `"Preview incoming SOS"` (`injectDebugPreviewAlert` / `onPreviewIncomingSos`) UI trigger and `Launch debug:` card from `MainActivity` and `CarrierHomeScreen`.
- Aligned `SosScreen`'s location update interval text (`every 15 seconds`) with actual `CarrierForegroundService` (`15_000L` ms) and `LocationCoalescingConfig` (`15_000L` ms).
- Confirmed zero hardcoded GPS coordinates (`18.5204`, `12.971891`), zero fake peers, zero fabricated counters, and zero `"Help is on the way"` / `"Demo"` strings in active UX flows.

---

## 9. Automated Test Summary & M1–M4 Regression Verification

**Command executed after final code edit:**
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"; & "C:\Users\manju\.gradle\wrapper\dists\gradle-9.3.1-bin\23ovyewtku6u96viwx3xl3oks\gradle-9.3.1\bin\gradle.bat" :app:testDebugUnitTest :app:lintDebug --rerun-tasks --console=plain
```
**Result:** `BUILD SUCCESSFUL in 2m 15s` (exit code `0`)

| Test Suite | Milestone Scope | Tests | Skipped | Failures | Errors | Time |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `com.example.DhootaCoreUnitTest` | Core router & protocol baseline | 15 | 0 | 0 | 0 | 0.336s |
| `com.example.DhootaM1TransportReliabilityTest` | M1 transport lifecycle & retries | 11 | 0 | 0 | 0 | 0.039s |
| `com.example.DhootaM2PersistenceAndCustodyTest` | M2 Room persistence & custody ACKs | 24 | 0 | 0 | 0 | 14.783s |
| `com.example.DhootaM3SecurityAndIdentityTest` | M3 identity, signatures, E2EE, replay | 36 | 0 | 0 | 0 | 16.634s |
| `com.example.DhootaM4ControlledRelayAndLifecycleTest` | M4 routing, replication, expiry, spam | 35 | 0 | 0 | 0 | 13.812s |
| `com.example.DhootaM4RoutingExperimentsTest` | M4 deterministic routing scenarios | 1 | 0 | 0 | 0 | 0.017s |
| `com.example.DhootaUiTest` | Compose UI & M2 status screens | 5 | 0 | 0 | 0 | 1.439s |
| `com.example.ExampleRobolectricTest` | Robolectric sanity check | 1 | 0 | 0 | 0 | 0.032s |
| `com.example.ExampleUnitTest` | JVM sanity check | 1 | 0 | 0 | 0 | 0.0s |
| `com.example.DhootaM5EndToEndIntegrationTest` | **M5 end-to-end 18 required workflows** | **18** | **0** | **0** | **0** | **6.241s** |
| **TOTAL** | **M1–M5 Regression + M5 Integration** | **147** | **0** | **0** | **0** | — |

- **Android Lint (`:app:lintDebug`):** Passed (`0` errors, `68` warnings; report at `app/build/reports/lint-results-debug.html`).
- **Debug APK Assembly (`:app:assembleDebug`):** Blocked locally at `:app:validateSigningDebug` because `debug.keystore` for `debugConfig` in `app/build.gradle.kts` is not present in the local workspace (`google-services.json` is also absent locally).

---

## 10. Physical-Device Validation Statement

- **Physical multi-device testing was NOT performed.** Running `adb devices -l` reported `List of devices attached` empty (`0` connected physical phones or emulators).
- All 147 automated tests ran under JVM / Robolectric SDK 36 simulation (`DhootaM5EndToEndIntegrationTest`, `DhootaM1`–`DhootaM4`, and `DhootaUiTest`). Real-device Nearby Connections (`Strategy.P2P_CLUSTER`) radio discovery, SAS code UX confirmation between two Android handsets, Doze/background execution on vendor OEMs (Samsung Side Button shortcut), and GPS hardware acquisition remain unverified on physical hardware.

---

## 11. Remaining Limitations & Risks

1. **No Physical Hardware Nearby/Radio Verification:** Real-device RF discovery, Bluetooth/Wi-Fi Direct handoff latency, Android 14+/15+/16 FGS background edge cases across OEM ROMs, and lock-screen notification UX on physical handsets require multi-device field testing.
2. **Unsigned Debug APK Locally (`debug.keystore` / `google-services.json` missing):** `:app:assembleDebug` cannot package an APK locally without the expected `debug.keystore` referenced by the preserved `signingConfigs.debugConfig`.
3. **Unprovisioned Exit Gateway / Healthcare Responder Infrastructure:** By design (DHOOTA Care excluded from DHOOTA One M5), ordinary carriers cannot verify healthcare credentials or decrypt `E2EE_AUTHORIZED_RECIPIENTS` payloads unless an authorized recipient key is explicitly provisioned and pinned via out-of-band/future responder provisioning.
4. **In-Memory Local History After Process Death for Non-Room Metadata:** Core SOS/Outbox/Inbox/Custody/Cancel tombstones and active SOS categories persist durability via Room `MessageEntity` & `RoutingStateEntity`, while detailed Bystander form notes not embedded in the short `name` summary and fine-grained per-screen UI transiently live in `DhootaStateRepository` state.
