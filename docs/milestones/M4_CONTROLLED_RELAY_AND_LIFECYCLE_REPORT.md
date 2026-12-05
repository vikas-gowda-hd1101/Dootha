# DHOOTA — Milestone 4 Controlled Relay, Routing, Custody & Lifecycle Verification Report

**Milestone:** 4 of 6 — Controlled Relay, Destination-Aware Routing, Emergency Lifecycle, Responder Feedback & Anti-Spam Controls  
**Report Path:** `docs/milestones/M4_CONTROLLED_RELAY_AND_LIFECYCLE_REPORT.md`  
**Project Identity:** Single-module Android Kotlin / Jetpack Compose app (`applicationId = "com.aistudio.dhoota.kxrvqm"`, `namespace = "com.example"`)  
**Transport Dependency:** Google Nearby Connections `19.5.1` (`Strategy.P2P_CLUSTER`, `DHOOTA_SERVICE_ID = "org.dhoota.sos"`)  
**Persistence Engine:** AndroidX Room `2.7.0` + KSP `2.3.14` (declared `version = 4`, `exportSchema = true`, non-destructive `MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4`)  
**Verification Verdict:** **BLOCKED / FAIL (NOT VERIFIED AT RUNTIME)** — Live Gradle compilation, unit tests, Robolectric UI tests, synthetic simulation tests, and Android Lint **failed before compilation** in this workspace because `app/build.gradle.kts` requires `platforms;android-36.1` whose SDK package/license is absent on the host (`C:\Users\manju\AppData\Local\Android\Sdk`). Furthermore, direct source inspection uncovered **compile-breaking symbol mismatches** in M4 code and tests, **38 conflicting leftover prototype files** (`2026-12-05`) inside `app/src/`, **missing Room schema files (`3.json`, `4.json`)**, and **incomplete live wiring** between the new `com.example.routing` engines and `MeshRouter` / `DhootaStateRepository`.  
**Physical-Device Validation:** **NOT PERFORMED** (`adb devices -l` attached devices: `0`).

---

## 1. Milestone Overview

Milestone 4 (M4) aims to upgrade DHOOTA's baseline M1–M3 opportunistic 3-hop relay into a **controlled, policy-aware, lifecycle-bounded store-carry-forward emergency relay** without violating M1 transport reliability, M2 durable Room persistence/custody accounting, or M3 cryptographic security and privacy guarantees.

### M4 Objectives & Scope
1. **Destination-Policy-Aware Routing:** Introduce explicit destination policies (`DestinationPolicyCatalog`, `DestinationAwareRoutingEngine`) that separate connected Nearby endpoints, authenticated devices, trusted peers, opted-in carriers, authorized E2EE recipients, community helpers, and unprovisioned healthcare/gateway targets, while rejecting self-declared roles (`"Doctor"`, `"ASHA"`) as authorization proof.
2. **Bounded Replication / Copy Budget:** Replace blind flooding with configurable bounded replication (`ControlledReplicationManager`, `ReplicationStrategy.SPRAY_AND_WAIT_BINARY` / `SPRAY_AND_WAIT_SOURCE`), backed by persistent Room copy budgets (`forwarding_budgets`) and per-transfer reservations (`budget_reservations`) committed only upon durable `CUSTODY_ACK`.
3. **Verifiable PII-Free Relay Trail:** Record cryptographically attested relay hops (`RelayPathTracker`, `relay_path_events`) and custody-confirmed hops using opaque node IDs only.
4. **Notification Separation & Alert Fatigue Controls:** Separate carrier store-carry-forward participation from full-screen emergency alarms (`NotificationGatePolicy`, `notification_suppression`) with durable deduplication and per-origin/global alert rate caps.
5. **Offline-Aware Emergency Lifecycle & Location Coalescing:** Handle TTL, expiry, offline clock drift quarantine (`ClockConfidenceEvaluator`), coalesced/ordered GPS updates (`LocationUpdateCoordinator`), and origin-authenticated cancellation precedence (`CancellationLifecycleCoordinator`).
6. **Durable Responder Feedback & Unprovisioned Exit Gateway Boundary:** Persist signed responder status updates (`ResponderFeedbackManager`, `responder_feedback`) separately from per-hop `CUSTODY_ACK`, use truthful non-misleading copy, and provide an explicit fail-closed `ExitGatewayTransport` stub (`UnprovisionedExitGatewayStub`) with zero external transmission.
7. **Anti-Spam & Resource Controls:** Enforce wire/attestation size bounds, rate limits (`rate_limit_events`), outbox/feedback capacity caps, bounded diagnostic ring buffers, and safe storage eviction (`ResourceAndSpamGuard`).
8. **Deterministic Routing Comparison Harness:** Provide synthetic encounter trace comparisons (`DhootaM4RoutingExperimentsTest`) explicitly distinguished from physical-device validation.

**Scope Boundary:** M5 (real PHC CA / verified healthcare credentials, production hospital/exit-gateway server integration, full UI redesign) was **NOT** started and no source/build files were modified during this verification.

---

## 2. Implementation Details

All findings below are established by **CODE INSPECTION** of the workspace files (`app/src/`, `app/schemas/`, `docs/milestones/`).

### 2.1 Files Created for M4
| File Path | Purpose & Implemented Contents | Inspection Notes |
|---|---|---|
| `app/src/main/java/com/example/routing/DestinationPolicyAndRoutingEngine.kt` | Defines `RoutingDecisionReason`, `PeerRoutingProfile`, `DestinationPolicySpec`, `DestinationPolicyCatalog`, `ForwardingEvaluationContext`, `RoutingDecision`, and `DestinationAwareRoutingEngine.evaluateForwarding()`. | Pure evaluation logic; **not called** anywhere in `MeshRouter.kt` or `DhootaStateRepository.kt`. |
| `app/src/main/java/com/example/routing/ControlledReplicationManager.kt` | Defines `ReplicationStrategy`, `ReplicationConfig`, `BudgetReservationOutcome`, and `ControlledReplicationManager` (`initializeBudgetIfAbsent`, `reserveCopiesForHandoff`, `commitHandoffAfterCustodyAck`, `releaseReservationOnFailureOrExpiry`, `reconcileExpiredReservations`). | `reserveCopiesForHandoff()` is **not called** in live forwarding (`MeshRouter`/`DhootaStateRepository`). |
| `app/src/main/java/com/example/routing/EmergencyLifecycleManager.kt` | Defines `ClockConfidenceEvaluator` (`LifecycleFreshnessState`, `ClockConfidence`, `ClockAssessment`), `RelayPathTracker`, `LocationUpdateCoordinator`, and `CancellationLifecycleCoordinator`. | `CancellationLifecycleCoordinator` contains **compile errors** against `DhootaDatabase`, `MessageDao`, `ReplayProtectionDao`, `ReplayRecordEntity`, and `SosSequenceEntity`. |
| `app/src/main/java/com/example/routing/NotificationAndFeedbackManager.kt` | Defines `NotificationGatePolicy`, `ResponderFeedbackType`, `ResponderFeedbackManager`, `ResourceLimitsConfig`, `ResourceAndSpamGuard`, and `BoundedDiagnosticLogBuffer`. | `ResourceAndSpamGuard.enforceSafeStorageCap()` calls nonexistent `messageDao.getAllMessages()` (**compile error**). |
| `app/src/main/java/com/example/routing/ExitGatewayContract.kt` | Defines `ExitGatewayConfig`, `GatewaySubmissionRequest`, `GatewaySubmissionResult`, `ExitGatewayTransport`, and `UnprovisionedExitGatewayStub`. | Always fails closed with `DisabledInCurrentMilestone`. |
| `app/src/main/java/com/example/persistence/DhootaRoutingEntities.kt` | Defines Room v4 entities (`ForwardingBudgetEntity`, `BudgetReservationEntity`, `RelayPathEventEntity`, `ResponderFeedbackEntity`, `NotificationSuppressionEntity`, `RateLimitEventEntity`) and 5 DAOs (`ForwardingBudgetDao`, `RelayPathDao`, `ResponderFeedbackDao`, `NotificationSuppressionDao`, `RateLimitDao`). | Entities and DAOs align with `DhootaDatabase` v4 and `MIGRATION_3_4`. |
| `app/src/test/java/com/example/DhootaM4ControlledRelayAndLifecycleTest.kt` | 35 unit/Robolectric/Room tests (`t01`–`t35`) covering `com.example.routing` classes, v3→v4 migration, and Compose UI labels. | Contains **compile errors** (`PeerTrustState.UNVERIFIED_PEER`, `db.sosSequenceDao()`, `highestEventSeq`) and a **Room v3/v4 DDL schema mismatch in `t35`**. Tests routing classes in isolation rather than live `MeshRouter` integration. |
| `app/src/test/java/com/example/DhootaM4RoutingExperimentsTest.kt` | 1 deterministic synthetic encounter simulation test (`runAllDeterministicRoutingExperimentsAndVerifyControlledRelayGuarantees`) across 8 scenarios × 4 strategies. | Contains **compile error** (`PeerTrustState.UNVERIFIED_PEER` at line 92). |

### 2.2 Files Modified for M4 (Relative to M3 Baseline)
| File Path | Changes Observed in Source | Inspection Notes |
|---|---|---|
| `app/src/main/java/com/example/persistence/DhootaDatabase.kt` | Bumped `@Database(version = 4, exportSchema = true)`, registered 6 new M4 entities (16 total) and 5 DAOs (14 total), added `MIGRATION_3_4`, updated `ALL_MIGRATIONS`. | `app/schemas/com.example.persistence.DhootaDatabase/` still contains **only `2.json`** (`3.json` and `4.json` are missing). |
| `app/src/main/java/com/example/core/DhootaProtocol.kt` | Added `feedbackType: String? = null` field and JSON serialization/deserialization on `DhootaMessage`. | Preserves `v = 1` / `v = 2` wire compatibility. |
| `app/src/main/java/com/example/core/DhootaModels.kt` | Added `freshnessState`, `expiresAtMs`, `verifiedRelayTrail`, `destinationPolicy` to `HeldAlert`; `verifiedRelayTrail`, `responderFeedbackNotes`, `deliveryNotConfirmedNote` to `ActiveSosState`; `expiredOrQuarantinedCount`, `verifiedRelayTrailsBySos` to `DhootaAppState`. | Defaults keep existing constructors compatible. |
| `app/src/main/java/com/example/core/DhootaStateRepository.kt` | Instantiates M4 managers in `init()`, adds `attachM4RoutingForTest()`, `getExitGatewayTransport()`, `getDiagnosticLogSnapshot()`, reconciles budget reservations on restart, runs `checkWireAndAttestationBounds()`, initializes budget on `AdmittedNew`, evaluates `ClockConfidenceEvaluator` and `NotificationGatePolicy` on `AdmittedNew`, commits budget + records custody hop on `CUSTODY_ACK`, runs `CancellationLifecycleCoordinator` on `CANCEL`, ingests/creates `ResponderFeedbackManager` records on `GOING`, and filters outgoing location updates via `LocationUpdateCoordinator`. | Contains **compile errors** on lines 709 and 734 (`updatedRecord.key.asStableKey()` — method does not exist on `TransferMessageKey`). Critical routing/budget/spam/feedback hooks remain **unwired** in `MeshRouter` forwarding paths. |
| `app/src/main/java/com/example/security/MessageSecurityEngine.kt` | Defines all 8 `DestinationPolicies`, chained `;`-delimited relay attestations (`MAX_RELAY_ATTESTATION_CHAIN = 4`, `MAX_RELAY_ATTESTATION_BYTES = 2_048`, `VerifiedRelayAttestationEntry`, `verifyRelayAttestationChain()`), and `allowUncertainClockQuarantine` parameter on `DhootaProtocolValidator.validateMessage()`. | `DhootaStateRepository` calls `validateMessage()` with `allowUncertainClockQuarantine = false` (default). |
| `app/src/main/java/com/example/ui/screens/CarrierHomeScreen.kt` | `HeldAlertCard` renders `EXPIRED` and `EXPIRY UNCERTAIN` badges and `"Verified path: ..."` trail (`home_held_alert_trail_<sosId>`). | Relies on `HeldAlert.freshnessState` / `verifiedRelayTrail` fields. |
| `app/src/test/java/com/example/DhootaUiTest.kt` | Updated `sosScreen_showsWaitingThenSentReceivedAndHelpIsComing` assertions to `"Peer responded: Rohan"` and `"Reported heading over — arrival & healthcare role unverified"`. | Matches `SosScreen.kt` lines 543–548 (`goingHelpers` copy). |
| `app/src/main/java/com/example/ui/screens/SosScreen.kt` | Displays `"Verified relay path"` (`sos_status_relay_trail`), `"Destination delivery not confirmed"` (`sos_status_delivery_unconfirmed`), `"Responder feedback"` (`sos_status_feedback_<idx>`), and truthful `"Peer responded: <name>"` / `"Reported heading over — arrival & healthcare role unverified"` copy. | Still displays `"Location updates broadcast automatically every 10 seconds"` (line 312) while `CarrierForegroundService` line 695 loops at `15_000L` ms. |

### 2.3 Workspace Contamination / Uncleaned Legacy Prototype Files (`2026-12-05`)
Direct workspace inspection revealed **38 leftover source and test files** dated `2026-12-05 16:06:34` from an earlier 5-role simulator architecture co-existing inside `app/src/` alongside the `2026-12-06` M1–M4 codebase:
- `app/src/main/java/com/example/data/local/` (9 files, including a duplicate `DhootaDatabase` and `SimulatorRepository`)
- `app/src/main/java/com/example/domain/` (5 files, including duplicate `DhootaModels` and `StoreAndForwardRoutingEngine`)
- `app/src/main/java/com/example/ui/components/` (3 files), `ui/navigation/` (2 files), `ui/state/` (1 file), `ui/screens/` (13 legacy screens: `VictimDashboardScreen.kt`, `NetworkSimulatorScreen.kt`, etc.)
- `app/src/test/java/com/example/` (5 legacy test files: `DhootaLifecycleUnitTest.kt`, `DhootaMilestone1AcceptanceTest.kt`, `DhootaMilestone2AcceptanceTest.kt`, `DhootaRedesignUiTest.kt`, `DhootaRoutingAndReconciliationUnitTest.kt`)

These files are **not** isolated from `:app` compilation and reference removed `com.example.ui.theme` tokens (`EmergencyRedBright`, `StatusAmber`, `StatusAmberContainer`, `StatusEmerald`), which will break Kotlin compilation if `:app` compiles all sources in `app/src/main/java`.

---

## 3. Routing and Relay Behaviour

### 3.1 Destination Policies (`DestinationPolicies` & `DestinationPolicyCatalog`)
Implemented in `MessageSecurityEngine.kt` and `DestinationPolicyAndRoutingEngine.kt` (**VERIFIED BY CODE INSPECTION ONLY**):

| Policy Code | Enabled in M4 | Requires E2EE | Allows General Carrier Relay | Requires Destination Key | Requires Verified Healthcare Credential | Fallback Behaviour |
|---|---|---|---|---|---|---|
| `E2EE_AUTHORIZED_RECIPIENTS` | `true` | `true` | `true` | `true` | `false` | `FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK` |
| `COMMUNITY_ASSISTANCE` | `true` | `false` | `true` | `false` | `false` | `QUEUE_SAFELY_DELIVERY_UNCONFIRMED` |
| `GENERAL_CARRIER_RELAY` | `true` | `false` | `true` | `false` | `false` | `QUEUE_SAFELY_DELIVERY_UNCONFIRMED` |
| `LOCAL_EMERGENCY_BROADCAST` | `true` | `false` | `true` | `false` | `false` | `QUEUE_SAFELY_DELIVERY_UNCONFIRMED` |
| `DIRECT_PEER` | `true` | `false` | `false` | `false` | `false` | `WAIT_FOR_PEER_RECONNECT` |
| `AUTHORIZED_HEALTHCARE_RECIPIENT` | `false` | `true` | `true` | `true` | `true` | `FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK` |
| `HEALTHCARE_CLUSTER` | `false` | `true` | `true` | `true` | `true` | `FAIL_CLOSED_NON_DELIVERY_NO_PLAINTEXT_FALLBACK` |
| `EXIT_GATEWAY` | `false` | `true` | `true` | `true` | `false` | `GATEWAY_NOT_PROVISIONED_QUEUE_LOCALLY` |

### 3.2 Carrier Eligibility & Relay Selection (`DestinationAwareRoutingEngine`)
In `DestinationAwareRoutingEngine.evaluateForwarding()` (standalone engine):
- Rejects self, original sender, or upstream sender (`SELF_OR_ORIGIN_OR_UPSTREAM`).
- Requires `peer.isConnected` (`PEER_NOT_CONNECTED`), `peer.trustState == PeerTrustState.TRUSTED_PEER && peer.isAuthenticatedDevice` (`PEER_NOT_TRUSTED`), and `!ctx.isPeerRateLimited` (`RATE_LIMITED`).
- Enforces cancellation precedence (`MESSAGE_CANCELLED` for non-`CANCEL`) and lifecycle freshness (`MESSAGE_EXPIRED`, `CLOCK_UNCERTAIN_QUARANTINED` for non-`CANCEL`).
- Checks `alreadyCustodyConfirmed` (`ALREADY_ACKNOWLEDGED`) and `alreadyInFlight` (`ALREADY_IN_FLIGHT`).
- Enforces `nextHops = msg.hops + 1 <= maxRelayHops` (`MAX_RELAY_HOPS = 3`; `MAX_HOPS_REACHED`).
- Verifies `destinationKeyProvisioned` and non-blank `encryptedPayload` / `wrappedKeys` for E2EE policies (`DESTINATION_KEY_NOT_PROVISIONED`).
- Prioritizes authorized intended destinations (`AUTHORIZED_DESTINATION`, `isDestinationDelivery = true`, `copiesToAllocate = 1`) even during wait phase (`remainingCopyBudget == 1`), while strictly ignoring `peer.selfDeclaredRole` (`hasVerifiedHealthcareCredential` is always `false` in M4).
- Requires `spec.allowsGeneralCarrierRelay` (`POLICY_REJECTED`) and `peer.carrierEnabled` (`CARRIER_NOT_ENABLED`) for intermediate relay carriers.

### 3.3 Replication-Budget Enforcement (`ControlledReplicationManager`)
- Supports `LEGACY_HOP_FLOOD`, `SPRAY_AND_WAIT_BINARY` (`remainingCopyBudget / 2` when `> 1`, `0` wait phase when `<= 1`), and `SPRAY_AND_WAIT_SOURCE` (`1` when `> 1`, `0` wait phase when `<= 1`), with `ReplicationConfig` defaults (`SMALL_BUDGET = 2`, `DEFAULT_MEDIUM_BUDGET = 4`, `LARGE_BUDGET = 8`, `reservationTimeoutMs = 30_000L`).
- Serializes allocation via `Mutex` + `database.withTransaction` in `forwarding_budgets` and `budget_reservations`.
- `initializeBudgetIfAbsent()` prevents budget inflation on duplicate deliveries (`OnConflictStrategy.IGNORE`).
- `commitHandoffAfterCustodyAck()` commits `RESERVED -> COMMITTED` only after durable `CUSTODY_ACK`; `releaseReservationOnFailureOrExpiry()` and `reconcileExpiredReservations()` restore copies back to `remainingBudget`.

### 3.4 Critical Live Integration Gap (CODE INSPECTION)
While `DestinationAwareRoutingEngine` and `ControlledReplicationManager` implement the above rules internally:
1. **`DestinationAwareRoutingEngine.evaluateForwarding()` is NEVER called in `MeshRouter.kt` or `DhootaStateRepository.kt`.**
2. **`ControlledReplicationManager.reserveCopiesForHandoff()` is NEVER called in `MeshRouter.kt` or `DhootaStateRepository.kt`.**
3. Consequently, in live runtime (`MeshRouter.onPeerConnected()`, `MeshRouter.handleIncomingSosOrNewUpdate()`, `MeshRouter.handleIncomingUpdate()`, `DhootaStateRepository.onIncomingMessagePersisted()`), forwarding still loops over **all** `connectedNodeIds` up to `MAX_RELAY_HOPS = 3` without consulting copy budgets, wait-phase restrictions, `PeerRoutingProfile.carrierEnabled`, or `DestinationAwareRoutingEngine` policies.
4. `DhootaStateRepository.onPayloadTransferUpdate()` (line 709) and `onPayloadTransferUpdatePersisted()` (line 734) attempt to call `updatedRecord.key.asStableKey()`, which does not exist (`keyString` is the actual property), causing a compile error.

---

## 4. Custody and Delivery Accounting

The M4 codebase defines four distinct accounting layers, though runtime integration is only partial (**CODE INSPECTION**):

| Stage | Representation in Source | Trigger & Persistence Guarantee | Current M4 Status |
|---|---|---|---|
| **1. Transport Success** | `TransferState.TRANSPORT_COMPLETED` / `OutboxDeliveryStates.TRANSPORT_COMPLETED_AWAITING_CUSTODY` | Set only on `PayloadTransferUpdate.Status.SUCCESS` via `TransportAttemptStateMachine` and `DhootaPersistenceCoordinator.syncTransferAttempt()`. | Preserved from M1/M2; `DhootaStateRepository` lines 709/734 have compile error on failure cleanup. |
| **2. Durable Custody** | `MessageType.CUSTODY_ACK` (`CustodyAckTypes.DURABLE_CUSTODY`) -> `OutboxDeliveryStates.CUSTODY_CONFIRMED` | Emitted by receiver only **after** `admitIncomingMessageTransactionally()` commits in Room. Sender verifies via `processIncomingCustodyAckTransactionally()`, commits copy budget (`commitHandoffAfterCustodyAck`), and records verified hop (`RelayPathTracker.recordCustodyConfirmedHop`). | Implemented in `DhootaStateRepository` (`AdmittedNew`, `CUSTODY_ACK` handler). Note: `MeshRouter` also still emits legacy volatile `MessageType.RECEIPT`. |
| **3. Responder Acknowledgement** | `ResponderFeedbackType.RESPONDER_ACK`, `ASSISTANCE_ACCEPTED` (`MessageType.GOING` + `feedbackType`) | Signed ECDSA P-256 feedback stored in Room `responder_feedback` (`QUEUED` -> `RELAYED_AWAITING_CUSTODY` -> `DELIVERED_TO_ORIGIN`). `markCarrierGoing()` persists `ASSISTANCE_ACCEPTED`; `ingestIncomingFeedback()` stores and updates `ActiveSosState.responderFeedbackNotes` with truthful copy (`"Peer acknowledged alert: ... (healthcare role unverified)"`, `"Peer responded: ... (reported heading over — arrival & role unverified)"`). | **Partially wired:** Only `ASSISTANCE_ACCEPTED` is triggered from UI (`"I'm going"`). `RESPONDER_ACK` has no UI/trigger path; `getPendingFeedbackForRelay()` / `markFeedbackRelayedAwaitingCustody()` / `markFeedbackDeliveredToOrigin()` are never called in `onPeerConnected()` or `CUSTODY_ACK` handling. |
| **4. Final Resolution** | `ResponderFeedbackType.PHYSICAL_ARRIVAL_REPORTED`, `RESOLUTION_REPORTED`, and `MessageType.CANCEL` | `ResponderFeedbackManager.truthfulStatusText()` formats `"Peer reported arrival: ... (self-reported, unverified)"` and `"Peer reported resolution: ... (self-reported, unverified)"`. | **Partially wired:** `ResponderFeedbackManager` parses these enum types on incoming `GOING`, but **no UI button or repository method** creates `PHYSICAL_ARRIVAL_REPORTED` or `RESOLUTION_REPORTED` feedback, and neither automatically resolves/terminates an active SOS (victim `"I'm safe - cancel SOS"` remains the resolution control). |

---

## 5. Emergency Lifecycle

### 5.1 TTL & Offline Expiry Handling (`ClockConfidenceEvaluator`)
- `ClockConfidenceEvaluator.evaluate()` distinguishes `FRESH_CONFIRMED`, `EXPIRED`, and `EXPIRY_UNCERTAIN_QUARANTINED` using `originSentMs`, `originExpiresAtMs` (`DEFAULT_MESSAGE_TTL_MS = 24h`), `localReceiveWallMs`, continuous monotonic `localReceiveElapsedRealtimeMs` / `nowElapsedRealtimeMs`, `rebootedSinceReceipt`, and `ClockConfidence` (`CONFIDENT` vs `UNCERTAIN_OFFLINE_DRIFT`, bounded by `DEFAULT_MAX_QUARANTINE_SKEW_MS = 24h`).
- **Live Wiring Gaps (CODE INSPECTION):**
  - `DhootaStateRepository.onIncomingMessagePersisted()` (line 868) runs `DhootaProtocolValidator.validateMessage(message, nowMs, requireSignedV2 = true)` with default `allowUncertainClockQuarantine = false` **before** calling `ClockConfidenceEvaluator.evaluate()` at line 1159. Thus, any offline-skewed message (`sentMs > nowMs + 5 min`) or wall-expired message is rejected at line 873 and **never reaches `ClockConfidenceEvaluator` quarantine**.
  - Line 1159 calls `ClockConfidenceEvaluator.evaluate(...)` without Android `SystemClock.elapsedRealtime()` values or reboot detection, and only runs during `AdmittedNew` (never re-evaluated during `recoverFromPersistenceNow()`, `AdmittedUpdate`, or `onPeerConnected()`).
  - `MeshRouter.onPeerConnected()` does **not** filter out `EXPIRED` or `EXPIRY_UNCERTAIN_QUARANTINED` alerts when forwarding held alerts.

### 5.2 SOS Updates & Location Updates (`LocationUpdateCoordinator`)
- `LocationUpdateCoordinator.evaluateOutgoingUpdate()` suppresses identical fixes (`DuplicateSkip`), coalesces jitter within `minUpdateIntervalMs = 15_000L` and `minDisplacementMeters = 10.0` (while immediately emitting `last-known -> LIVE` upgrades), enforces `maxUpdatesPerWindow = 4` per `60_000L` ms, keeps SOS active without fabricating coordinates on `UNAVAILABLE_*`, and provides `isNewerAcceptedLocationUpdate()` for receiver-side `eventSeq` ordering.
- **Live Wiring Defects (CODE INSPECTION):**
  - In `DhootaStateRepository.broadcastOwnSosLocationUpdate()` (lines 1636–1669), `MeshRouter.sendOwnSosUpdate()` constructs the wire `DhootaMessage` with default `eventSeq = 0L`, while `DhootaStateRepository` passes `decision.eventSeq` only to a separate `updateMsg` saved locally via `persistOwnSosInternal()`. Because the wire `UPDATE` sent over Nearby carries `eventSeq = 0L` (matching the initial `SOS` `eventSeq = 0L`), `ReplayProtectionEngine.evaluateAndRecord()` on a receiving v2 device rejects it with `StaleSequenceRejected`.
  - `CarrierForegroundService.startVictimLocationUpdateLoop()` (line 695) polls every `15_000L` ms, whereas `SosScreen.kt` (line 312) tells the user `"every 10 seconds"`.

### 5.3 Cancellation Propagation (`CancellationLifecycleCoordinator`)
- `CancellationLifecycleCoordinator.admitAuthenticatedCancel()` is designed to verify v2 ECDSA origin signature, block cross-origin `CANCEL`, persist `CANCEL_TOMBSTONE` + `sos_sequence_state.cancelled = true` + `MessageLifecycleStates.CANCELLED` in a Room transaction, and allow `CANCEL` propagation even if the original SOS expired or arrived out of order.
- **Confirmed Compile & Wiring Defects (CODE INSPECTION):**
  - `CancellationLifecycleCoordinator` **does not compile** due to 8 nonexistent Room DAO/entity symbols (`database.replayRecordDao()`, `database.sosSequenceDao()`, `sequenceDao.get()`, `messageDao.getMessagesBySosId()`, `replayDao.get()`, `replayDao.insertIgnore()`, `ReplayRecordEntity(..., messageType, payloadHash, seenAtMs)`, `SosSequenceEntity(..., highestEventSeq)`, `messageDao.updateLifecycleForSos()`).
  - In `DhootaStateRepository.onIncomingMessagePersisted()`, `ReplayProtectionEngine.evaluateAndRecord()` runs at line 978 **before** the `MessageType.CANCEL` handler at line 1366. If `cancelOwnSos()` emits `CANCEL` with default `eventSeq = 0L` (from `MeshRouter.cancelOwnSos()` line 1108) for a previously accepted SOS (`latestAcceptedSeq = 0L`), `ReplayProtectionEngine` rejects the `CANCEL` as `StaleSequenceRejected` (`0 <= 0`) before `CancellationLifecycleCoordinator` or `MeshRouter` can process it.

---

## 6. Anti-Spam and Resource Controls

### 6.1 Duplicate Suppression
- **Transport layer:** `TransportAttemptStateMachine.reservePendingAttempt()` suppresses duplicate in-flight (`PENDING` / `TRANSPORT_IN_PROGRESS`) and completed attempts per `TransferMessageKey`; `CarrierForegroundService.recentIncomingPayloadIds` (capped at 512) deduplicates incoming Nearby payload IDs.
- **Persistence / Replay layer:** `DhootaPersistenceCoordinator.admitIncomingMessageTransactionally()` deduplicates by `CanonicalMessageKey` + SHA-256 integrity hash (re-ACKing without duplicating); `ReplayProtectionEngine` deduplicates by `messageId` in `replay_records`.
- **Notification layer:** `NotificationGatePolicy` deduplicates emergency pop-ups in `notification_suppression` keyed by `"alert|<sosId>"`.

### 6.2 Rate Limits, Storage Limits & Queue Limits (`ResourceAndSpamGuard`)
`ResourceLimitsConfig` specifies:
- `maxWireMessageBytes = 16_384` (16 KiB), `maxRelayAttestationBytes = 2_048`, `MAX_RELAY_ATTESTATION_CHAIN = 4`
- `maxPeerTransfersPerWindow = 20`, `maxOriginEventsPerWindow = 8` (`rateWindowMs = 60_000L`)
- `maxPendingOutboxQueue = 400`, `maxPendingFeedback = 100`, `maxForwardingAttemptsPerMessage = 5`
- `maxStoredMessages = 200` (active non-expired `ACTIVE_OWN` / `ACTIVE_INCOMING` SOS rows protected from eviction)
- `BoundedDiagnosticLogBuffer(maxEntries = 100)`
- `NotificationGateConfig`: `maxAlertsPerOriginInWindow = 2`, `maxGlobalAlertsInWindow = 5`, `rateWindowMs = 5 * 60_000L`
- `ConnectionRateLimiter`: `maxPerSourceInWindow = 3`, `maxGlobalInWindow = 12`, `windowMs = 30_000L`

**Confirmed Defect & Wiring Gaps (CODE INSPECTION):**
- `ResourceAndSpamGuard.enforceSafeStorageCap()` (line 510) calls nonexistent `messageDao.getAllMessages()` (**compile error**).
- In `DhootaStateRepository`, **only `checkWireAndAttestationBounds()`** is invoked (line 1056). `checkAndRecordOriginEventRate()`, `checkAndRecordPeerTransferRate()`, `checkOutboxAndFeedbackCapacity()`, and `enforceSafeStorageCap()` are never called by live repository flows (only M2's `DhootaPersistenceCoordinator.runBoundedRetentionCleanup()` runs at init).

---

## 7. Security and Privacy

### 7.1 Preserved M3 Design & Incoming Security Gate
By **CODE INSPECTION** of `DeviceIdentityManager.kt`, `PeerTrustManager.kt`, `MessageSecurityEngine.kt`, `LocalPayloadCipher.kt`, `DhootaDatabase.kt`, and `DhootaStateRepository.kt`:
- **Device Identity:** ECDSA P-256 signing + RSA-2048 OAEP-SHA256 encryption keys in Android Keystore (`AndroidKeystoreDeviceKeyBackend`); Room `device_identity` stores only public keys and SHA-256 fingerprints; key invalidation/replacement fails closed and surfaces `identityError`.
- **Encrypted Payloads:** Hybrid E2EE (`DhootaPayloadEncryptor`: 256-bit AES CEK + 12-byte random IV + AES-256-GCM with canonical header AAD + RSA-2048-OAEP CEK wrapping) and M2 at-rest encryption (`AndroidKeystoreAesGcmCipher`) remain unchanged; `allowBackup="false"`, `backup_rules.xml`, and `data_extraction_rules.xml` remain intact.
- **Chained Relay Attestation:** `DhootaMessageSigner.verifyRelayAttestationChain()` and `DhootaProtocolValidator.validateMessage()` verify every `;`-delimited relay hop signature, monotonic hop number, `nodeId` binding, and `<= 2_048` byte / `<= 4` chain bounds without altering `originSignature`.
- **Privacy-Safe Discovery & Logs:** `CarrierForegroundService` advertises `"DHOOTA|<nodeId>"` (`formatPrivacySafeAdvertisedName`); `RelayPathTracker` and `TransportDiagnosticEvent` exclude victim names, GPS coordinates, and medical details.

### 7.2 Security & Reliability Risks / Regressions Found in Inspection
1. **Runtime verification blocked:** Because `:app` fails to configure/compile (SDK 36.1 missing + compile errors listed in Section 8), **none** of the M3 security guarantees are verified by execution after M4 edits.
2. **Outgoing `MeshRouter` v1/v2 `eventSeq = 0` & per-target signing flaw:** `MeshRouter.startOwnSosBroadcast()`, `sendOwnSosUpdate()`, and `cancelOwnSos()` create unsigned `v = 1` templates with `eventSeq = 0L` and `messageId = null`. `DhootaStateRepository.prepareOutboundMessageForSecurity()` signs per `SendToNode` action inside `dispatchActions()`, which (a) generates **different `messageId`s** per connected peer for the same SOS broadcast, and (b) causes `UPDATE` and `CANCEL` packets on the wire to carry `eventSeq = 0L`, causing receiver `ReplayProtectionEngine` to reject them as `StaleSequenceRejected`.
3. **Trust check gap in `MeshRouter`:** `DhootaStateRepository.onPeerConnected()` adds a peer to `MeshRouter` immediately on Nearby `STATUS_OK` before `IDENTITY_HANDSHAKE` arrives (`authenticated = false`), and `MeshRouter` does not gate `SendToNode` on `PeerTrustState.TRUSTED_PEER` / `authenticated` (unlike `DestinationAwareRoutingEngine`, which is unwired). Note that `CarrierForegroundService.onConnectionInitiated()` still enforces `evaluateConnectionInitiated()` before `acceptConnection()`.

---

## 8. Automated Test Results

### 8.1 Exact Commands Executed & Observed Output
Executed in `c:\Users\manju\Downloads\dhoota (1)` using Gradle `9.3.1` and Android Studio JBR (`JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"`):

1. **Unit & Robolectric Test Command:**
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"; & "C:\Users\manju\.gradle\wrapper\dists\gradle-9.3.1-bin\23ovyewtku6u96viwx3xl3oks\gradle-9.3.1\bin\gradle.bat" :app:testDebugUnitTest --rerun-tasks --console=plain
   ```
   **Actual Result:** `BUILD FAILED in 5s` (exit code `1`) during task dependency determination:
   ```text
   Checking the license for package Android SDK Platform 36.1 in C:\Users\manju\AppData\Local\Android\Sdk\licenses
   Warning: License for package Android SDK Platform 36.1 not accepted.

   FAILURE: Build failed with an exception.

   * What went wrong:
   Could not determine the dependencies of task ':app:testDebugUnitTest'.
   > Failed to install the following Android SDK packages as some licences have not been accepted.
        platforms;android-36.1 Android SDK Platform 36.1
   ```

2. **Android Lint Command:**
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"; & "C:\Users\manju\.gradle\wrapper\dists\gradle-9.3.1-bin\23ovyewtku6u96viwx3xl3oks\gradle-9.3.1\bin\gradle.bat" :app:lintDebug --console=plain
   ```
   **Actual Result:** `BUILD FAILED in 2s` (exit code `1`) with the exact same `platforms;android-36.1` license/missing-component failure on `:app:lintReportDebug`.

### 8.2 Inventory of Test Suites on Disk (Not Executed — 0 Passed / Blocked)
All counts below were verified directly via `@Test` inspection in `app/src/test/java/com/example/`:

| Test Class | `@Test` Count | Category | Actual Execution Result | Observed Static / Code Defects |
|---|---:|---|---|---|
| `DhootaM4ControlledRelayAndLifecycleTest` | 35 (`t01`–`t35`) | M4 Unit + Room + Compose UI | **BLOCKED (Not Executed)** | Fails compilation at line 340 (`PeerTrustState.UNVERIFIED_PEER`), lines 1015–1019 (`db.sosSequenceDao()`, `highestEventSeq`), plus transitive calls to broken `CancellationLifecycleCoordinator` and `ResourceAndSpamGuard.enforceSafeStorageCap()`. `t35` v3 SQLite DDL (`device_identity`, `trusted_peers`, `replay_records`, `sos_sequence_state`) mismatches actual Room v3/v4 schemas. |
| `DhootaM4RoutingExperimentsTest` | 1 (`runAllDeterministicRoutingExperimentsAndVerifyControlledRelayGuarantees`) | M4 Synthetic Encounter Trace Simulation (8 scenarios × 4 strategies) | **BLOCKED (Not Executed)** | Fails compilation at line 92 (`PeerTrustState.UNVERIFIED_PEER`). Note: even when fixed, this is a synthetic simulation harness, **not** live runtime or physical-device testing. |
| `DhootaM3SecurityAndIdentityTest` | 36 (`test01`–`test36`) | M3 Security & Identity Regression | **BLOCKED (Not Executed)** | Blocked by `:app` SDK 36.1 error and `:app` compile errors in `DhootaStateRepository`, `EmergencyLifecycleManager`, `NotificationAndFeedbackManager`, and legacy 2026-12-05 files. |
| `DhootaM2PersistenceAndCustodyTest` | 24 (`test01`–`test24`) | M2 Persistence & Custody Regression | **BLOCKED (Not Executed)** | Blocked by `:app` build/compile errors. |
| `DhootaM1TransportReliabilityTest` | 11 | M1 Transport Reliability Regression | **BLOCKED (Not Executed)** | Blocked by `:app` build/compile errors. |
| `DhootaCoreUnitTest` | 15 | Core MeshRouter & Math | **BLOCKED (Not Executed)** | Blocked by `:app` build/compile errors. |
| `DhootaUiTest` | 5 | Compose UI (Robolectric) | **BLOCKED (Not Executed)** | Updated for M4 responder copy (`"Peer responded: Rohan"`); blocked by `:app` build/compile errors. |
| `ExampleRobolectricTest` | 1 | Template Robolectric sanity | **BLOCKED (Not Executed)** | Blocked by `:app` build/compile errors. |
| `ExampleUnitTest` | 1 | Template JVM sanity | **BLOCKED (Not Executed)** | Blocked by `:app` build/compile errors. |
| **Leftover 2026-12-05 Prototype Tests** (`DhootaLifecycleUnitTest`: 5, `DhootaMilestone1AcceptanceTest`: 2, `DhootaMilestone2AcceptanceTest`: 5, `DhootaRedesignUiTest`: 4, `DhootaRoutingAndReconciliationUnitTest`: 8) | 24 | Stale 5-role simulator tests | **BLOCKED (Not Executed)** | Co-located in `app/src/test/` against incompatible `2026-12-05` `data.local` / `domain` / `ui.theme` symbols. |
| **Total on Disk** | **153** (129 M1–M4 + 24 stale) | — | **0 Executed / 0 Passed** | **Build & Compilation Blocked** |

*(Also present in `app/src/androidTest/java/com/example/`: `ExampleInstrumentedTest.kt`, 1 test — not executed.)*

### 8.3 Exact Compile-Breaking Defects Observed by Static Code Inspection
1. `DhootaStateRepository.kt` lines 709 & 734: `updatedRecord.key.asStableKey()` — `TransferMessageKey` only defines `keyString`, not `asStableKey()`.
2. `EmergencyLifecycleManager.kt` (`CancellationLifecycleCoordinator`): calls nonexistent `database.replayRecordDao()`, `database.sosSequenceDao()`, `sequenceDao.get()`, `messageDao.getMessagesBySosId()`, `replayDao.get()`, `replayDao.insertIgnore()`, `messageDao.updateLifecycleForSos()`, and nonexistent fields `ReplayRecordEntity(messageType, payloadHash, seenAtMs)` and `SosSequenceEntity(highestEventSeq)`.
3. `NotificationAndFeedbackManager.kt` (`ResourceAndSpamGuard` line 510): calls nonexistent `messageDao.getAllMessages()` (`MessageDao` defines `getOldestFirst()`).
4. `DhootaM4ControlledRelayAndLifecycleTest.kt` lines 340, 1015–1019, 1376–1415: nonexistent `PeerTrustState.UNVERIFIED_PEER`, `db.sosSequenceDao()`, `highestEventSeq`, and mismatched `t35` v3 SQLite schema DDL.
5. `DhootaM4RoutingExperimentsTest.kt` line 92: nonexistent `PeerTrustState.UNVERIFIED_PEER`.
6. Legacy `2026-12-05` files (`VictimDashboardScreen.kt`, `DhootaComponents.kt`, `PlainLanguageStatus.kt`, `SimulatorInspectorComponents.kt`, etc.) inside `app/src/main/java/`: reference missing `com.example.ui.theme` colors (`EmergencyRedBright`, `StatusAmber`, `StatusAmberContainer`, `StatusEmerald`).

---

## 9. Regression Verification

- **M1 Suite (`DhootaM1TransportReliabilityTest`, `DhootaCoreUnitTest`):** **NOT VERIFIED / BLOCKED.** Could not execute due to Gradle SDK 36.1 failure and `:app` compile errors (`DhootaStateRepository.kt` lines 709 & 734, etc.).
- **M2 Suite (`DhootaM2PersistenceAndCustodyTest`):** **NOT VERIFIED / BLOCKED.** Could not execute. Note by inspection: `test20_migration1To2PreservesAllExistingRecordsNonDestructively` opens a v1 database using `DhootaDatabase.createPersistent()`, which now runs `MIGRATION_1_2` -> `MIGRATION_2_3` -> `MIGRATION_3_4`; this path could not be verified at runtime.
- **M3 Suite (`DhootaM3SecurityAndIdentityTest`):** **NOT VERIFIED / BLOCKED.** Could not execute. By inspection, M4's `MeshRouter` `eventSeq = 0` / per-target signing behavior creates a live-runtime regression risk for M3 `ReplayProtectionEngine` on `UPDATE` and `CANCEL` messages (Section 7.2).
- **UI Suite (`DhootaUiTest`):** **NOT VERIFIED / BLOCKED.** Modified in M4 for responder wording; could not compile or execute.

**Conclusion:** Zero M1, M2, or M3 regressions can be ruled out until all compile blockers are resolved and the full `:app:testDebugUnitTest` suite executes cleanly after final edits.

---

## 10. Known Limitations and Unresolved Risks

1. **Host SDK & Build Blocker:** `app/build.gradle.kts` configures `compileSdk { version = release(36) { minorApiLevel = 1 } }` while only `android-36` is installed locally; additionally, `testOptions` points to a Linux container Robolectric cache path (`/home/appuser/.m2/...`).
2. **M4 Source & Test Compile Errors:** Code in `DhootaStateRepository.kt`, `EmergencyLifecycleManager.kt`, `NotificationAndFeedbackManager.kt`, `DhootaM4ControlledRelayAndLifecycleTest.kt`, and `DhootaM4RoutingExperimentsTest.kt` contains unresolved references that could not have passed `:app:testDebugUnitTest` as currently saved on disk.
3. **Stale `2026-12-05` Prototype Files in `:app` Source Tree:** 38 legacy files (`data/local/*`, `domain/*`, legacy `ui/*` and tests) remain mixed into `app/src/`, causing unresolved `ui.theme` references and duplicate `DhootaDatabase` / `DhootaModels` classes across packages.
4. **Missing Room Exported Schema Files:** `DhootaDatabase` declares `version = 4, exportSchema = true`, yet `app/schemas/com.example.persistence.DhootaDatabase/` contains only `2.json` (`3.json` and `4.json` are missing).
5. **Unwired Core M4 Routing & Budget Engines:** `DestinationAwareRoutingEngine.evaluateForwarding()` and `ControlledReplicationManager.reserveCopiesForHandoff()` are never invoked by `MeshRouter` or `DhootaStateRepository`, so live relay still performs unbudgeted 3-hop flooding without destination policy or `carrierEnabled` checks.
6. **Unwired Lifecycle, Anti-Spam & Feedback Paths:**
   - `ClockConfidenceEvaluator` quarantine is unreachable on incoming admission because `DhootaProtocolValidator` rejects future-skewed/expired messages first (`allowUncertainClockQuarantine = false`), and `MeshRouter` does not suppress expired/quarantined held alerts on `onPeerConnected()`.
   - `MeshRouter` sends `eventSeq = 0L` for `UPDATE` and `CANCEL` wire envelopes, conflicting with `ReplayProtectionEngine`.
   - `SosScreen` claims 10-second updates while `CarrierForegroundService` loops every 15 seconds.
   - `ResourceAndSpamGuard` rate/capacity/eviction guards (other than `checkWireAndAttestationBounds`) are not wired into `DhootaStateRepository`.
   - `ResponderFeedbackManager` only supports `"I'm going"` (`ASSISTANCE_ACCEPTED`) from the UI and lacks reconnect relay flushing in `onPeerConnected()`.
7. **Unprovisioned Healthcare Credentials & Exit Gateway (Architectural Blockers):** `hasVerifiedHealthcareCredential` is hardcoded `false` (no PHC CA / responder credential issuance exists in M4), and `UnprovisionedExitGatewayStub` performs zero live HTTP/SMS/112/108 transmissions (`EXIT_GATEWAY`, `AUTHORIZED_HEALTHCARE_RECIPIENT`, `HEALTHCARE_CLUSTER` are disabled in M4).
8. **Offline Clock Drift & Honest-Node Copy Budget:** `ClockConfidenceEvaluator` cannot detect monotonic elapsed time across device reboots (`rebootedSinceReceipt`) and relies on bounded `24h` skew heuristics; `ControlledReplicationManager` enforces copy budgets only on honest DHOOTA installations (a compromised device could clone raw bytes outside the app).
9. **Hardware Keystore & StrongBox Unverified:** `AndroidKeystoreDeviceKeyBackend` and `AndroidKeystoreAesGcmCipher` have not been tested on physical OEM Keymaster/KeyMint hardware.

---

## 11. Physical-Device Validation

**PHYSICAL VALIDATION: NOT PERFORMED (NOT TESTED)**

- Running `& "C:\Users\manju\AppData\Local\Android\Sdk\platform-tools\adb.exe" devices -l` returned `List of devices attached` with **zero** attached physical handsets or emulators.
- No multi-device Bluetooth/Wi-Fi Direct (`Strategy.P2P_CLUSTER`) discovery, connection verification tap flow, `PayloadTransferUpdate` live radio timing, multi-hop physical relay, airplane-mode SOS/UPDATE/CANCEL propagation, force-stop/reboot Room recovery, or hardware Android Keystore verification has been executed.
- The synthetic encounter traces defined in `DhootaM4RoutingExperimentsTest.kt` represent **simulated trace code only** (and are currently unexecuted due to compile/build blockers); they **must not** be cited as physical-device validation.

---

## 12. M4 Acceptance Checklist

| # | Requirement | Status | Evidence & Exact Basis |
|---|---|---|---|
| 1 | Clean `:app` debug build & Android Lint (0 errors) | **FAIL / BLOCKED** | `:app:testDebugUnitTest` and `:app:lintDebug` exited with code `1` (`platforms;android-36.1` missing/unaccepted); static inspection also found compile errors in `DhootaStateRepository.kt`, `EmergencyLifecycleManager.kt`, `NotificationAndFeedbackManager.kt`, `DhootaM4*.kt`, and stale `2026-12-05` files. |
| 2 | Destination-policy-aware routing & rejection of self-declared roles | **BLOCKED (Incomplete Wiring)** | `DestinationAwareRoutingEngine` and `DestinationPolicyCatalog` exist (`CODE INSPECTION`), but `evaluateForwarding()` is never wired into `MeshRouter` / `DhootaStateRepository`; `DhootaM4ControlledRelayAndLifecycleTest` `t01`–`t06` did not execute. |
| 3 | Bounded replication (`SPRAY_AND_WAIT_BINARY`/`SOURCE`), atomic reservations & post-ACK budget commit | **BLOCKED (Incomplete Wiring)** | `ControlledReplicationManager` + Room tables exist (`CODE INSPECTION`), but `reserveCopiesForHandoff()` is never called in live forwarding, and `DhootaStateRepository` lines 709/734 fail to compile (`asStableKey()`). `t07`–`t13` did not execute. |
| 4 | Verifiable PII-free relay path tracking (`RelayPathTracker`) | **BLOCKED** | `RelayPathTracker`, `relay_path_events`, and chained attestation verification exist and are partially wired in `DhootaStateRepository`, but `t14`–`t17` could not compile or execute. |
| 5 | Notification separation, durable deduplication & alert storm rate limits (`NotificationGatePolicy`) | **BLOCKED** | `NotificationGatePolicy` + `notification_suppression` exist and are wired in `AdmittedNew`, but `t18`–`t21` could not compile or execute. |
| 6 | Offline-aware TTL, expiry handling & clock-skew quarantine (`ClockConfidenceEvaluator`) | **BLOCKED (Incomplete Wiring)** | `ClockConfidenceEvaluator` exists (`CODE INSPECTION`), but `DhootaProtocolValidator` blocks skewed/expired inputs before quarantine (`allowUncertainClockQuarantine = false`), and `MeshRouter` does not gate expired held alerts on reconnect. `t22`–`t24` did not execute. |
| 7 | Ordered, coalesced GPS location updates (`LocationUpdateCoordinator`) | **FAIL / BLOCKED** | `LocationUpdateCoordinator` exists, but live `MeshRouter.sendOwnSosUpdate()` sends `eventSeq = 0L` on the wire (triggering `StaleSequenceRejected` on v2 receivers), and `SosScreen` claims 10 s vs service 15 s. `t30`–`t31` did not execute. |
| 8 | Origin-authenticated cancellation precedence & durable tombstone (`CancellationLifecycleCoordinator`) | **FAIL / BLOCKED** | `CancellationLifecycleCoordinator` **fails to compile** (8 nonexistent DAO/entity symbols), and `MeshRouter.cancelOwnSos()` emits `eventSeq = 0L` before `ReplayProtectionEngine`. `t25`–`t29` did not execute. |
| 9 | Durable signed responder feedback separated from `CUSTODY_ACK` (`ResponderFeedbackManager`) | **BLOCKED (Incomplete Wiring)** | `ResponderFeedbackManager` + `responder_feedback` + truthful `SosScreen` copy exist, but only `"I'm going"` (`ASSISTANCE_ACCEPTED`) is wired, pending feedback relay on reconnect is unwired, and `t32` did not execute. |
| 10 | Unprovisioned Exit Gateway fail-closed contract (`ExitGatewayTransport`) | **BLOCKED** | `UnprovisionedExitGatewayStub` exists (`CODE INSPECTION`) returning `DisabledInCurrentMilestone`; `t33` did not execute. |
| 11 | Anti-spam & resource bounds (`ResourceAndSpamGuard`) | **FAIL / BLOCKED** | `ResourceAndSpamGuard.enforceSafeStorageCap()` **fails to compile** (`messageDao.getAllMessages()` missing), rate/capacity guards are unwired in `DhootaStateRepository`, and `t34` did not execute. |
| 12 | Non-destructive Room v3 -> v4 migration & schema export (`DhootaDatabase`) | **FAIL / BLOCKED** | `MIGRATION_3_4` exists in `DhootaDatabase.kt`, but `app/schemas/.../3.json` & `4.json` are missing, and `t35` v3 DDL mismatches actual `DeviceIdentityEntity` / `TrustedPeerEntity` / `ReplayRecordEntity` / `SosSequenceEntity` schemas. `t35` did not execute. |
| 13 | Deterministic synthetic routing experiment harness (`DhootaM4RoutingExperimentsTest`) | **FAIL / BLOCKED** | 8-scenario simulation harness inspected (`CODE INSPECTION`), but fails compilation (`PeerTrustState.UNVERIFIED_PEER`) and did not execute. |
| 14 | M1–M3 regression verification (93 baseline tests) | **BLOCKED** | No M1, M2, M3, or UI tests could execute due to SDK 36.1 build failure and `:app` compile errors; inspection flagged `eventSeq = 0L` and `DhootaStateRepository` compile defects. |
| 15 | Physical multi-device Nearby & Keystore validation | **NOT TESTED** | `adb devices -l` showed `0` devices; no physical multi-phone testing was performed. |
