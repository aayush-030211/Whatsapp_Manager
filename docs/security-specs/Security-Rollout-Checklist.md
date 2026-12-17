---
description: "Dependency-ordered task list for Post-Quantum Hybrid Cryptography & Security Architecture Upgrade"
---

# Security Rollout Checklist: Post-Quantum Hybrid Cryptography & Security Architecture Upgrade

**Input**: Design documents from `docs/security-specs/` ([Feature-Requirements.md](Feature-Requirements.md), [Implementation-Plan.md](Implementation-Plan.md), [Technology-Choices.md](Technology-Choices.md), [Data-And-Format-Model.md](Data-And-Format-Model.md), [Encryption-Contracts.md](Encryption-Contracts.md), [Testing-And-Verification-Guide.md](Testing-And-Verification-Guide.md)) and [Security-And-Encryption.md](../Security-And-Encryption.md)

**Organization**: Tasks are organized by setup, foundational crypto core, user stories (US1 P1, US2 P2, US3 P3), and polish/audit optimization.

## Phase 1: Setup & Inventory

- [x] T001 Produce `docs/Security-Audit-Inventory.md` from actual codebase scan confirming every crypto/hash/PRNG/keystore site against `docs/Security-And-Encryption.md` in `docs/Security-Audit-Inventory.md`
- [ ] T002 Pin `org.bouncycastle:bcprov-jdk18on:1.87` in `gradle/libs.versions.toml` and wire into `app/build.gradle.kts` alongside Gradle dependency checksum verification (`gradle/verification-metadata.xml`) and R8 keep rules in `app/proguard-rules.pro` *(partial: BC 1.87 pinned & R8 rules added; `gradle/verification-metadata.xml` not generated)*
- [x] T003 [P] Add `:app:forbiddenCryptoCheck` Gradle task and unit guard banning RSA, ECB, MD5, SHA-1, DES, `java.util.Random` for secrets, and hard-coded keys in `app/build.gradle.kts` and `app/src/test/java/com/synapse/wa/crypto/ForbiddenCryptoPrimitiveTest.kt`
- [x] T004 [P] Update backup exclusion rules (`backup_rules.xml` and `data_extraction_rules.xml`) to exclude `filesDir/crypto/` and `crypto_mig_bak` in `app/src/main/res/xml/backup_rules.xml` and `app/src/main/res/xml/data_extraction_rules.xml`

---

## Phase 2: Foundational Crypto Core (Blocking Prerequisites)

**Purpose**: Core agile envelope, AEAD, KDF, and downgrade enforcement required before any user story.

- [x] T005 Implement `CryptoSuite`, `CryptoError`, `CryptoResult`, `ProtectionLevel`, `CryptoStatusSnapshot`, `KeyMetadata` (`data-model.md` `KeyMetadata.storeScope`, `KeyMetadata.keyId`, `KeyMetadata.keyVersion`, `KeyMetadata.kekAlias`, `KeyMetadata.protectionLevel`, `KeyMetadata.createdAtMs`, `KeyMetadata.rotatedAtMs`, `KeyMetadata.nextRotationAtMs`, `KeyMetadata.state`), and `MigrationJournal` (`data-model.md` `MigrationJournal.journalId`, `MigrationJournal.phase`, `MigrationJournal.backupManifestSha256`) in `app/src/main/java/com/synapse/wa/crypto/CryptoModels.kt`
- [x] T006 Implement `DownGuard` enforcing minimum security tiers and rejecting `LEGACY_V1_UNVERSIONED` or unknown suites on writes and imports in `app/src/main/java/com/synapse/wa/crypto/DownGuard.kt`
- [x] T007 Implement `EnvelopeCodec` (`SYNV`, `version = 2`, `suiteId`, `flags`, `keyId`, `kemPayload`, `kdfParams`, `nonce`, `ciphertextAndTag` per `data-model.md` `CryptoEnvelope.magic`, `CryptoEnvelope.version`, `CryptoEnvelope.suiteId`, `CryptoEnvelope.flags`, `CryptoEnvelope.keyId`, `CryptoEnvelope.kemPayload`, `CryptoEnvelope.kdfParams`, `CryptoEnvelope.nonce`, `CryptoEnvelope.ciphertextAndTag`) with AAD header+context framing in `app/src/main/java/com/synapse/wa/crypto/EnvelopeCodec.kt`
- [x] T008 [P] Implement `KdfService` (HKDF-SHA-256, HKDF-SHA-512, and Argon2id `m=65536 KiB, t=3, p=1` with parameter serialization) via isolated `BouncyCastleProvider` in `app/src/main/java/com/synapse/wa/crypto/KdfService.kt`
- [x] T009 Implement `AeadService` supporting `LOCAL_AES256GCM_HKDF` (per-record HKDF-derived 256-bit subkey + 12B `SecureRandom` IV) and `LOCAL_XCHACHA20_POLY1305` (24B `SecureRandom` nonce) with `ByteArray.fill(0)` zeroization in `app/src/main/java/com/synapse/wa/crypto/AeadService.kt`
- [x] T010 Write Envelope v2 round-trip, single-bit tamper across every field, context-swap AAD rejection, and `DownGuard` rejection tests in `app/src/test/java/com/synapse/wa/crypto/EnvelopeAndAeadTest.kt`

---

## Phase 3: User Story 1 — Hardware Key Hierarchy, Store Integration & Crash-Safe Migration (Priority: P1) 🎯 MVP

**Goal**: Hardware-backed StrongBox/TEE KEKs, per-store DEKs, biometric-bound key, encrypted DataStore & DB key wrapping, and crash-safe two-phase v1->v2 migration.

**Independent Test**: Populate v1 DB/prefs, run `CryptoMigrationCoordinator`, verify zero data loss across kill-at-phase simulations, rotate keys, and verify key invalidation recovery.

- [x] T011 [US1] Implement `KeyManager` with StrongBox-first (`StrongBoxUnavailableException` TEE fallback + `KeyInfo.securityLevel` reporting), `KEK_BIOMETRIC` (`setUserAuthenticationRequired(true)` + `CryptoObject`), per-store DEKs (`DB`, `PREFS`, `IDENTITY`, `CLOUD_BYO`, `EXPORT_CACHE`), live rotation, invalidation recovery, and crypto-shredding in `app/src/main/java/com/synapse/wa/crypto/KeyManager.kt`
- [x] T012 [US1] Update `SynapseDatabase` (`version = 2 -> 3`, `exportSchema = true`) and `StyleTwinMigrations` / `CryptoMigrations` (`MIGRATION_2_3`) adding `crypto_audit_events` (`data-model.md` `CryptoAuditEvent.timestampMs`, `CryptoAuditEvent.eventType`, `CryptoAuditEvent.protectionLevel`), `crypto_trusted_peers` (`data-model.md` `DeviceIdentity.deviceKeyId`, `DeviceIdentity.safetyNumber60`), and `crypto_imported_archives` in `app/src/main/java/com/synapse/wa/data/db/SynapseDatabase.kt` and `app/src/main/java/com/synapse/wa/crypto/CryptoDbEntities.kt`
- [x] T013 [US1] Wire `SynapseCryptoFacade` and Hilt `CryptoModule` into `DatabaseCipherMigrator`, `KeystoreMasterKeyManager`, `BiometricGateController`, `SynapsePreferencesDataStore` (`local_hash_salt` + prefs sealed via `DEK_PREFS`), `StyleTwinPreferences`, `ConsentRepository` (crypto-shred & live rekey), and `FlavorCloudStyleProvider` in `app/src/main/java/com/synapse/wa/crypto/SynapseCryptoFacade.kt` and `app/src/main/java/com/synapse/wa/core/di/AppModules.kt`
- [x] T014 [US1] Implement journaled, resumable, idempotent two-phase `CryptoMigrationCoordinator` (`IDLE -> BACKUP_CREATED -> REWRAPPED_V2 -> VERIFIED -> LEGACY_CLEANED -> COMPLETED` + `ROLLED_BACK`) including decrypt-and-compare verification and legacy v1/RSA alias cleanup in `app/src/main/java/com/synapse/wa/crypto/CryptoMigrationCoordinator.kt`
- [x] T015 [P] [US1] Add Room `MigrationTestHelper` (`v2 -> v3`), key rotation, key-invalidation recovery, and crash-at-each-phase migration tests in `app/src/test/java/com/synapse/wa/crypto/KeyManagerAndMigrationTest.kt`

---

## Phase 4: User Story 2 — Hybrid PQC KEM/Signatures, Offline `.synapsebak` & Model Verification (Priority: P2)

**Goal**: Standardized X25519 + ML-KEM-768/1024 and Ed25519 + ML-DSA-65 for offline encrypted exports/imports, device pairing with safety numbers, replay protection, and model `.sig` verification.

**Independent Test**: Pass NIST ACVP KAT vectors, pair two offline device identities via `.synapsepair`/safety number, export & import `.synapsebak`, and reject tampered/replayed/downgraded archives.

- [x] T016 [US2] Implement `HybridKem` (`X25519 + ML-KEM-768` X-Wing combiner + `X25519 + ML-KEM-1024` option binding both shared secrets, both ciphertexts, and both public keys) in `app/src/main/java/com/synapse/wa/crypto/HybridKem.kt`
- [x] T017 [US2] Implement `HybridSigner` (`Ed25519 + ML-DSA-65` dual-AND signature verification) and 60-digit Safety Number + 8x8 dot-matrix fingerprint derivation in `app/src/main/java/com/synapse/wa/crypto/HybridSigner.kt`
- [x] T018 [US2] Implement `ArchiveManager` for encrypted & signed `.synapsebak` archives (Passphrase Argon2id & Paired-Device Hybrid KEM modes, `BackupManifest` per `data-model.md` `BackupManifest.archiveId`, `BackupManifest.payloadSha256`, replay detection via `crypto_imported_archives`) and `.synapsepair` device pairing bundles in `app/src/main/java/com/synapse/wa/crypto/ArchiveManager.kt`
- [x] T019 [US2] Extend `ModelManager` to verify optional detached `Ed25519 + ML-DSA-65` `.sig` manifests alongside `SHA-256` for offline `.litertlm` / `.tflite` imports in `app/src/main/java/com/synapse/wa/styletwin/domain/ml/ModelManager.kt`
- [x] T020 [P] [US2] Add NIST ACVP KAT vector fixtures (`app/src/test/resources/acvp/`) and unit tests for `ML-KEM-768`, `ML-KEM-1024`, `ML-DSA-65`, hybrid combiner binding, `.synapsebak` export/import, and replay/tamper/downgrade rejection in `app/src/test/java/com/synapse/wa/crypto/HybridPqcAndArchiveTest.kt`

---

## Phase 5: User Story 3 — Monochrome Crypto Status UI & Lifecycle Controls (Priority: P3)

**Goal**: Nothing OS monochrome `CryptoStatusScreen` showing active suite, protection level, key age/rotation, migration status, dot-matrix fingerprint, pairing, export/import, audit terminal log, and hold-to-confirm crypto-shredding.

**Independent Test**: Render `CryptoStatusScreen` in Compose UI tests & Previews verifying `MonochromeDesignLintTest`, >= 48dp touch targets, TalkBack labels, reduced-motion Canvas fallback, `FLAG_SECURE`, and Dithered Hold crypto-shred.

- [x] T021 [US3] Implement monochrome Canvas/AGSL `DotMatrixFingerprintGrid` (8x8 fingerprint + 60-digit safety number) and CRT scanline `CryptoAuditTerminal` in `app/src/main/java/com/synapse/wa/crypto/ui/CryptoShaders.kt`
- [x] T022 [US3] Implement `CryptoStatusViewModel` (`StateFlow<CryptoStatusUiState>`, `Channel<CryptoUiEffect>`) integrating `SynapseCryptoFacade`, `BiometricGateController`, SAF archive pickers, pairing, key rotation, and crypto-shredding in `app/src/main/java/com/synapse/wa/crypto/ui/CryptoStatusViewModel.kt`
- [x] T023 [US3] Implement `CryptoStatusScreen` (strict `#000000`/`#FFFFFF`/`#1A1A1A`/neutral grays, `DitheredHoldButton` for irreversible crypto-shred, `FLAG_SECURE` window guard, >= 48dp targets, TalkBack semantics, `@Preview` functions) and wire `SynapseRoutes.CRYPTO_STATUS` in `SynapseNavHost.kt` & `DashboardScreen.kt` in `app/src/main/java/com/synapse/wa/crypto/ui/CryptoStatusScreen.kt`
- [x] T024 [P] [US3] Extend `MonochromeDesignLintTest` to scan `com.synapse.wa.crypto.ui` and add Compose UI tests for `CryptoStatusScreen` (status display, rotation, shred hold gate, accessibility labels) in `app/src/test/java/com/synapse/wa/crypto/CryptoStatusUiTest.kt`

---

## Phase 6: Audit, Optimization & Release Readiness

- [x] T025 [P] Update `README.md` security section with accurate scope ("hybrid post-quantum: X25519 + ML-KEM-768, AES-256-GCM"; WhatsApp protocol unchanged; threat model & limitations) in `README.md`
- [x] T026 Measure startup unwrap, Envelope v2 overhead, ML-KEM/ML-DSA timings, and migration memory/duration via JVM/microbenchmarks, and optimize hot paths without weakening parameters
- [ ] T027 Run full verification (`./gradlew :app:testLocalOfflineDebugUnitTest :app:ktlintCheck :app:detekt :app:lintLocalOfflineDebug :app:forbiddenCryptoCheck :app:assembleLocalOfflineRelease :app:assembleCloudOptInDebug`), verify `localOffline` merged manifest lacks `INTERNET`, and complete final release checks *(partial: unit tests [28 suites/93 tests], ktlintCheck, detekt, lintLocalOfflineDebug, forbiddenCryptoCheck, and merged manifest checks passed; release R8 and cloudOptIn APK assembly pending)*
