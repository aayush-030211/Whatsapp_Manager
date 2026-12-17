# Feature Specification: Post-Quantum Hybrid Cryptography & Security Architecture Upgrade

**Feature Branch**: `001-pqc-crypto-upgrade`

**Created**: 2026-12-08

**Status**: Draft

**Input**: User description: "Post-quantum hybrid cryptographic architecture, Envelope v2, StrongBox/TEE key hierarchy, encrypted DataStore, encrypted backups and device transfer, migration, and monochrome Crypto Status UI"

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Hardware-Backed Key Hierarchy & Envelope v2 At-Rest Protection (Priority: P1)

As a privacy-focused Synapse.WA user, I want all sensitive local databases, application preferences, local salts, and stored credentials protected by a hardware-backed key hierarchy with versioned authenticated envelopes so that extracted app files cannot be decrypted offline and keys can be rotated or shredded cleanly.

**Why this priority**: Local at-rest protection is the foundational layer for every stored record, preference, and credential in the app; without versioned envelopes, domain-separated keys, and crash-safe migration, higher-level features cannot guarantee confidentiality or key agility.

**Independent Test**: Can be fully tested by launching with an existing v1 database and preferences store, verifying automatic non-destructive migration to Envelope v2, rotating keys without data loss, and confirming that tampering with any envelope header or ciphertext fails decryption.

**Acceptance Scenarios**:

1. **Given** an existing installation with v1 wrapped database secrets and plaintext preference files, **When** the upgraded app initializes storage, **Then** all keys and preference stores migrate in a crash-safe, resumable two-phase process to Envelope v2 without losing user data or settings.
2. **Given** a device with hardware security support (StrongBox or TEE), **When** the master key-encryption key is created, **Then** the app stores it non-exportably in hardware (falling back cleanly to TEE or software when unavailable) and accurately reports the active protection tier.
3. **Given** any Envelope v2 encrypted record, **When** a single bit of its version, suite identifier, key identifier, nonce, ciphertext, or tag is altered, **Then** decryption fails closed and rejects the record without exposing plaintext.

---

### User Story 2 - Hybrid Post-Quantum Encrypted Backups, Device Transfer & Verification (Priority: P2)

As a user moving my Synapse.WA configuration and Style Twin data to a new device or creating an offline backup, I want to export and import encrypted, signed archives using either a passphrase or paired-device hybrid post-quantum keys and verify device fingerprints offline so that archived data resists both classical and future quantum decryption ("harvest now, decrypt later").

**Why this priority**: Offline backups and device-to-device archives leave the device's hardware keystore boundary and may persist for years, making them the exact target of harvest-now-decrypt-later attacks and tampering.

**Independent Test**: Can be fully tested offline between two simulated device identities by pairing via safety-number/QR payload, exporting an archive on Device A, verifying signature and decrypting on Device B, and confirming rejection of tampered, replayed, or downgraded archives.

**Acceptance Scenarios**:

1. **Given** two Synapse.WA installations pairing offline, **When** Device B exports its pairing bundle (hybrid public key + identity signature + visual dot-matrix/safety-number fingerprint) and Device A verifies the fingerprint and exports a `.synapsebak` archive, **Then** Device B can verify the manifest signature and decrypt the archive cleanly with forward secrecy.
2. **Given** a user choosing passphrase-protected backup export, **When** the user enters a passphrase and exports an archive, **Then** the archive derives its encryption key via memory-hard key derivation with parameters stored in the authenticated header, signs the manifest, and refuses import if the passphrase is wrong or the archive is downgraded to a weaker suite.
3. **Given** an imported on-device AI model file with an accompanying signature manifest, **When** the user imports the model offline, **Then** the app verifies both the cryptographic signature and file digest before activating the model.

---

### User Story 3 - Monochrome Crypto Status Dashboard, Key Rotation & Crypto-Shredding (Priority: P3)

As a Synapse.WA user, I want a dedicated monochrome Crypto Status screen where I can inspect the active cryptographic suite, hardware protection tier, key age, migration status, and device fingerprint, trigger key rotation or device pairing/export, and perform irreversible crypto-shredding when needed.

**Why this priority**: Security controls must be inspectable, transparent, and actionable by the user without leaking sensitive key material or breaking the monochrome Nothing OS visual language.

**Independent Test**: Can be fully tested through UI state and Compose UI tests verifying all status readouts, TalkBack labels, reduced-motion behavior, >= 48dp touch targets, and hold-to-confirm crypto-shredding wiping keys and encrypted data.

**Acceptance Scenarios**:

1. **Given** a user opens the Crypto Status screen, **When** the screen loads, **Then** it displays the active hybrid suite, hardware storage tier, key age and next rotation window, migration status, and a dot-matrix fingerprint representation using strictly monochrome tokens.
2. **Given** a user triggers key rotation, **When** rotation completes, **Then** new key versions wrap all store keys, old wrapping keys are retired cleanly, and existing encrypted data remains readable.
3. **Given** a user holds the destructive crypto-shred control for the full confirmation duration, **When** confirmation completes, **Then** all cryptographic keys, encrypted stores, caches, embeddings, audit rows, and temporary exports are irreversibly destroyed.

---

### Edge Cases

- What happens when the device lock screen is removed or biometric enrollment changes, invalidating authentication-bound keys? The app detects key invalidation cleanly, keeps unaffected background services operational, and guides the user through a safe re-onboarding/recovery path rather than crashing.
- What happens if the app process is killed mid-migration (after backup staging, during re-wrapping, or before legacy key cleanup)? A persistent migration journal enables deterministic resume or clean rollback on next startup without corrupting data.
- What happens when an import attempts to supply an unknown suite identifier, a legacy/weak algorithm, or an already-imported export envelope (replay)? The downgrade guard rejects the archive fail-closed and surfaces a clear error without overwriting local state.
- What happens when a device lacks StrongBox hardware or AGSL shader runtime support? Key management falls back cleanly from StrongBox to TEE (or software) and surfaces the exact active tier; UI falls back from AGSL shaders to native Compose Canvas while honoring reduced-motion settings.
- What happens when the user copies a fingerprint or views sensitive key screens? Screenshots are blocked on sensitive crypto/export screens (`FLAG_SECURE`), and keys/plaintexts never appear in logs, crash reports, or cloud backups.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: System MUST maintain a central algorithm registry and versioned binary envelope (Envelope v2) containing magic bytes, format version, suite identifier, key identifier, optional encapsulation ciphertext, nonce, ciphertext, and authentication tag, with version, suite, key identifier, and record context bound into authenticated associated data (AAD).
- **FR-002**: System MUST enforce strict downgrade protection that rejects unknown, deprecated, or weaker cryptographic suites for all new writes and archive imports.
- **FR-003**: System MUST manage a layered key hierarchy: a non-exportable hardware-backed master key-encryption key (preferring StrongBox, falling back to TEE or software, and reporting the active level), per-store random 256-bit data-encryption keys wrapped with AAD, an authentication-bound key for sensitive inspection/export, and memory-hard passphrase key derivation for user-passphrase backups.
- **FR-004**: System MUST implement hybrid post-quantum key encapsulation (`X25519 + ML-KEM-768`, with `ML-KEM-1024` archive option) using a standardized domain-separated combiner binding both shared secrets, both ciphertexts, and both public keys, plus hybrid digital signatures (`Ed25519 + ML-DSA-65`) for export manifests and imported model verification.
- **FR-005**: System MUST support offline device pairing and verification via visual dot-matrix fingerprint / safety-number comparison and QR-compatible pairing payloads, using ephemeral per-export keys for forward secrecy.
- **FR-006**: System MUST integrate Envelope v2 key wrapping and encryption across all sensitive local stores: Room/SQLCipher database key wrapping, preference DataStore values (including local hashing salts and wrapped credentials), Style Twin embeddings/samples, audit logs, caches, and offline exports.
- **FR-007**: System MUST execute a journaled, crash-safe, idempotent two-phase migration from legacy v1 key-wrapping and plaintext preference entries to Envelope v2, creating a pre-migration backup, verifying integrity via decrypt-and-compare, rolling back safely on failure, and removing any legacy/RSA entries or code upon completion.
- **FR-008**: System MUST support user-initiated key rotation (without data loss), safe recovery from OS key invalidation events, and complete irreversible crypto-shredding of all keys, encrypted stores, caches, embeddings, audit rows, and staged exports.
- **FR-009**: System MUST expose a monochrome Crypto Status user interface adhering strictly to the `#000000` / `#FFFFFF` / `#1A1A1A` / neutral-gray palette (`R == G == B`), displaying active suite, key storage tier, key age/rotation schedule, migration state, dot-matrix device fingerprint, key rotation, device verification, encrypted export/import, and hold-to-confirm crypto-shredding.
- **FR-010**: System MUST enforce automated build/lint rules that fail the build if banned cryptographic primitives (RSA, ECB, MD5, SHA-1, DES, non-cryptographic `java.util.Random` for secrets, or hard-coded keys) appear in application source code.
- **FR-011**: System MUST prevent leakage of plaintext, keys, or key/nonce pairs across logs, backups, lockscreen notifications, clipboard, temp files, and sensitive screen screenshots.
- **FR-012**: System MUST maintain zero `INTERNET` permission in the default `localOffline` build and state scope accurately in UI and documentation without overclaiming ("hybrid post-quantum: X25519 + ML-KEM-768, AES-256-GCM"; WhatsApp's own protocol is unchanged).

### Key Entities

- **CryptoSuite**: Registered cryptographic profile defining AEAD cipher, KDF, hybrid KEM/signature options, minimum security tier, and deprecation status.
- **CryptoEnvelope**: Self-describing versioned binary container (`v2`) holding suite metadata, key reference, optional KEM encapsulation payload, nonce, ciphertext, and authentication tag.
- **KeyMetadata & ProtectionLevel**: Versioned record tracking key ID, store scope, creation/rotation timestamps, hardware backing tier (StrongBox, TEE, Software), and auth-binding status.
- **MigrationJournal**: Persistent crash-safe state record tracking pre-migration backup path, phase (`IDLE`, `STAGED`, `REWRAPPED`, `VERIFIED`, `CLEANED`, `ROLLED_BACK`), and verification checksums.
- **PairingBundle & BackupManifest**: Signed offline device identity payload (hybrid public keys, safety-number fingerprint, timestamp) and signed archive manifest covering payload digests and replay protection nonces.

### Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 100% of NIST ACVP known-answer test vectors for ML-KEM and ML-DSA, plus round-trip and single-bit tamper tests across every Envelope v2 field, pass in automated test suites.
- **SC-002**: 100% of simulated downgrade, ciphertext-swap (context mismatch), truncation, and archive replay attempts fail closed with zero plaintext exposure or data corruption.
- **SC-003**: Migration from populated v1 stores succeeds with 100% row/preference fidelity and survives simulated process death at every migration phase via resume or clean rollback.
- **SC-004**: Static/CI primitive scan detects 0 occurrences of RSA, ECB, MD5, SHA-1, DES, hard-coded keys, or `java.util.Random` secret generation across production source sets.
- **SC-005**: Startup overhead added by Envelope v2 key unwrapping stays under 50ms p95, and local record encryption/decryption adds negligible latency to background sorting and Style Twin workflows.
- **SC-006**: Crypto Status UI achieves 100% monochrome palette compliance (`R == G == B`), >= 48dp touch targets on all interactive controls, and complete TalkBack semantic coverage.

## Assumptions

- Target Android OS range is API 33–36 (`minSdk = 33`, `targetSdk = 36`, Nothing OS); because OS-level Keystore ML-DSA arrives in API 37 (Android 17), hybrid PQC KEM and signature operations on API 33–36 run via vetted software cryptography (`bcprov-jdk18on`) anchored by hardware-backed StrongBox/TEE AES-256-GCM KEKs.
- Default `localOffline` flavor remains strictly offline (`INTERNET` removed); device-to-device transfers occur via offline `.synapsebak` files shared through Storage Access Framework (SAF) or Android share sheets paired with QR / safety-number verification.
- Existing codebase inspection confirmed zero RSA implementations currently exist in production code (AES-256-GCM Keystore wrapping + SQLCipher + SHA-256 are already present); migration and CI enforcement still cover legacy v1 un-versioned wrapped blobs, plaintext DataStore preferences, and defensive cleanup/ban of any RSA usage.
- Synapse.WA does not modify WhatsApp's own end-to-end encryption; cryptographic guarantees apply solely to data stored, derived, exported, imported, or transferred by Synapse.WA.
