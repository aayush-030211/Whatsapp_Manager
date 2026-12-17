# Research: Post-Quantum Hybrid Cryptography for Synapse.WA

## 1. Post-Quantum Library Selection (`org.bouncycastle:bcprov-jdk18on:1.87`)
- **Decision**: Use `org.bouncycastle:bcprov-jdk18on:1.87` (pure Java/JVM bytecode, pinned in `gradle/libs.versions.toml` with SHA-256 verification metadata) instantiated via an isolated `BouncyCastleProvider` instance / lightweight APIs rather than replacing Android's global `"BC"` provider at position 1.
- **Rationale**: Android 13–16 (API 33–36, Synapse.WA's `minSdk..targetSdk`) does not expose ML-KEM or ML-DSA in `AndroidKeyStore` (OS `ML-DSA-65/87` Keystore support begins in Android 17). Bouncy Castle 1.87 implements standardized NIST FIPS 203 (`ML-KEM`), FIPS 204 (`ML-DSA`), X-Wing, X25519, Ed25519, XChaCha20-Poly1305, HKDF, and Argon2id identically on Android and JVM/Robolectric unit tests without native CMake/JNI ABI overhead (`liboqs`).
- **Alternatives Considered**:
  - `liboqs` via JNI: Rejected due to native ABI maintenance (`arm64-v8a`, `armeabi-v7a`, `x86_64`), C memory safety surface, and Robolectric JVM test friction.
  - Android Platform Keystore PQC only: Unavailable on target API 33–36 devices.

## 2. Hardware Root of Trust (`AndroidKeyStore` StrongBox / TEE)
- **Decision**: Provision `KEK_STORAGE` (`AES-256-GCM`) attempting `setIsStrongBoxBacked(true)` first, catching `StrongBoxUnavailableException` to fall back to TEE, and inspecting `KeyInfo.securityLevel` (`SECURITY_LEVEL_STRONGBOX`, `SECURITY_LEVEL_TRUSTED_ENVIRONMENT`, `SECURITY_LEVEL_SOFTWARE`) to report exact hardware protection tier. Provision a separate `KEK_BIOMETRIC` (`setUserAuthenticationRequired(true)`, `setInvalidatedByBiometricEnrollment(true)`) for `BiometricPrompt.CryptoObject` gating of Style DNA inspection and private export/pairing actions.
- **Rationale**: Keeps background `NotificationListenerService` and `WorkManager` functioning while protecting sensitive interactive actions with OS-enforced authentication.

## 3. AEAD & Nonce Collision Avoidance
- **Decision**: Support two active AEAD suites in Envelope v2:
  1. `LOCAL_AES256GCM_HKDF` (`0x0001`): Derives a fresh 256-bit per-record subkey via `HKDF-SHA-256(DEK, recordSalt16B, context)` + 12B `SecureRandom` IV, eliminating AES-GCM's $2^{32}$-message nonce limit per key while leveraging ARMv8 Crypto AES acceleration on Nothing OS.
  2. `LOCAL_XCHACHA20_POLY1305` (`0x0002`) & `ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20` (`0x0201`): 24B (192-bit) `SecureRandom` nonce provides $2^{96}$ collision margin.
- **Rationale**: Meets NIST SP 800-38D nonce limits with zero stateful counter synchronization bugs across coroutines/workers.

## 4. Hybrid KEM & Signature Combiner
- **Decision**:
  - KEM: `X25519 + ML-KEM-768` (X-Wing domain-separated combiner binding `ss_PQ || ss_T || ct_PQ || ct_T || pk_PQ || pk_T`) as default (`0x0101`), plus `X25519 + ML-KEM-1024` (`0x0102`) for long-term archives.
  - Signatures: `Ed25519 + ML-DSA-65` dual-AND verification over `SHA-512("SYNAPSE-WA-SIG-V2" || suiteId || canonicalManifest)` for `.synapsebak` manifests, `.synapsepair` pairing bundles, and optional `.sig` imported AI model manifests.
- **Rationale**: Matches Signal PQXDH/SPQR and Apple PQ3 defense-in-depth; neither classical nor PQ break alone compromises confidentiality or authenticity.

## 5. Offline Transfer & Replay Protection
- **Decision**: Offline `.synapsebak` encrypted archive + `.synapsepair` / QR bundle via SAF/Share sheet, paired with 60-digit Safety Number & 8x8 Dot-Matrix fingerprint verification, plus bounded imported-archive replay tracking (`archiveId` + `createdAtMs`).
- **Rationale**: Preserves `localOffline` zero-`INTERNET` guarantee (`tools:node="remove"`).
