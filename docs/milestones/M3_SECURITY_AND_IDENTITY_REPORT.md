# DHOOTA — Milestone 3 Security & Identity Report

**Milestone:** M3 of 6 — Device Identity, Peer Authentication, Message Security, and Replay Protection  
**Project:** DHOOTA (`applicationId = "com.aistudio.dhoota.kxrvqm"`, `namespace = "com.example"`, single `app` module)  
**Target / Min SDK:** `minSdk = 26` (Android 8.0), `compileSdk = 36`, `targetSdk = 36`  
**Transport:** Google Nearby Connections `19.5.1` (`Strategy.P2P_CLUSTER`, `DHOOTA_SERVICE_ID = "org.dhoota.sos"`)  
**Persistence:** AndroidX Room `2.7.0` + KSP `2.3.14` (Schema `v3`, non-destructive `MIGRATION_1_2` + `MIGRATION_2_3`)  
**PHYSICAL SECURITY VALIDATION: NOT PERFORMED** (No physical Android handsets or real Nearby radio / hardware Keystore / StrongBox environment is available in this container.)

---

## 1. M1 & M2 Baseline Verification Summary

Before implementing M3, the live workspace and `docs/milestones/M2_PERSISTENT_STORAGE_AND_CUSTODY_REPORT.md` were directly inspected and verified:
- **M1 Transport Reliability (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`):** `TransportDeliveryTracker.kt`, `MeshRouter.kt`, and `CarrierForegroundService.kt` track explicit transfer states, handle `PayloadTransferUpdate`, convert missing endpoint / send failure / disconnect to `RETRY_ELIGIBLE`, enforce bounded retry, and retry on reconnect. All 11/11 M1 tests pass.
- **M2 Persistent Storage & Custody (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`):** Room v2 (`messages`, `outbox_entries`, `inbox_entries`, `custody_acks`, `transfer_attempts`, `routing_state`), `AndroidKeystoreAesGcmCipher` (AES-256-GCM with fresh 12-byte random IV), transactional incoming admission (`withTransaction`) emitting `CUSTODY_ACK` only after commit, process-death recovery, cancellation tombstones, non-destructive `MIGRATION_1_2`, and backup exclusions (`android:allowBackup="false"`, `backup_rules.xml`, `data_extraction_rules.xml`) were confirmed in source. All 24/24 M2 tests pass after Room v3 upgrade (verifying the full `v1 -> v2 -> v3` migration path).
- **Pre-M3 Gaps Addressed in M3:** `CarrierForegroundService.onConnectionInitiated()` previously auto-accepted every endpoint on `org.dhoota.sos`, advertised `userName|nodeId` in discovery, lacked asymmetric device identity keys, lacked origin and `CUSTODY_ACK` signatures, lacked hybrid E2EE payload confidentiality, and lacked persistent Room-backed replay/sequence protection. All have been resolved in M3.

---

## 2. Threat Model

### Mitigated Threats (M3 Scope)
| # | Threat | Mitigation Implemented | Evidence |
|---|--------|------------------------|----------|
| 1 | Forged SOS / UPDATE / CANCEL messages | ECDSA P-256 (`SHA256withECDSA`) origin signature over deterministic length-prefixed canonical bytes (`CanonicalEnvelopeEncoder`) + cryptographic `nodeId` binding (`deriveNodeId`) | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test11`–`test14`, `test31`) |
| 2 | Tampering by relay carrier (body, coords, sender, timestamp) | `payloadDigest` (SHA-256) + immutable origin-signed canonical envelope; mutable fields (`hops`, optional `relayAttestation`) excluded so legitimate relays keep origin signature valid while body tampering fails verification | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test12`, `test13`, `test15`) |
| 3 | Forged or misattributed `CUSTODY_ACK` | ECDSA P-256 signed `CUSTODY_ACK` binding `ackMessageKey`, `sosId`, `originalSenderId`, `ackReceiverFingerprint`, original `payloadDigest`, `sentMs`, `ackType`; verified against target device & pinned key | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test16`–`test18`) |
| 4 | Unauthorized carrier reading confidential emergency payload | Hybrid E2EE: fresh 256-bit random AES CEK + fresh 12-byte IV + AES-256-GCM (canonical header AAD) + per-recipient RSA-2048-OAEP CEK wrapping; outer envelope carries zero victim PII/GPS/medical fields | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test19`–`test24`) |
| 5 | Silent plaintext downgrade when recipient key missing or decryption fails | Strictly fail-closed: `MissingRecipientKey` / `FailedClosed` / `AuthenticationFailed` never fall back to plaintext | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test22`–`test24`) |
| 6 | Auto-trust / rogue nearby device connection | Unknown endpoints are NEVER auto-accepted in `CarrierForegroundService.onConnectionInitiated()`; Nearby `authenticationDigits` displayed for explicit user confirmation before accepting | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test06`, `test07`) |
| 7 | Impersonation on reconnect (key substitution) | Signed `IDENTITY_HANDSHAKE` + strict key-continuity check against pinned `signingKeyFingerprint` and `encryptionKeyFingerprint` in Room `trusted_peers` | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test08`, `test09`) |
| 8 | Continued access by revoked peer | Persistent `REVOKED_PEER` state rejects reconnections and incoming messages and disconnects active endpoints | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test10`) |
| 9 | Replay attacks (including across app restart / process death) | Persistent Room `replay_records` + `sos_sequence_state` tables enforce unique `messageId`, monotonic per-SOS `eventSeq`, expiry, clock skew (`<= 5 min`), and idempotent `CUSTODY_ACK` | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test25`–`test30`) |
| 10 | Resurrection of cancelled SOS or cross-origin forged `CANCEL` | `sos_sequence_state` pins `originNodeId` and `cancelled` tombstone; rejects cross-origin `UPDATE`/`CANCEL` and blocks post-cancel resurrection even at higher `eventSeq` | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test31`) |
| 11 | Malformed, oversized, or out-of-range wire payloads | Fail-closed `DhootaProtocolValidator` enforces `<= 16,384` byte cap before JSON parsing, version/type/ID/name bounds, coordinate bounds (`[-90,90]`, `[-180,180]`, paired), `hops in 0..3`, and signature validity prior to `MeshRouter` | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test32`–`test35`) |
| 12 | Connection initiation flooding & PII leakage in discovery/logs | Sliding-window `ConnectionRateLimiter`; privacy-safe Nearby advertising `"DHOOTA|<nodeId>"` (zero user/victim PII); PII-safe `TransportDiagnosticEvent` logging | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` (`test36`) |

### Explicit Non-Goals (Out of Scope for M3)
1. **Compromised / rooted OS or physical extraction of unlocked device UI.**
2. **RF jamming, physical Bluetooth/Wi-Fi denial-of-service, or MAC/BLE metadata traffic analysis.**
3. **Healthcare credential / responder verification (Doctor, Nurse, ASHA, PHC CA, hospital PKI).** Device trust NEVER asserts healthcare qualification.
4. **Online account registration, Firebase Auth, cloud key escrow, or centralized revocation servers.**
5. **Post-quantum cryptography or forward-secret interactive Double Ratchet sessions** (unsuitable for store-and-forward asynchronous DTN emergency hops).
6. **Physical multi-device RF/hardware Keystore testing** (`PHYSICAL SECURITY VALIDATION: NOT PERFORMED`).

---

## 3. Device Identity Architecture (`DeviceIdentityManager.kt`)

- **Signing Identity:** ECDSA P-256 (`secp256r1`), `SHA256withECDSA`, Android Keystore alias `dhoota_m3_sign_ec_p256_v1`. (`VERIFIED IN SOURCE`)
- **Encryption Identity:** Separate RSA-2048 (`RSA/ECB/OAEPWithSHA-256AndMGF1Padding`), Android Keystore alias `dhoota_m3_enc_rsa2048_v1`. (`VERIFIED IN SOURCE`)
- **Opaque Node ID & Fingerprints:** `signingKeyFingerprint = SHA-256(X.509 signingPubKey)`, `encryptionKeyFingerprint = SHA-256(X.509 encPubKey)`, `nodeId = first 16 hex chars of SHA-256("dhoota-node-v2:" || X.509 signingPubKey)`. Contains zero PII and is cryptographically verifiable via `validateNodeIdMatchesPublicKey`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Room Persistence (`device_identity`):** Stores ONLY public keys (X.509 Base64), SHA-256 fingerprints, derived `nodeId`, `createdAtMs`, and `keyStatus`. Private keys NEVER enter Room, DataStore, or logs. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Fail-Closed Key Invalidation & Replacement Detection:** On restart, `initializeIdentity()` verifies Keystore entry presence, signing probe, and exact fingerprint match against Room. Missing/invalidated keys transition to `KEY_INVALIDATED` (`IdentityLoadResult.KeyInvalidated`); replaced keys transition to `KEY_REPLACED_MISMATCH` (`IdentityLoadResult.KeyReplacedMismatch`). Neither silently regenerates keys to impersonate the previous device; both surface an explicit `identityError` banner on `CarrierHomeScreen`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Hardware Backing Honesty:** `isHardwareBacked` inspects `KeyInfo.securityLevel` (API 31+) / `KeyInfo.isInsideSecureHardware` (API 26–30) at runtime on real Android devices and reports `false` on `JvmDeviceKeyBackend`. Hardware backing on physical devices is `UNVERIFIED` (not tested on physical hardware).

---

## 4. Cryptographic Algorithm & API 26–36 Compatibility Table

| Function | Algorithm / Spec | Min Android API | JVM Test Parity | Status |
|----------|------------------|-----------------|-----------------|--------|
| Origin, Handshake, Relay & `CUSTODY_ACK` Signing | ECDSA P-256 (`secp256r1`) + `SHA256withECDSA` | API 23 (`minSdk = 26`) | Identical JCA (`JvmDeviceKeyBackend`) | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` |
| End-to-End Payload Confidentiality | AES-256-GCM (`AES/GCM/NoPadding`, 128-bit tag, fresh 256-bit CEK, fresh 12-byte random IV, canonical header AAD) | API 23 (`minSdk = 26`) | Identical JCA (`DhootaPayloadEncryptor`) | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` |
| Per-Recipient CEK Key Wrapping | RSA-2048 `RSA/ECB/OAEPWithSHA-256AndMGF1Padding` (`OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)`) | API 23 (`minSdk = 26`) — chosen over Keystore ECDH (`PURPOSE_AGREE_KEY` requires API 31+) and MGF1-SHA256 (`setMgf1Digests` requires API 35+) for universal API 26–36 Keymaster/KeyMint + SunJCE compatibility | Identical JCA (`DeviceIdentityCrypto`) | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` |
| Fingerprints & Payload Digests | SHA-256 (`MessageDigest.getInstance("SHA-256")`) | API 1 (`minSdk = 26`) | Identical JCA | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` |
| Local At-Rest Room Encryption (M2) | AES-256-GCM (`AndroidKeystoreAesGcmCipher`) | API 23 (`minSdk = 26`) | Identical JCA (`JvmAesGcmCipher`) | `VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` |
| Deprecated / Weak Primitives (MD5, SHA-1 signatures, ECB, static IV, hardcoded keys) | **NONE USED** | N/A | Verified absent | `VERIFIED IN SOURCE` |

---

## 5. Peer Authentication, Trust States & Role Separation (`PeerTrustManager.kt`)

- **Explicit Trust States (`PeerTrustState`):** `UNKNOWN_PEER`, `PENDING_VERIFICATION`, `TRUSTED_PEER`, `REJECTED_PEER`, `REVOKED_PEER` persisted in Room table `trusted_peers`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **First-Contact Flow:** `CarrierForegroundService.onConnectionInitiated()` extracts `connectionInfo.authenticationDigits` (fallback `authenticationToken`), calls `DhootaStateRepository.evaluateConnectionInitiated(...)`, and holds `UNKNOWN_PEER` connections in `PENDING_VERIFICATION` without calling `acceptConnection()`. `CarrierHomeScreen` renders a verification card displaying the code and **Confirm match** / **Reject** controls. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST` for state machine; UI tap on real Nearby link `NOT TESTED` on physical device)
- **Post-Connect Key Proof & Continuity:** Upon `onConnectionResult(STATUS_OK)`, both devices exchange a signed `IDENTITY_HANDSHAKE` carrying their ECDSA signing and RSA-2048 encryption public keys. `verifyAndPinPeerIdentity()` validates `deriveNodeId(signingPubKey) == claimedNodeId`, pins keys on first contact after user confirmation, and enforces exact fingerprint continuity on reconnect (rejecting key substitution). (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Explicit Separation of Security Concepts (Section K):**
  1. Connected Nearby endpoint (`ConnectedPeer.authenticated == false`) ≠ authenticated device.
  2. Authenticated device (`IDENTITY_HANDSHAKE` verified) ≠ trusted peer (`TRUSTED_PEER`).
  3. Trusted peer (`TRUSTED_PEER`) ≠ authorized E2EE recipient (`isAuthorizedRecipient == false` by default; must be granted explicitly via `setAuthorizedRecipient`).
  4. None of these states ever confers or implies healthcare responder credentials (Doctor/Nurse/ASHA). The UI verification prompt explicitly states: *"This verifies the device link only — not healthcare credentials."* (`VERIFIED IN SOURCE`)
- **Flood Protection:** `ConnectionRateLimiter` enforces sliding-window per-source (`maxPerSourceInWindow = 3`) and global (`maxGlobalInWindow = 12`) caps over 30 seconds. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)

---

## 6. Canonical Envelope Signing, Relay Metadata & Signed `CUSTODY_ACK` (`MessageSecurityEngine.kt`)

- **Deterministic Canonical Encoding (`CanonicalEnvelopeEncoder`):** Length-prefixed binary encoding (`DataOutputStream` + explicit domain tags `DHOOTA_ORIGIN_V2`, `DHOOTA_CUSTODY_ACK_V2`, `DHOOTA_RELAY_V2`, `DHOOTA_E2EE_AAD_V2`). Signatures never depend on JSON key order or whitespace. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Immutable vs. Mutable Split:** Origin signature covers protocol version (`v = 2`), `messageId`, `sosId`, `senderId`, `type`, `sentMs`, `eventSeq`, `expiresAtMs`, `payloadDigest`, `destinationPolicy`, and emergency/encrypted payload fields. `hops` and `relayAttestation` are excluded so carriers increment `hops` and attach optional signed per-hop `relayAttestation` without invalidating `originSignature`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Signed `CUSTODY_ACK`:** `createSignedCustodyAck()` and `verifyCustodyAckSignature()` bind `ackMessageKey`, `sosId`, `originalSenderId`, acknowledging device `senderId`, `ackReceiverFingerprint`, original `payloadDigest`, `sentMs`, `expiresAtMs`, and `ackType = "DURABLE_CUSTODY"`. Rejects forged ACKs from unexpected devices and ACKs referencing a different message. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)

---

## 7. End-to-End Payload Confidentiality (`DhootaPayloadEncryptor`)

- **Hybrid Envelope Construction:** Fresh 256-bit AES CEK + fresh 12-byte random IV + AES-256-GCM (128-bit tag) with canonical header bound as AAD + per-recipient RSA-2048-OAEP CEK wrapping (`wrappedKeys`). Raw CEK buffers are zeroed in `finally`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Carrier vs. Authorized Recipient Visibility:** Ordinary carriers see empty/redacted outer fields (`name = ""`, `lat = null`, `lon = null`; UI label `"Protected SOS (Encrypted)"`), cannot unwrap the CEK (`NotAuthorizedRecipient`), yet still verify `originSignature`, store durably in Room, issue a signed `CUSTODY_ACK`, and forward the intact encrypted envelope to the next hop where the authorized recipient decrypts it. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Fail-Closed Behaviour:** Missing or invalid recipient public key returns `MissingRecipientKey` / `FailedClosed` without producing plaintext. Tampered ciphertext, auth tag, or AAD-bound header fails closed with `AuthenticationFailed`. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Recipient Key Provisioning Boundary:** Recipient public keys are pinned locally through explicit out-of-band Nearby peer verification + explicit recipient authorization (`setAuthorizedRecipient`). No PHC CA, hospital server, hardcoded demo key, or universal shared secret exists. (`VERIFIED IN SOURCE`)

---

## 8. Persistent Replay Protection & Event Ordering (`ReplayProtectionEngine`)

- **Room Tables (`MIGRATION_2_3`):** `replay_records` (PK `message_id`, indexed on `sos_id` and `expires_at_ms`) and `sos_sequence_state` (PK `sos_id`, tracking `origin_node_id`, `latest_accepted_seq`, `latest_event_timestamp_ms`, `cancelled`). (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)
- **Enforced Rules:**
  - Duplicate `messageId` rejected across process restart (`DuplicateMessageRejected`).
  - Duplicate `CUSTODY_ACK` handled idempotently (`DuplicateCustodyAckIdempotent`).
  - Expired messages (`nowMs >= expiresAtMs`) and excessively future timestamps (`sentMs > nowMs + 5 min`) rejected.
  - Older/equal `eventSeq` `UPDATE` rejected (`StaleSequenceRejected`).
  - Cross-origin `UPDATE`/`CANCEL` targeting another device's `sosId` rejected (`CrossOriginMutationRejected`).
  - Cancelled `sosId` tombstoned in `sos_sequence_state`; subsequent resurrection rejected (`CancelledSosResurrectionRejected`). (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)

---

## 9. Protocol Hardening & Privacy-Safe Discovery/Logging

- **`DhootaProtocolValidator` (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`):** Runs BEFORE any Room write or `MeshRouter` mutation. Enforces `MAX_WIRE_MESSAGE_BYTES = 16_384`, protocol version (`1` legacy-only when `requireSignedV2 = false`, `2` signed M3; all others rejected), identifier/name length limits, paired finite coordinates (`lat in [-90, 90]`, `lon in [-180, 180]`), non-negative accuracy, `hops in 0..3`, `eventSeq >= 0`, clock-skew/expiry bounds, E2EE envelope completeness, and cryptographic signature validity.
- **Privacy-Safe Discovery (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`):** `CarrierForegroundService` advertises `DhootaProtocol.formatPrivacySafeAdvertisedName(localNodeId)` = `"DHOOTA|<nodeId>"` — omitting user display name, victim name, phone number, GPS, and medical notes.
- **PII-Safe Logging (`VERIFIED IN SOURCE`):** Security diagnostic events log only event code, `sosId`, `nodeId`, `endpointId`, `messageType`, and failure code; never victim names, coordinates, medical details, keys, or plaintext payloads.

---

## 10. Database Schema & Non-Destructive Migrations

- **Room Version:** `3` (`exportSchema = true`).
- **Exported Schema Files:**
  - `app/schemas/com.example.persistence.DhootaDatabase/2.json` (`VERIFIED IN SOURCE`)
  - `app/schemas/com.example.persistence.DhootaDatabase/3.json` (`VERIFIED IN SOURCE`)
- **Migrations:** `MIGRATION_1_2` + `MIGRATION_2_3` registered via `ALL_MIGRATIONS`; `fallbackToDestructiveMigration()` is NOT used anywhere. Both `v1 -> v2 -> v3` (in `DhootaM2PersistenceAndCustodyTest.test20`) and `v2 -> v3` (in `DhootaM3SecurityAndIdentityTest.test36`) preserve existing encrypted M2 rows and initialize M3 tables cleanly. (`VERIFIED IN SOURCE`, `VERIFIED BY UNIT TEST`)

---

## 11. Complete List of Files Added & Modified in M3

**Added:**
- `app/src/main/java/com/example/persistence/DhootaSecurityEntities.kt`
- `app/src/main/java/com/example/security/DeviceIdentityManager.kt`
- `app/src/main/java/com/example/security/PeerTrustManager.kt`
- `app/src/main/java/com/example/security/MessageSecurityEngine.kt`
- `app/src/test/java/com/example/DhootaM3SecurityAndIdentityTest.kt`
- `app/schemas/com.example.persistence.DhootaDatabase/3.json`
- `docs/milestones/M3_SECURITY_AND_IDENTITY_REPORT.md`

**Modified:**
- `app/src/main/java/com/example/persistence/DhootaDatabase.kt` (v3 entities, DAOs, non-destructive `MIGRATION_2_3`)
- `app/src/main/java/com/example/core/DhootaProtocol.kt` (v2 security fields, `IDENTITY_HANDSHAKE`, 16 KiB wire cap, `formatPrivacySafeAdvertisedName`)
- `app/src/main/java/com/example/core/DhootaModels.kt` (M3 verification, fingerprint, identity error, and `wireEnvelope` fields)
- `app/src/main/java/com/example/core/MeshRouter.kt` (`IDENTITY_HANDSHAKE` handling, immutable `wireEnvelope` & `eventSeq` preservation)
- `app/src/main/java/com/example/core/DhootaStateRepository.kt` (M3 identity/trust/replay initialization, fail-closed incoming security gate, outgoing signing/relay attestation)
- `app/src/main/java/com/example/service/CarrierForegroundService.kt` (privacy-safe `"DHOOTA|<nodeId>"` advertising, explicit peer verification in `onConnectionInitiated`, post-connect `IDENTITY_HANDSHAKE`, 16 KiB payload bound)
- `app/src/main/java/com/example/ui/screens/CarrierHomeScreen.kt` (minimal `identityError` notice & explicit Nearby peer verification card)
- `app/src/main/java/com/example/MainActivity.kt` (wired confirm/reject peer verification callbacks)

---

## 12. Build, Unit Test & Lint Verification Evidence

| Check | Command / Tool | Exact Observed Result | Status |
|-------|----------------|-----------------------|--------|
| Debug APK Compilation | `compile_applet` | `Build succeeded - the applet is compiled` | `VERIFIED IN SOURCE` |
| Full Unit & Robolectric Suite | `gradle :app:testDebugUnitTest --rerun-tasks` | **93 / 93 PASSED** (`0` failed, `0` errors, `0` skipped): `DhootaCoreUnitTest` (15), `DhootaM1TransportReliabilityTest` (11), `DhootaM2PersistenceAndCustodyTest` (24), `DhootaM3SecurityAndIdentityTest` (36), `DhootaUiTest` (5), `ExampleRobolectricTest` (1), `ExampleUnitTest` (1) | `VERIFIED BY UNIT TEST` |
| Android Lint | `lint_applet` (`:app:lint`) | `BUILD SUCCESSFUL` — 0 lint errors | `VERIFIED IN SOURCE` |
| Physical Device / Hardware Keystore / Real Nearby Radio Validation | N/A (cloud container; no ADB/emulator/physical handsets) | **PHYSICAL SECURITY VALIDATION: NOT PERFORMED** | `NOT TESTED` / `UNVERIFIED` |

---

## 13. Known Residual Risks & Limitations (Honest Assessment)

1. **No Physical Hardware Keystore / StrongBox Verification (`UNVERIFIED`):** `AndroidKeystoreDeviceKeyBackend` compiles and follows Android Keystore API 26–36 specs, while automated tests ran against `JvmDeviceKeyBackend` with identical JCA ECDSA P-256 + RSA-2048-OAEP-SHA256 algorithms. Real OEM Keymaster 3.x–4.x/KeyMint behaviour must be validated on physical Android 8–15 devices before field deployment.
2. **Offline Clock Skew (`PARTIALLY VERIFIED`):** Devices offline for weeks without NTP/cellular sync may drift beyond `MAX_FUTURE_CLOCK_SKEW_MS` (5 minutes), causing legitimate messages from a fast-clock device to be rejected until clocks align.
3. **Out-of-Band Key Verification UX:** First-contact Nearby `authenticationDigits` verification prevents silent MITM on first encounter but relies on the two users physically comparing the 4-digit code; no physical multi-device UX walkthrough was performed (`NOT TESTED`).
4. **Recipient Authorization Management UI:** `PeerTrustManager.setAuthorizedRecipient()` and `revokeTrustedPeer()` are implemented and unit-tested in the data/repository layer, while full peer-management screens (listing/revoking peers and choosing authorized recipients) remain intentionally minimal in M3 to avoid scope-creeping UI redesign.
5. **M4–M6 Scope Not Started:** Routing enhancements, healthcare responder authority/PKI, gateways, and UI redesign were intentionally NOT implemented in M3.
