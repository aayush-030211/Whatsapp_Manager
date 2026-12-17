# Implementation Plan: Post-Quantum Hybrid Cryptography & Security Architecture Upgrade

**Date**: 2026-12-08 | **Requirements**: [Feature-Requirements.md](Feature-Requirements.md)

**Input**: Feature requirements from [Feature-Requirements.md](Feature-Requirements.md) and architecture guide [Security-And-Encryption.md](../Security-And-Encryption.md)

## Summary

Upgrade Synapse.WA's cryptographic subsystem to a crypto-agile, hybrid post-quantum architecture centered in `com.synapse.wa.crypto`. The design anchors local storage in an Android Keystore StrongBox/TEE AES-256-GCM key hierarchy wrapping per-store 256-bit DEKs via versioned, AAD-bound `Envelope v2` records (`AES-256-GCM` with HKDF per-record subkeys and `XChaCha20-Poly1305`), protects offline backups and device-to-device `.synapsebak` transfers with `X25519 + ML-KEM-768` (`ML-KEM-1024` option) + `Ed25519 + ML-DSA-65` + `Argon2id` via pinned Bouncy Castle `1.87`, executes a journaled crash-safe migration from v1 blobs and plaintext DataStore prefs, enforces CI/detekt forbidden-primitive bans, and delivers a monochrome Nothing OS `CryptoStatusScreen`.

## Technical Context

**Language/Version**: Kotlin `2.2.21` (JVM target `17`), Jetpack Compose BOM `2026.06.01`  
**Primary Dependencies**: `org.bouncycastle:bcprov-jdk18on:1.87` (pinned + Gradle checksums), `net.zetetic:sqlcipher-android:4.14.1`, `androidx.room:2.8.5`, `androidx.datastore:1.3.0`, `androidx.biometric:1.1.0`, `com.google.dagger:hilt-android:2.57.2`  
**Storage**: SQLCipher encrypted `synapse_wa.db` (Room `v2 -> v3`), Envelope v2 encrypted `SynapsePreferencesDataStore` & `StyleTwinPreferences`, atomic `filesDir/crypto/` key & journal files, SAF `.synapsebak` / `.synapsepair` archives  
**Testing**: JUnit 4 + Truth + MockK + Turbine + Robolectric `4.16.1` + Room `MigrationTestHelper` + NIST ACVP KAT vectors + Compose UI Test  
**Target Platform**: Unrooted Nothing OS / Android 13–16 (`minSdk = 33`, `targetSdk = 36`, `compileSdk = 36`)  
**Project Type**: Native Android mobile app (`:app`, `:baselineprofile`, `:fakewhatsapp`)  
**Performance Goals**: Key unwrap startup overhead < 50ms p95; ML-KEM-768 / ML-DSA-65 export/sign operations executed off main thread (`@DefaultDispatcher`/`@IoDispatcher`); AGSL shader frame time < 8ms or automatic Canvas fallback  
**Constraints**: Zero `INTERNET` permission in default `localOffline` flavor; zero RSA/ECB/MD5/SHA-1/DES/`java.util.Random` secrets; strict `#000000`..`#FFFFFF` (`R == G == B`) monochrome UI  
**Scale/Scope**: Single-device personal data stores (~25 MB DB, <100 pref keys, MB-scale backups, multi-GB optional model `.sig` verification)

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

- **I. Zero-Network Default**: PASS — `localOffline` keeps `INTERNET` removed (`tools:node="remove"`); `.synapsebak`/`.synapsepair` operate strictly via SAF/Share sheet and QR/safety numbers.
- **II. Standardized Cryptography & Honesty**: PASS — Uses only NIST FIPS 203/204, X25519, Ed25519, AES-256-GCM, XChaCha20-Poly1305, HKDF, Argon2id via `bcprov-jdk18on:1.87` + `AndroidKeyStore`. Zero invented/Riemann/custom crypto; accurate scope wording ("WhatsApp protocol unchanged").
- **III. Fail-Closed Safety & Downgrade Resistance**: PASS — `DownGuard` blocks `LEGACY_V1_UNVERSIONED` & unknown suites; AAD binds header + context; replay protection tracks `archiveId`; `FLAG_SECURE` protects sensitive UI; `PiiRedactingTimberTree` + `allowBackup="false"` enforced.
- **IV. Crash-Safe Persistence & Key Hygiene**: PASS — `MigrationJournal` with pre-backup, decrypt-and-compare, rollback, and `ByteArray.fill(0)` zeroization; Room `MIGRATION_2_3` with `exportSchema = true`.
- **V. Monochrome Nothing OS Design**: PASS — `SynapseColors` (`R == G == B`) enforced by `MonochromeDesignLintTest`, >= 48dp targets, TalkBack labels, reduced-motion + Canvas shader fallbacks.
- **VI. Test-First & Evidence-Backed Verification**: PASS — NIST ACVP KATs, tamper/downgrade/replay/crash/invalidation tests, `ktlintCheck`, `detekt`, `lintLocalOfflineDebug`, `forbiddenCryptoCheck`.

## Project Structure

### Documentation (this feature)

```text
docs/security-specs/
├── Feature-Requirements.md
├── Implementation-Plan.md
├── Technology-Choices.md
├── Data-And-Format-Model.md
├── Testing-And-Verification-Guide.md
├── Encryption-Contracts.md
└── Security-Rollout-Checklist.md
```

### Source Code (repository root)

```text
docs/
├── Security-And-Encryption.md
└── Security-Audit-Inventory.md
app/
├── build.gradle.kts                                   # Pin bcprov-jdk18on, forbiddenCryptoCheck Gradle task, SBOM task
├── proguard-rules.pro                                 # R8 keep rules for Bouncy Castle PQC classes
└── src/
    ├── main/
    │   ├── java/com/synapse/wa/
    │   │   ├── crypto/
    │   │   │   ├── CryptoModels.kt                    # CryptoSuite, CryptoError, CryptoResult, ProtectionLevel, CryptoStatusSnapshot
    │   │   │   ├── DownGuard.kt                       # Suite floor & deprecation enforcement
    │   │   │   ├── EnvelopeCodec.kt                   # Versioned Envelope v2 binary serializer/parser + AAD framing
    │   │   │   ├── AeadService.kt                     # AES-256-GCM (HKDF per-record) & XChaCha20-Poly1305
    │   │   │   ├── KdfService.kt                      # HKDF-SHA-256/512 & Argon2id
    │   │   │   ├── KeyManager.kt                      # StrongBox/TEE KEKs, Biometric CryptoObject KEK, per-store DEKs, rotation, shred, recovery
    │   │   │   ├── HybridKem.kt                       # X25519 + ML-KEM-768 (X-Wing) & ML-KEM-1024
    │   │   │   ├── HybridSigner.kt                    # Ed25519 + ML-DSA-65 + Safety Number / 8x8 fingerprint
    │   │   │   ├── ArchiveManager.kt                  # .synapsebak & .synapsepair export/import, replay protection, model .sig verification
    │   │   │   ├── CryptoMigrationCoordinator.kt      # Two-phase journaled crash-safe migration + RSA/v1 cleanup
    │   │   │   ├── SynapseCryptoFacade.kt             # Unified injectable facade + Hilt CryptoModule
    │   │   │   └── ui/
    │   │   │       ├── CryptoStatusScreen.kt          # Monochrome Crypto Status, Dot-Matrix Fingerprint, Pairing, Export/Import, Shred Hold
    │   │   │       ├── CryptoStatusViewModel.kt       # StateFlow + Channel effects + BiometricPrompt integration
    │   │   │       └── CryptoShaders.kt               # Monochrome fingerprint dot-matrix & scanline Canvas/AGSL components
    │   │   ├── data/db/                               # SynapseDatabase v3 + MIGRATION_2_3 + CryptoAuditDao + Peer/Replay entities
    │   │   ├── data/prefs/                            # Encrypted SynapsePreferencesDataStore integration
    │   │   ├── styletwin/                             # KeyManager + Biometric CryptoObject + ModelManager .sig + StyleTwinPreferences integration
    │   │   └── ui/navigation/ & dashboard/            # CRYPTO_STATUS route + Dashboard entry card/pill
    │   └── res/xml/                                   # Exclude crypto/ and migration journals from backups
    └── test/
        ├── resources/acvp/                            # NIST ACVP KAT vectors (ML-KEM-768, ML-KEM-1024, ML-DSA-65)
        └── java/com/synapse/wa/crypto/                # KAT, tamper, downgrade, replay, crash migration, key invalidation, UI, forbidden scan tests
```

**Structure Decision**: Keep all new cryptographic primitives, key hierarchy, hybrid PQC, archive transfer, migration, and Crypto Status UI isolated inside `:app` under `com.synapse.wa.crypto` (following the same modular package boundary as `com.synapse.wa.styletwin`) so existing features interact exclusively through `SynapseCryptoFacade` and `KeyManager` while sharing Room/Hilt/Compose infrastructure cleanly.

## Complexity Tracking

No constitution violations; no extra Gradle module needed because `:app` already enforces package-level DI boundaries and runs a single fast Robolectric + Android Lint + Detekt pipeline.
