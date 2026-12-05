# DHOOTA — Milestone 1 Transport Reliability Report

**Milestone:** 1 of 6 — Nearby Transport Reliability, Delivery Accounting and Retry Eligibility  
**Application ID:** `com.aistudio.dhoota.kxrvqm` (`namespace = "com.example"`)  
**Transport Dependency:** `com.google.android.gms:play-services-nearby:19.5.1` (`Strategy.P2P_CLUSTER`, service ID `org.dhoota.sos`)  
**Toolchain Verified:** Gradle `9.3.1` (executed via `gradle`; Gradle wrapper `./gradlew` is unsupported in this cloud build container), AGP `9.1.1`, Kotlin plugin `2.4.21`, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`, JVM `21.0.13`

---

## 1. Source Files Inspected

All files below were inspected directly in the current workspace before making changes (**VERIFIED IN SOURCE**):

- `build.gradle.kts`
- `settings.gradle.kts`
- `gradle/libs.versions.toml`
- `gradle/wrapper/gradle-wrapper.properties`
- `app/build.gradle.kts`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/java/com/example/core/DhootaModels.kt`
- `app/src/main/java/com/example/core/DhootaProtocol.kt`
- `app/src/main/java/com/example/core/MeshRouter.kt`
- `app/src/main/java/com/example/core/DhootaStateRepository.kt`
- `app/src/main/java/com/example/service/CarrierForegroundService.kt`
- `app/src/main/java/com/example/service/PermissionAndRadioHelper.kt`
- `app/src/main/java/com/example/ui/screens/SosScreen.kt`
- `app/src/test/java/com/example/DhootaCoreUnitTest.kt`
- `app/src/test/java/com/example/DhootaUiTest.kt`
- `app/src/test/java/com/example/ExampleRobolectricTest.kt`

*Workspace note:* Additional reference design files (`Frontend/`, `code.html`, `dhoota_design_system.md`, `stitch_extension_prompt_dhoota_63c488.md`, `untitled.tsx`) exist at workspace root from other sessions; they are outside the `:app` Gradle source set and were left untouched.

---

## 2. Baseline Build and Test Output (Before Changes)

- **Baseline unit & Robolectric UI tests (`gradle :app:testDebugUnitTest --rerun-tasks`):**
  - `BUILD SUCCESSFUL in 44s` (33 actionable tasks executed)
  - 21 tests passed, 0 failed, 0 skipped (`DhootaCoreUnitTest`: 15, `DhootaUiTest`: 4, `ExampleRobolectricTest`: 1, `ExampleUnitTest`: 1)
  - Evidence: **VERIFIED BY UNIT TEST**
- **Baseline Android Lint (`lint_applet` / `gradle lint`):**
  - `BUILD SUCCESSFUL in 56s` (`app/build/reports/lint-results-debug.html` generated, 0 lint errors)
  - Evidence: **VERIFIED IN SOURCE**
- **Connected devices (`adb devices -l`):**
  - Not available in this cloud build environment (no ADB daemon or attached Android emulator/hardware exists in the container).
  - **PHYSICAL VALIDATION: NOT PERFORMED** (**NOT TESTED**)

---

## 3. Confirmed Bugs Found in Baseline Source

All four risk areas from the M1 brief were confirmed directly in the baseline source (**VERIFIED IN SOURCE**):

1. **Premature forwarding record (`MeshRouter.kt`):**
   - `onPeerConnected()`, `handleIncomingSosOrNewUpdate()`, `startOwnSosBroadcast()`, and `sendOwnSosUpdate()` previously mutated `forwardedNodesBySos` and `ownSos.sentToNodeIds` immediately when emitting `RouterAction.SendToNode`, before `CarrierForegroundService` even resolved an endpoint or finished transmitting. A failed send permanently blocked retry on future encounters.
2. **Missing endpoint mapping silently discarded messages (`CarrierForegroundService.kt`):**
   - `sendToNode()` previously executed `val endpointId = DhootaStateRepository.getEndpointIdForNode(targetNodeId) ?: return`, silently dropping the message with no failure record or retry restoration.
3. **Empty `PayloadTransferUpdate` callback (`CarrierForegroundService.kt`):**
   - `payloadCallback.onPayloadTransferUpdate()` was an empty no-op (`= Unit`). Outgoing payloads were not mapped by `payload.id`, `sendPayload()` success was not distinguished from `PayloadTransferUpdate.Status.SUCCESS`, and `FAILURE` / `CANCELED` / mid-transfer disconnect never released pending transfer state.
4. **Overstated delivery / receipt wording (`SosScreen.kt` & `DhootaProtocol.kt`):**
   - `SosScreen.kt` displayed `"Sent to N nearby phone(s)"` immediately upon routing decision and `"Delivery confirmed by nearby device"` for in-memory `RECEIPT` messages, without clarifying that storage is volatile and not yet durably confirmed.

---

## 4. Source Files Changed / Created

### Created
- `app/src/main/java/com/example/core/TransportDeliveryTracker.kt`
- `app/src/test/java/com/example/DhootaM1TransportReliabilityTest.kt`
- `docs/milestones/M1_TRANSPORT_RELIABILITY_REPORT.md`

### Modified
- `app/src/main/java/com/example/core/DhootaModels.kt`
- `app/src/main/java/com/example/core/DhootaProtocol.kt`
- `app/src/main/java/com/example/core/MeshRouter.kt`
- `app/src/main/java/com/example/core/DhootaStateRepository.kt`
- `app/src/main/java/com/example/service/CarrierForegroundService.kt`
- `app/src/main/java/com/example/ui/screens/SosScreen.kt`
- `app/src/test/java/com/example/DhootaCoreUnitTest.kt`
- `app/src/test/java/com/example/DhootaUiTest.kt`

---

## 5. Exact Changes Made

- **Added `TransportDeliveryTracker.kt`:**
  - Defined `TransferState` (`NOT_ATTEMPTED`, `PENDING`, `TRANSPORT_IN_PROGRESS`, `TRANSPORT_COMPLETED`, `TRANSPORT_FAILED`, `RETRY_ELIGIBLE`).
  - Defined `NearbyTransferStatus` (`IN_PROGRESS`, `SUCCESS`, `FAILURE`, `CANCELED`) as a unit-testable mirror of `PayloadTransferUpdate.Status`.
  - Defined stable `TransferMessageKey(sosId, messageType, senderId, sentMs, targetNodeId)` derived purely from existing wire fields (zero on-wire JSON format or protocol version change).
  - Defined `TransferAttemptRecord`, `TransportAttemptStateMachine`, `TransportRetryPolicy`, and PII-safe structured logging (`TransportDiagnosticEvent`, `TransportDiagnosticLogger`, `LogcatTransportDiagnosticLogger`, tag `DHOOTA_M1`).
- **Updated `DhootaModels.kt` & `DhootaProtocol.kt`:**
  - Split `ActiveSosState` delivery tracking into `pendingNodeIds`, `transportCompletedNodeIds`, `retryEligibleNodeIds`, and volatile `receiptSenderIds`, with computed helpers `waitingForNearbyPhone`, `sendingToNearbyPhone`, and `transferFailedWillRetry`.
  - Documented `MessageType.RECEIPT` explicitly as a volatile in-memory application receipt (not durable storage or custody acknowledgement).
- **Updated `MeshRouter.kt`:**
  - Removed premature writes to `forwardedNodesBySos`; renamed to `completedForwardedNodesBySos`, which only records origin/upstream exclusions and targets that genuinely reach `PayloadTransferUpdate.Status.SUCCESS`.
  - Attached `attemptKey` and `attemptNumber` to `RouterAction.SendToNode`.
  - Added transport lifecycle handlers: `onTargetPayloadBound`, `onSendPayloadAccepted`, `onMissingEndpointMapping`, `onSendPayloadTaskFailed`, `onPayloadTransferUpdate`, `onPeerDisconnected`, and `collectDueRetries`.
  - Enforced duplicate suppression while `PENDING` or `TRANSPORT_IN_PROGRESS`, and retry on reconnect for all `RETRY_ELIGIBLE` attempts whose SOS remains active/held.
  - Preserved existing 3-hop routing policy, `UPDATE`-for-unknown upsert, `CANCEL` propagation, and `(type, sosId, senderId)` return-feedback deduplication.
- **Updated `DhootaStateRepository.kt`:**
  - Updated `DhootaTransportBridge.sendToNode(attemptKey, targetNodeId, message)`.
  - Wired all transport lifecycle callbacks, mid-transfer disconnect release in `onPeerDisconnected()` / `clearAllPeers()`, bounded retry execution (`processDueRetries()`), and `DHOOTA_M1` structured logging.
  - Handled missing transport bridge (`bridge == null`) by transitioning the attempt to `RETRY_ELIGIBLE` rather than leaving it permanently stuck in `PENDING`.
- **Updated `CarrierForegroundService.kt`:**
  - In `sendToNode()`: missing `endpointId` now calls `DhootaStateRepository.onMissingEndpointMapping(attemptKey)` and schedules bounded retry check instead of returning silently.
  - Creates `Payload.fromBytes(bytes)`, captures `payload.id`, and binds `(attemptKey, payload.id, endpointId)` **before** invoking `connectionsClient.sendPayload()` to avoid callback races with fast BYTES transfers.
  - `sendPayload().addOnSuccessListener` transitions `PENDING -> TRANSPORT_IN_PROGRESS` only (never `TRANSPORT_COMPLETED`).
  - `sendPayload().addOnFailureListener` and synchronous exceptions record explicit failure and transition to `RETRY_ELIGIBLE`.
  - Implemented `payloadCallback.onPayloadTransferUpdate()` mapping actual Nearby 19.5.1 `PayloadTransferUpdate.Status` constants (`IN_PROGRESS`, `SUCCESS`, `FAILURE`, `CANCELED`) to `DhootaStateRepository.onPayloadTransferUpdate()`.
  - Guarded `onPayloadReceived()` with bounded `recentIncomingPayloadIds` deduplication and ignored incoming payload IDs in `onPayloadTransferUpdate()` to prevent duplicate application processing.
  - Added bounded coroutine retry checker `scheduleRetryCheckIfNeeded()` (canceled on stop/destroy).
- **Updated `SosScreen.kt` (minimal wording accuracy, no UI redesign):**
  - Displays truthful stages: `"Waiting for a nearby phone"`, `"Sending to nearby phone"`, `"Transfer failed — will retry"`, `"Transfer completed (N nearby phone(s))"` (`"Nearby payload transfer finished — storage not yet confirmed"`), and volatile receipt subtitle `"Received by the nearby app — storage not yet confirmed"`.

---

## 6. Transfer State Machine

```text
NOT_ATTEMPTED
    │  routing reserves SendToNode
    ▼
PENDING  ──(duplicate connect/route while in-flight)──► [DUPLICATE_ATTEMPT_SUPPRESSED]
    │
    ├── missing endpoint / bridge absent / sendPayload task failure / disconnect
    │       ▼
    │   TRANSPORT_FAILED ──► RETRY_ELIGIBLE ──(reconnect or bounded backoff due)──► PENDING (attempt + 1)
    │
    └── sendPayload() task accepted or PayloadTransferUpdate.IN_PROGRESS
            ▼
        TRANSPORT_IN_PROGRESS
            ├── PayloadTransferUpdate.FAILURE / CANCELED / peer disconnect
            │       ▼
            │   TRANSPORT_FAILED ──► RETRY_ELIGIBLE ──(reconnect or bounded backoff due)──► PENDING (attempt + 1)
            │
            └── PayloadTransferUpdate.SUCCESS
                    ▼
                TRANSPORT_COMPLETED  (Nearby transfer finished; NOT durable custody)
```

Evidence: **VERIFIED IN SOURCE**, **VERIFIED BY UNIT TEST**

---

## 7. Retry Implementation

- **Eligible failure cases handled:**
  1. Missing Nearby endpoint mapping (`MISSING_ENDPOINT_MAPPING`) — **VERIFIED BY UNIT TEST**
  2. `sendPayload()` task failure or thrown exception (`SEND_PAYLOAD_FAILED`) — **VERIFIED BY UNIT TEST**
  3. `PayloadTransferUpdate.Status.FAILURE` (`NEARBY_TRANSFER_FAILURE`) — **VERIFIED BY UNIT TEST**
  4. `PayloadTransferUpdate.Status.CANCELED` (`NEARBY_TRANSFER_CANCELED`) — **VERIFIED BY UNIT TEST**
  5. Remote peer disconnects mid-transfer (`PEER_DISCONNECTED_DURING_TRANSFER`) — **VERIFIED BY UNIT TEST**
  6. Remote peer reconnects later (`onPeerConnected()` on stable `nodeId`) — **VERIFIED BY UNIT TEST**
- **Loop prevention / bounds (`TransportRetryPolicy`):**
  - Exponential delay for in-connection retries: base `2,500 ms` (`2.5 s`, `5 s`, `10 s`, capped at `15,000 ms`).
  - Automatic in-connection retries capped at `MAX_AUTO_RETRIES_PER_CONNECTION = 3`; after cap, retry waits for a new peer connection event.
  - Reconnect-triggered retries fire once per reconnect event and suppress duplicates while an attempt is `PENDING` or `TRANSPORT_IN_PROGRESS`.
- **Scope note:** Retry state is strictly in-memory for the running process. Process-death recovery is **NOT** implemented in M1 (deferred to Room persistent outbox in M2).

---

## 8. Tests Added (`DhootaM1TransportReliabilityTest.kt`)

11 new test methods covering all 14 required M1 criteria (**VERIFIED BY UNIT TEST**):

1. `t01_and_t02_creatingSendAction_entersPendingAndDoesNotMarkTargetTransferred`
2. `t03_sendPayloadTaskSuccessAlone_movesToInProgressNotCompleted`
3. `t04_and_t11_genuineTransportSuccess_marksCompletedWithoutFalseDurableCustodyOrReceipt`
4. `t05_transportFailure_releasesPendingAndMarksRetryEligible`
5. `t06_transportCanceled_releasesPendingAndMarksRetryEligible`
6. `t07_missingEndpointMapping_recordsExplicitFailureAndAllowsLaterRetry`
7. `t08_disconnectMidTransferAndReconnect_allowsRetryAndCompletesOnSecondAttempt`
8. `t09_duplicateConnectionEvent_doesNotSubmitDuplicateInFlightPayload`
9. `t10_updateForExistingSos_hasDistinctTransferIdentityFromOriginalSosAndPriorUpdates`
10. `boundedRetryDelayAndCap_preventTightLoop_andUnmappedIncomingTransferUpdateIsIgnored`
11. `diagnosticLogs_neverContainVictimNameOrRawGpsCoordinates`

---

## 9. Existing Tests Executed and Results

Executed via `gradle :app:testDebugUnitTest --rerun-tasks` after all M1 changes:

| Test Suite | Tests | Passed | Failed | Skipped | Evidence |
|---|---:|---:|---:|---:|---|
| `DhootaM1TransportReliabilityTest` | 11 | 11 | 0 | 0 | **VERIFIED BY UNIT TEST** |
| `DhootaCoreUnitTest` | 15 | 15 | 0 | 0 | **VERIFIED BY UNIT TEST** |
| `DhootaUiTest` (Robolectric Compose) | 4 | 4 | 0 | 0 | **VERIFIED BY UNIT TEST** |
| `ExampleRobolectricTest` | 1 | 1 | 0 | 0 | **VERIFIED BY UNIT TEST** |
| `ExampleUnitTest` | 1 | 1 | 0 | 0 | **VERIFIED BY UNIT TEST** |
| **Total** | **32** | **32** | **0** | **0** | **VERIFIED BY UNIT TEST** |

- `compile_applet`: `Build succeeded - the applet is compiled` (**VERIFIED IN SOURCE**).
- Note on existing tests: zero tests were deleted, skipped, or weakened. `DhootaCoreUnitTest` (2 tests) and `DhootaUiTest` (1 test) were updated strictly to reflect non-premature transport completion and intentional M1 delivery status wording.

---

## 10. Lint Result

Executed via `lint_applet` (`gradle lint`) after all M1 changes:
- `BUILD SUCCESSFUL in 44s` (`app/build/reports/lint-results-debug.html`, 0 errors).
- Evidence: **VERIFIED IN SOURCE**.

---

## 11. Physical Device Results

**PHYSICAL VALIDATION: NOT PERFORMED** (**NOT TESTED**)

- No physical Android devices or ADB daemon are attached to this cloud build environment.
- Real-radio Nearby Connections discovery, `Strategy.P2P_CLUSTER` connection stability, `PayloadTransferUpdate` callback timing on live Bluetooth/Wi-Fi Direct hardware, 3× repeated SOS sends (Phone A → Phone B), and physical mid-transfer interruption/reconnect remain **NOT TESTED** until executed on two physical Android phones.

---

## 12. Remaining Limitations

1. **No durable storage or process-death recovery:** All held alerts, own SOS state, and `transferAttempts` live in memory inside `DhootaStateRepository`. If the OS kills the process, pending/retryable attempts and held alerts are lost (**VERIFIED IN SOURCE**).
2. **Volatile `RECEIPT` only:** `MessageType.RECEIPT` confirms only that the peer app admitted the SOS into in-memory state — NOT that it persisted it to disk or accepted durable custody (**VERIFIED IN SOURCE**).
3. **Physical Nearby radio behavior unverified on hardware:** Actual `ConnectionsClient` callback ordering and airplane-mode radio reconnect behavior require physical two-phone testing (**NOT TESTED**).
4. **Multi-hop relay end-to-end unverified on hardware:** Three-hop routing logic is **VERIFIED BY UNIT TEST**, while real multi-phone physical relay remains **NOT TESTED**.

---

## 13. Exact M2 Prerequisites

Before starting Milestone 2 (Durable Room Persistence, Persistent Outbox, and True Custody ACK):

1. Review and approve this Milestone 1 report.
2. Optionally run the two-phone physical validation (Phone A → Phone B, 3× sends + interrupted transfer/reconnect) capturing `adb logcat -s DHOOTA_M1` to promote physical transport validation from **NOT TESTED** to **VERIFIED ON DEVICE**.
3. Keep M1's `TransferMessageKey`, `TransferState`, and `CarrierForegroundService` `PayloadTransferUpdate` hooks intact so M2 can back `transferAttempts` and `heldAlerts` with Room tables (`outbox_attempts`, `held_alerts`) and replace volatile `RECEIPT` wording with durable custody acknowledgement only after a committed Room write succeeds.
