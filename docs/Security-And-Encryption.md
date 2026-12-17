# Synapse.WA — Security & Post-Quantum Hybrid Encryption

> **Package**: `com.synapse.wa.crypto.*` (extends `:app` `com.synapse.wa`)  
> **Target Devices**: Unrooted Nothing OS / Android 13–16 (`minSdk = 33`, `targetSdk = 36`, `compileSdk = 36`)  
> **Distribution Scope**: Personal / Direct Sideload APK (`localOffline` default flavor has **zero `INTERNET` permission** via `tools:node="remove"`)  
> **Security Posture Summary**: *Hybrid post-quantum: X25519 + ML-KEM-768 (ML-KEM-1024 archive option), Ed25519 + ML-DSA-65, AES-256-GCM / XChaCha20-Poly1305, HKDF-SHA-256/512, Argon2id, Android Keystore StrongBox/TEE.*

---

## 0. Premise Corrections & Scope Honesty

1. **No "Riemann-Based" or Custom Cryptography**: The Riemann hypothesis is an unproven conjecture in analytic number theory, not a cryptographic primitive. No Riemann-based, home-made, or unvetted cryptography exists or will ever be designed, implemented, or claimed in Synapse.WA.
2. **Post-Quantum Cryptography (PQC) Reality**: "Quantum encryption" in software means standardized Post-Quantum Cryptography running on classical mobile CPUs (NIST FIPS 203 `ML-KEM`, FIPS 204 `ML-DSA`, optionally FIPS 205 `SLH-DSA`). Quantum Key Distribution (QKD) requires dedicated optical/quantum hardware and is out of scope.
3. **Hybrid Defense-in-Depth**: Asymmetric key encapsulation and signatures operate strictly in **hybrid mode** (`X25519 + ML-KEM-768` / `ML-KEM-1024`, and `Ed25519 + ML-DSA-65`) modeled after Signal's PQXDH/SPQR and Apple's PQ3—guaranteeing security is never weaker than the vetted classical primitive even if a lattice cryptanalysis breakthrough occurs. Symmetric 256-bit AEAD (`AES-256-GCM`, `XChaCha20-Poly1305`) and `SHA-256` / `SHA-512` already retain >= 128-bit post-quantum security against Grover's algorithm and are preserved/upgraded with AAD binding and safe nonce derivation.
4. **Scope Honesty (WhatsApp Protocol Unchanged)**: Synapse.WA does **not** alter, intercept, or replace WhatsApp's (`com.whatsapp` / `com.whatsapp.w4b`) Signal Protocol end-to-end encryption. "WhatsApp-grade" within Synapse.WA's scope means equivalent-strength AEAD, hardware-backed key wrapping, forward secrecy, hybrid post-quantum transfer protection, tamper detection, and fail-closed deletion for data **stored, derived, exported, imported, or transferred between the user's own devices by Synapse.WA**.

---

## A. Cryptographic Inventory (Current Codebase Recon)

Full scan of `app/src/main`, `app/src/localOffline`, and `app/src/cloudOptIn` confirms **zero RSA, ECB, MD5, SHA-1, DES, or `java.util.Random` secret generation** currently exists in source code. However, several gaps exist in key hierarchy, AAD binding, DataStore encryption, hardware protection reporting, PQC archive/transfer protection, and signature verification:

| # | Current Location (`file:line`) | Purpose & Data Protected | Current Algorithm / Source | Key Lifetime | HNDL Exposure & Gaps | Replacement / Upgrade Decision |
|---|---|---|---|---|---|---|
| 1 | `styletwin/data/security/KeystoreMasterKeyManager.kt:38-145` | Seals 32B SQLCipher DB key & `cloudOptIn` BYO API key | Android Keystore `AES/GCM/NoPadding` (256-bit, `KeyGenerator`), `SecureRandom` 32B DEK | Persistent (`synapse_wa_style_twin_master_aes_gcm`) | Low HNDL locally, **but**: no StrongBox attempt/tier reporting; no AAD; un-versioned `(1B ivLen \|\| iv \|\| ct)` blob; no key rotation/rekey; `cachedDbKey` not zeroized on lock; `runBlocking` under `synchronized` | Replace with `KeyManager` + `Envelope v2` (`suiteId` + `keyId` + context AAD), StrongBox-first with TEE/software tier reporting, versioned KEK/DEK hierarchy, live SQLCipher rekey rotation, and recovery on invalidation |
| 2 | `styletwin/data/security/DatabaseCipherMigrator.kt:25-202` | Encrypts Room `synapse_wa.db` (`v2`) via SQLCipher `4.14.1` (`SupportOpenHelperFactory`) | SQLCipher AES-256-CBC + HMAC-SHA512 (SQLCipher 4 default) | App lifetime until rotated | Low HNDL locally; **gap**: line 94 converts `keyBytes` into immutable JVM `String` (`keyHex`) for `ATTACH ... sqlcipher_export` (cannot be zeroized); no live rotation (`PRAGMA rekey`) | Keep SQLCipher 4 (256-bit symmetric is PQ-safe); eliminate `keyHex` string retention where avoidable, wire `KeyManager` DEK rotation via `PRAGMA rekey`, add pre-migration backup & journal |
| 3 | `styletwin/data/security/BiometricGateController.kt:33-95` | Gates Style DNA / sample / draft inspection | `androidx.biometric.BiometricPrompt` (UI callback only, no `CryptoObject`) | Per prompt session | **Gap**: UI-only gate without hardware `CryptoObject` (`setUserAuthenticationRequired(true)`), so memory/state bypass doesn't require OS keystore unlock | Add dedicated auth-bound AES-256-GCM Keystore key (`BIOMETRIC_STRONG` + `CryptoObject` when enrolled, device-credential fallback) protecting Style DNA inspection/export sealing |
| 4 | `data/prefs/SynapsePreferencesDataStore.kt:40-124` | Operational prefs + `LOCAL_HASH_SALT` (16B `SecureRandom` hex) | Plaintext Proto DataStore (`synapse_prefs.preferences_pb`) | Install lifetime | **Gap**: `local_hash_salt` and operational flags stored unencrypted in DataStore | Encrypt sensitive DataStore entries (including `local_hash_salt`) under per-store `DEK_PREFS` + `Envelope v2` AAD |
| 5 | `styletwin/data/prefs/StyleTwinPreferences.kt:68-260` | Style Twin flags, model SHA-256, `WRAPPED_DB_KEY_B64`, `WRAPPED_CLOUD_KEY_B64` | Plaintext Proto DataStore (`style_twin_prefs.preferences_pb`) + Base64 sealed blobs | Install lifetime | **Gap**: metadata/model paths/self-names plaintext in DataStore; wrapped blobs lack Envelope v2 header/AAD | Migrate `WRAPPED_DB_KEY_B64` and `WRAPPED_CLOUD_KEY_B64` to Envelope v2, encrypt sensitive DataStore fields under `DEK_PREFS`, store `KeyMetadata` & `MigrationJournal` atomically |
| 6 | `styletwin/domain/ml/FlavorCloudStyleProvider.kt:24-133` | (`cloudOptIn` flavor only) Seals BYO Gemini key; HTTPS POST | Keystore AES-GCM + `HttpsURLConnection` (platform TLS 1.3 / Conscrypt) | User-configured | `cloudOptIn` only (`localOffline` excludes `INTERNET`); TLS uses platform BoringSSL/Conscrypt | Re-wrap BYO API key under `Envelope v2` + `DEK_CLOUD_KEY` with context `"cloud_byo_api_key"` AAD; zeroize plaintext buffer immediately |
| 7 | `data/storage/FileHashVerifier.kt`, `MediaFileCopier.kt` | Copy-then-verify & dedup of sorted WhatsApp media | Streaming `MessageDigest.getInstance("SHA-256")` (64 KB buffer) | Per file | None (256-bit collision/preimage resistance remains PQ-adequate) | Retain `SHA-256` for content verification; consolidate via shared crypto/hash utility |
| 8 | `core/logging/PiiRedactingTimberTree.kt:55`, `domain/sanitizer/FolderNameSanitizer.kt:131`, `service/notification/NotificationMetadataParser.kt:149`, `styletwin/ingest/*.kt` | Salted ID hashing, folder collision tags, log redaction, sample dedup | `SHA-256` (`MessageDigest`) | Per item / install salt | None; **note**: `NotificationMetadataParser` uses `localSalt` from plaintext DataStore | Keep `SHA-256`; back `localSalt` with encrypted DataStore (`DEK_PREFS`) |
| 9 | `domain/safety/CleanupConfirmationGate.kt:157`, `styletwin/domain/consent/ReplyConsentToken.kt:213` | Single-use action token digests | `UUID.randomUUID()` + `SHA-256` | 120s / per-draft | Low (in-memory only); `UUID.randomUUID()` uses `SecureRandom` | Keep in-memory; optionally bind HMAC-SHA-256 / domain-separated SHA-256 |
| 10 | `styletwin/domain/ml/ModelManager.kt:115-250` | Offline SAF import of `.litertlm`, `.task`, `.tflite` | `SHA-256` file digest | Persistent model file | **Gap**: Integrity check is digest-only against user memory; no asymmetric signature verification | Support optional detached/manifest **Hybrid Signature (`Ed25519 + ML-DSA-65`)** verification alongside `SHA-256` |
| 11 | `styletwin/service/ReplyDeliveryCoordinator.kt:468` | Randomized human-like AUTO reply delay (`3s..90s`) | `kotlin.random.Random.nextLong` | Ephemeral timing | Non-secret UI delay jitter (acceptable; keep out of secret paths) | Keep for non-secret timing or switch to `SecureRandom` to satisfy strict static scan |
| 12 | **MISSING**: Device-to-device export/backup & Crypto Status UI | Offline backup & transfer of DB/Style Twin/rules/keys; security telemetry | None | N/A | **Critical Gap**: No encrypted export/import, no PQC hybrid KEM/signatures, no device verification, no crypto-shred UI | Build `com.synapse.wa.crypto` (`HybridKem`, `HybridSigner`, `.synapsebak` Envelope v2 archive, QR/safety-number verification, `CryptoStatusScreen`) |
| 13 | **LEGACY DEFENSIVE**: RSA-2048 Keystore / Code | Any historical or future RSA introduction | None found in current HEAD | N/A | Must stay permanently eradicated | Add defensive cleanup of any legacy RSA aliases during migration + CI/detekt build-failing rule banning RSA/ECB/MD5/SHA-1/DES/`java.util.Random` |

---

## B. Threat Model & Security Boundaries

### B.1 Assets Protected
1. SQLCipher master key (`DEK_DB`) and `synapse_wa.db` (chats, junk queue, cleanup audit logs, Style Twin samples/profiles/embeddings/draft audits).
2. `SynapsePreferencesDataStore` & `StyleTwinPreferences` (local hashing salt, operational config, model digests, BYO key in `cloudOptIn`).
3. Offline `.synapsebak` backup & device-to-device transfer archives (long-lived confidential exports).
4. Imported `.litertlm` / `.tflite` model provenance manifests.
5. Device identity keys (`X25519 + ML-KEM-768` & `Ed25519 + ML-DSA-65`) and ephemeral transfer keys.

### B.2 Adversaries & Mitigations

| Threat / Attack Vector | In Scope? | Mitigation |
|---|---|---|
| **Lost/stolen LOCKED phone + forensic extraction** | **Yes** | StrongBox/TEE-backed KEK wraps per-store DEKs; SQLCipher encrypts Room DB; DataStore secrets wrapped in Envelope v2; `allowBackup="false"` + `data_extraction_rules.xml` exclude DB, DataStore, models, and crypto metadata. |
| **Lost/stolen UNLOCKED phone (casual snooping)** | **Yes (Partial)** | Style DNA viewer, raw sample inspection, and private key export/pairing actions are gated by `BiometricPrompt` bound to a user-auth Keystore key (`CryptoObject`); `FLAG_SECURE` blocks screenshots/recents thumbnails on Crypto Status & Style DNA screens. *Limitation*: An unlocked device with device credential compromises any non-biometric-gated UI. |
| **Harvest Now, Decrypt Later (HNDL)** | **Yes** | Long-lived offline `.synapsebak` exports and device-to-device transfers use **Hybrid KEM (`X25519 + ML-KEM-768`, optional `ML-KEM-1024`)** + 256-bit AEAD (`AES-256-GCM` / `XChaCha20-Poly1305`) + Argon2id passphrase derivation. |
| **Malware without root** | **Yes** | Private app storage (`filesDir`, `databases/`, `datastore/`) is OS-sandboxed; non-exportable KEK stays inside StrongBox/TEE; exported receivers `exported="false"`; zero `INTERNET` in `localOffline` prevents covert exfiltration. |
| **Malicious app with Storage / Accessibility access** | **Yes (Partial)** | Shared storage (`Synapse.WA/`) contains user-visible WhatsApp media files (by user choice for Gallery/file manager access); `.synapsebak` archives placed on shared storage are encrypted + signed under Envelope v2 so malicious storage readers get only authenticated ciphertext. *Out of scope*: A malicious Accessibility service observing screen pixels if `FLAG_SECURE` isn't respected or keylogging OS-wide. |
| **Cloud / ADB Backup Extraction** | **Yes** | `android:allowBackup="false"`, `fullBackupContent`, and `dataExtractionRules` explicitly exclude DB, `-wal`, `-shm`, DataStore files, `crypto_journal`, `key_metadata`, and `styletwin_models`. |
| **Downgrade & Replay Attacks** | **Yes** | `DownGuard` rejects unknown, deprecated, or classical-only suites on writes and imports. Suite ID, version, key ID, and context are bound in AAD. Export manifests carry monotonic/UUID archive nonces tracked in an imported-archive replay cache. |
| **Rollback of Stored Data / Keys** | **Yes (Partial)** | SQLCipher DB and DataStore DEKs are versioned (`keyVersion`); key rotation and crypto-shredding delete previous KEK/DEK versions so old snapshots cannot be unwrapped with current Keystore state. *Limitation*: Full offline filesystem snapshot rollback of both app sandbox and Keystore by an attacker with physical/bootloader control is out of scope on unrooted Android. |
| **Supply-Chain Compromise of Dependencies** | **Yes** | Pin exact Bouncy Castle version (`org.bouncycastle:bcprov-jdk18on:1.87`), enable Gradle dependency verification (`verification-metadata.xml` SHA-256 checksums), generate CycloneDX/Gradle SBOM, and validate NIST ACVP KAT vectors in CI. |
| **Rooted Device / Kernel Exploit / Physical Chip Decapping** | **Out of Scope** | Root/kernel memory inspection can read in-RAM DEKs while app is active; StrongBox mitigates offline key extraction of the KEK only. |
| **WhatsApp Protocol / Server Compromise** | **Out of Scope** | Synapse.WA never modifies WhatsApp's own transport or `msgstore.db.crypt*`. |

---

## C. Key Hierarchy, Lifecycle & Invalidation Recovery

```text
+-----------------------------------------------------------------------+
|  Hardware Root: Android Keystore (StrongBox API 33+ -> TEE fallback)  |
|  1. KEK_STORAGE (AES-256-GCM, non-exportable, always available)       |
|  2. KEK_BIOMETRIC (AES-256-GCM, setUserAuthenticationRequired(true))  |
+-----------------------------------+-----------------------------------+
                                    | Wraps via Envelope v2 + AAD
         +--------------------------+--------------------------+
         v                          v                          v
+------------------+    +----------------------+    +---------------------+
| DEK_DB (32B)     |    | DEK_PREFS (32B)      |    | DEK_IDENTITY (32B)  |
| SQLCipher DB Key |    | DataStore/Caches/Salt|    | Hybrid KEM/Sig SKs  |
+------------------+    +----------------------+    +---------------------+
                                                               |
                        +--------------------------------------+
                        v
            Device Identity & Transfer Keys:
            - X25519 + ML-KEM-768 (or ML-KEM-1024) Static/Ephemeral
            - Ed25519 + ML-DSA-65 Signing Keypair

User Passphrase Export Path (No Keystore dependency across devices):
  Passphrase + 16B Salt --[Argon2id (m=65536 KiB, t=3, p=1)]--> KEK_PASS --[HKDF]--> Subkeys
```

### C.1 Key Specifications
- **`KEK_STORAGE`** (`alias = "synapse_pqc_kek_storage_v2"`):
  - `AES/GCM/NoPadding`, 256-bit, `PURPOSE_ENCRYPT or PURPOSE_DECRYPT`, `setRandomizedEncryptionRequired(true)`.
  - Attempt `setIsStrongBoxBacked(true)` first (`StrongBoxUnavailableException` -> retry without flag -> TEE; check `KeyInfo.securityLevel` on API 31+ to classify exact tier: `STRONGBOX`, `TEE`, or `SOFTWARE_FALLBACK`).
- **`KEK_BIOMETRIC`** (`alias = "synapse_pqc_kek_biometric_v2"`):
  - Same AES-256-GCM parameters + `setUserAuthenticationRequired(true)`, `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL)` (per-use auth via `BiometricPrompt.CryptoObject`), `setInvalidatedByBiometricEnrollment(true)`.
  - Gates: viewing Style DNA raw samples, exporting private/paired backups, and signing device pairing bundles. Never blocks background `NotificationListener` or `WorkManager`.
- **Per-Store 256-bit DEKs** (`SecureRandom` 32 bytes each):
  - `DEK_DB`: SQLCipher DB encryption key (`synapse_wa.db`).
  - `DEK_PREFS`: Encrypts sensitive DataStore values (`local_hash_salt`, model metadata, wrapped cloud BYO key, device pairing records, migration journal HMAC/state).
  - `DEK_IDENTITY`: Encrypts serialized private keys for `X25519`, `ML-KEM-768`/`1024`, `Ed25519`, and `ML-DSA-65` stored in app-private storage.
  - `DEK_EXPORT_CACHE`: Ephemeral/short-lived DEK for staged export temp files before cleanup.
- **Key Rotation & Versioning**:
  - Each DEK record stores `keyId` (UUID/hash) and `keyVersion` (`Int >= 1`), `createdAtMs`, `rotateAfterMs` (default `90 days`).
  - Rotation: (1) Generate new `KEK_STORAGE` alias (`_v{N+1}`) or new `DEK`s (`DEK_DB_new`), (2) for `DEK_DB`, run SQLCipher `PRAGMA rekey` / `sqlcipher_export` with pre-backup & verification, (3) re-wrap all DEKs under new KEK in Envelope v2, (4) verify decrypt-and-compare, (5) zeroize & delete old KEK alias and backup.
- **Crypto-Shredding ("Crypto-Shred All Data")**:
  - Requires `DitheredHoldButton` (`>= 1200ms` continuous hold) + secondary confirmation dialog.
  - Sequence: (1) Zeroize in-memory cached DEKs (`fill(0)`), (2) delete `KEK_STORAGE`, `KEK_BIOMETRIC`, and any legacy aliases from `AndroidKeyStore`, (3) overwrite & delete wrapped DEK blobs, DataStore files, `synapse_wa.db` (+ `-wal`/`-shm`), `styletwin_models/`, staged `.synapsebak` exports, caches, and audit rows, (4) reset in-memory state and record an ephemeral shred confirmation notice.
- **Key Invalidation & Safe Recovery**:
  - If `KEK_BIOMETRIC` throws `KeyPermanentlyInvalidatedException` (user enrolled new fingerprint/removed lock screen): catch cleanly, mark `BiometricKeyState.INVALIDATED`, keep background `KEK_STORAGE`-backed DB running, prompt user on Crypto Status / Style DNA screen to re-authenticate with device credential and re-provision `KEK_BIOMETRIC` (re-sealing identity/export capability without corrupting `DEK_DB`).
  - If `KEK_STORAGE` is ever lost/invalidated (e.g., OS backup restore without Keystore): fail closed with `KeyRecoveryState.STORAGE_KEY_UNAVAILABLE` — never silently generate a blank key against an existing encrypted DB (fixes current `KeystoreMasterKeyManager` line 59 risk!). Surface recovery UI: (a) restore from `.synapsebak` backup, or (b) explicit user-confirmed reset/crypto-shred.

---

## D. Hybrid Post-Quantum Asymmetric Layer & Transfer Protocol

Used strictly where asymmetric cryptography is genuinely required: **offline device-to-device `.synapsebak` archives, encrypted backups, device pairing verification, and signed model/export manifests**.

### D.1 Hybrid KEM (`X25519 + ML-KEM-768` and `ML-KEM-1024`)
- **Standardized Combiner (X-Wing / Domain-Separated HKDF-SHA-256)**:
  - Suite `HYBRID_X25519_MLKEM768_AES256GCM` (`0x0101`): Implements the X-Wing construction (`draft-connolly-cfrg-xwing-kem`):
    $$\text{ss} = \text{SHA3-256}(\text{ss}_{\text{PQ}} \parallel \text{ss}_{\text{T}} \parallel \text{ct}_{\text{T}} \parallel \text{pk}_{\text{T}} \parallel \text{XWingLabel})$$
    where $\text{XWingLabel} = \text{\texttt{"\textbackslash./\^{}\textbackslash"}} $ (`0x5c2e2f5e5c`), $\text{ss}_{\text{PQ}}$ is 32B ML-KEM-768 shared secret, $\text{ss}_{\text{T}}$ is 32B X25519 ECDH secret, $\text{ct}_{\text{T}}$ is ephemeral X25519 public key (32B), and $\text{pk}_{\text{T}}$ is recipient static X25519 public key (32B), **and** we additionally bind the full ML-KEM ciphertext $\text{ct}_{\text{PQ}}$ and ML-KEM public key $\text{pk}_{\text{PQ}}$ via HKDF-SHA-256 info context (`"SYNAPSE-WA-HYBRID-KEM-V2" || suiteId || ct_PQ || pk_PQ`) when deriving the 32B content-wrapping key (CWK).
  - Suite `HYBRID_X25519_MLKEM1024_XCHACHA20` (`0x0102`, long-term archive option): Same domain-separated HKDF-SHA-512 combiner binding `ss_PQ || ss_T || ct_PQ || ct_T || pk_PQ || pk_T || "SYNAPSE-WA-HYBRID-1024-V2"` -> 32B CWK.
- **Forward Secrecy**: Every export generates a **fresh ephemeral X25519 keypair** and a **fresh ML-KEM encapsulation** against the recipient's public key, plus an ephemeral random 256-bit Archive Content Key (ACK) wrapped by the hybrid CWK. Ephemeral sender secret shares are zeroized immediately after encapsulation.
- **Long-Lived Channel Note**: Synapse.WA performs offline file-based exports/imports (`localOffline` has no `INTERNET` or socket daemon), so a continuous online Double Ratchet is not active in v2. If a future transport plugin adds a stateful multi-message channel, it MUST layer a Signal-style SPQR ratchet (continuous X25519 DH ratchet + periodic ML-KEM-768 epoch ratchet + symmetric chain KDF).

### D.2 Hybrid Signatures (`Ed25519 + ML-DSA-65`)
- **Dual-Verification Semantics (AND-combiner)**: Both `Ed25519` (64B) and `ML-DSA-65` (3,309B) signatures are computed over a domain-separated canonical manifest hash:
  $$\text{digest} = \text{SHA-512}(\text{\texttt{"SYNAPSE-WA-SIG-V2"}} \parallel \text{suiteId} \parallel \text{canonicalManifestBytes})$$
  Verification succeeds **if and only if** both `Ed25519.verify` AND `ML-DSA-65.verify` return `true`.
- **Use Cases**:
  1. Signing `.synapsebak` export manifests (`BackupManifest` includes `archiveId`, `createdAtMs`, `senderKeyId`, `payloadSha256`, `suiteId`).
  2. Signing device pairing bundles (`PairingBundle`) for offline QR / `.synapsepair` import.
  3. Verifying imported `.litertlm` / `.tflite` model manifests (`model.litertlm.synapsesig` alongside `SHA-256`) in `ModelManager` (optional when user supplies a signed manifest; mandatory warning badge if unsigned).

### D.3 Device Pairing & Safety-Number Fingerprint
- Each device derives a **60-digit Safety Number** (12 groups of 5 digits, Signal-style) + **8x8 Dot-Matrix Grid** from:
  $$\text{FP} = \text{IteratedSHA512}^{5200}(\text{version} \parallel \text{pk}_{\text{X25519}} \parallel \text{pk}_{\text{MLKEM768}} \parallel \text{pk}_{\text{Ed25519}} \parallel \text{pk}_{\text{MLDSA65}})$$
- Pairing works offline via QR display/scan or `.synapsepair` file share, with explicit user visual comparison of the 60-digit safety number / dot-matrix pattern to defeat MITM substitution.

---

## E. Crypto Agility, Envelope v2 Binary Format & Nonce Strategy

### E.1 Envelope v2 Wire Format (Big-Endian)

```text
+--------+---------+---------+--------+------------+----------+--------+-----------+------------+-----+
| Magic  | Version | SuiteID | Flags  | KeyIdLen   | KeyId    | KemLen | KemBlob   | NonceLen   | ... |
| 4 B    | 2 B     | 2 B     | 2 B    | 2 B        | N bytes  | 4 B    | M bytes   | 1 B        |     |
| "SYNV" | 0x0002  | uint16  | uint16 | uint16     | UTF-8    | uint32 | MLKEM+X255| 12 or 24   |     |
+--------+---------+---------+--------+------------+----------+--------+-----------+------------+-----+
| Nonce  | KdfLen  | KdfParams (Argon2id salt/m/t/p) | CtLen  | Ciphertext + AEAD Tag (16 B)          |
| 12/24B | 2 B     | K bytes (0 if not passphrase)   | 4 B    | Ciphertext || 16B Tag                   |
+--------+---------+---------+-----------------------+--------+-----------------------------------------+
```

- **AAD Binding**: Every AEAD seal/open computes AAD over the exact serialized header prefix (`Magic || Version || SuiteID || Flags || KeyId || KemBlob || KdfParams`) **concatenated with** a caller-supplied domain `context` string (e.g., `"store:synapse_prefs:local_hash_salt"` or `"archive:synapsebak:v2"`). Swapping ciphertext between keys, suites, versions, or record contexts immediately fails AEAD tag verification.
- **Algorithm Registry (`CryptoSuite`)**:
  - `0x0001`: `LOCAL_AES256GCM_HKDF` (AES-256-GCM with HKDF-SHA-256 per-record 256-bit derived subkey + 96-bit `SecureRandom` nonce).
  - `0x0002`: `LOCAL_XCHACHA20_POLY1305` (XChaCha20-Poly1305 with 192-bit `SecureRandom` nonce).
  - `0x0101`: `ARCHIVE_HYBRID_XWING_AES256GCM` (`X25519 + ML-KEM-768` X-Wing + `Ed25519 + ML-DSA-65` + `AES-256-GCM` HKDF-derived subkey).
  - `0x0102`: `ARCHIVE_HYBRID_MLKEM1024_XCHACHA20` (`X25519 + ML-KEM-1024` + `Ed25519 + ML-DSA-65` + `XChaCha20-Poly1305`, high-margin long-term archive).
  - `0x0201`: `ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20` (`Argon2id` `m=65536 KiB, t=3, p=1` + `Ed25519 + ML-DSA-65` + `XChaCha20-Poly1305`).
  - `0x0000`: `LEGACY_V1_UNVERSIONED` (Read-only migration sentinel; **strictly forbidden** by `DownGuard` for all new writes and imports).
- **Nonce Strategy (Zero Collision Risk)**:
  - For `AES-256-GCM` (12-byte IV): Never reuse a key+IV pair. Local AEAD derives a fresh 256-bit subkey per record using `HKDF-SHA-256(ikm = DEK, salt = recordSalt16B, info = context)` (stored in `KdfParams` or prepended 16B salt) + 12B `SecureRandom` IV (effectively eliminating the $2^{32}$ birthday limit per DEK).
  - For `XChaCha20-Poly1305`: 24-byte (192-bit) `SecureRandom` nonce gives $2^{96}$ collision safety margin directly.
  - For Android Keystore `KEK` wrapping (`Cipher.getInstance("AES/GCM/NoPadding")`): `Keystore` enforces `setRandomizedEncryptionRequired(true)` and wraps only small DEKs (rarely, on creation/rotation).
- **Downgrade & Replay Guard (`DownGuard`)**:
  - New writes require `suite.securityTier >= MINIMUM_WRITE_TIER` and `!suite.isDeprecated`.
  - Imports reject `LEGACY_V1_UNVERSIONED`, unknown suite IDs, unauthenticated headers, or archives whose `archiveId` + `createdAtMs` already exists in the `ImportedArchiveReplayStore` (bounded LRU / Room table).

---

## F. Library Selection, Provider Conflict Mitigation & Verification

| Option | PQC Support (FIPS 203/204/205) | Android API 33–36 Compatibility | Binary Size & Build Risk | Verdict |
|---|---|---|---|---|
| **Bouncy Castle (`org.bouncycastle:bcprov-jdk18on:1.87`)** | Full FIPS 203 (`ML-KEM-512/768/1024`), FIPS 204 (`ML-DSA-44/65/87`), FIPS 205 (`SLH-DSA`), X-Wing, X25519, Ed25519, XChaCha20-Poly1305, Argon2id, HKDF | Pure Java/JVM bytecode, works identically on API 33–36 and JVM/Robolectric unit tests without NDK `.so` ABI issues | ~6–8 MB before R8 shrinking; R8 shrinks unused legacy algorithms | **SELECTED** |
| **liboqs via JNI** | Full NIST PQC | Requires building/shipping CMake/NDK `.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`; increases Robolectric test friction and C memory safety risk | High native maintenance & ABI size | Rejected (excessive JNI surface for offline mobile) |
| **Android Platform Keystore PQC** | Verified: Android 17 (API 37) added `ML-DSA-65/87` to `AndroidKeyStore`; **not available on Android 13–16 (API 33–36)** (`minSdk=33, targetSdk=36`), and `ML-KEM` is only in Conscrypt TLS | N/A for Synapse.WA's `minSdk=33..36` target range | Zero extra deps, but unavailable on target devices | Use Keystore for `AES-256-GCM` StrongBox/TEE KEKs; optionally detect API 37+ hardware `ML-DSA` in future |

### Provider Conflict Avoidance on Android
Android ships an older stripped `"BC"` provider (`com.android.org.bouncycastle`). **Never register Bouncy Castle globally at position 1** if it breaks Conscrypt/TLS or AndroidKeyStore provider resolution. Instead:
- Register `BouncyCastleProvider` explicitly via a dedicated provider instance (`val bcProvider = BouncyCastleProvider()`) passed directly to `KeyFactory.getInstance(..., bcProvider)` / `KEM` / `Signature`, **or** register it at lowest priority (`Security.addProvider`) ONLY if absent/not Android's stub, while primarily using Bouncy Castle's lightweight crypto classes (`org.bouncycastle.crypto.*` / `org.bouncycastle.pqc.crypto.mlkem.*` / `org.bouncycastle.pqc.crypto.mldsa.*`) and explicit `bcProvider` references. This guarantees **zero collision** with Android's system `"BC"` or `"AndroidKeyStore"` providers!

### Supply-Chain & KAT Verification
- Pin `bcprov-jdk18on = "1.87"` in `gradle/libs.versions.toml` + enable Gradle dependency verification (`gradle/verification-metadata.xml` with SHA-256 checksums) + CycloneDX SBOM task.
- Ship official **NIST ACVP** Known-Answer Test (KAT) vectors for `ML-KEM-768`, `ML-KEM-1024`, and `ML-DSA-65` in `app/src/test/resources/acvp/` and run them in unit tests.

---

## G. Crash-Safe Two-Phase Migration & Forbidden-Primitive CI Gate

### G.1 Migration State Machine (`MigrationJournal`)
Even though the codebase currently uses Keystore AES-GCM (not RSA), existing installs have un-versioned v1 wrapped `DEK_DB` / `DEK_CLOUD_KEY` blobs and plaintext `synapse_prefs` / `style_twin_prefs`. Migration also defensively checks and purges any legacy RSA aliases (`synapse_rsa_*`) if ever present:

```text
IDLE ──> BACKUP_CREATED ──> REWRAPPED_V2 ──> VERIFIED ──> LEGACY_CLEANED
  │             │                 │              │
  └──(fail)─────┴────(fail)───────┴──(fail)──────┴──> ROLLED_BACK (restore backup)
```

1. **`BACKUP_CREATED`**: Snapshot `synapse_wa.db`, `synapse_prefs`, `style_twin_prefs`, and v1 key blobs to atomic staging `.mig_bak` with SHA-256 digest recorded in `MigrationJournal` (persisted via atomic file write + `fsync`).
2. **`REWRAPPED_V2`**: Provision StrongBox/TEE `KEK_STORAGE_v2`. Unwrap existing `DEK_DB` and `DEK_CLOUD_KEY` using legacy v1 manager (or any legacy RSA alias if found); generate `DEK_PREFS` and `DEK_IDENTITY`; seal all DEKs and sensitive DataStore entries into `Envelope v2` (`keyVersion = 1`).
3. **`VERIFIED`**: Decrypt every migrated Envelope v2 DEK and preference entry and byte-compare (`contentEquals`) against the unwrapped pre-migration values; verify `SQLCipher quick_check == "ok"` and row counts match.
4. **`LEGACY_CLEANED`**: Delete old v1 Keystore aliases (`synapse_wa_style_twin_master_aes_gcm` and any legacy RSA entries), delete `.mig_bak` staging files (zeroing temp files before unlink), mark journal `COMPLETED`.
5. **Crash / Failure Handling**: Startup inspects `MigrationJournal`. If interrupted before `VERIFIED`, rolls back cleanly from `.mig_bak` or resumes idempotently from the last committed phase. If interrupted during `LEGACY_CLEANED`, completes cleanup idempotently.

### G.2 CI / Lint Rule Banning Forbidden Primitives
Add a custom **Detekt / Gradle verification check** (`:app:forbiddenCryptoCheck` + unit test guard `ForbiddenCryptoPrimitiveTest`) failing the build on any match in `app/src/main`, `localOffline`, `cloudOptIn` for:
- `RSA`, `RSA/`, `KeyPairGenerator.getInstance("RSA"`, `Cipher.getInstance("...ECB..."`
- `MD5`, `SHA-1`, `SHA1`, `DES`, `DESede`, `RC4`
- `java.util.Random` (outside explicit non-crypto annotations if any; zero allowed anywhere in `crypto/`, `security/`, `prefs/`, `domain/`)
- Hard-coded AES/HMAC key literals or `SecretKeySpec("<literal>".toByteArray`

---

## H. Monochrome Security UI/UX Spec (`CryptoStatusScreen`)

Strictly adheres to `SynapseColors` (`#000000` PitchBlack, `#0D0D0D` Obsidian, `#1A1A1A` CarbonSurface, `#262626` GraphiteBorder, `#A3A3A3` SilverLabel, `#FFFFFF` PureWhite; `R == G == B`), `SynapseTypography` (`Doto`, `DotGothic16`, `Space Mono`), `SynapseMotion`, >= 48dp touch targets, TalkBack semantics, reduced-motion fallback, and `FLAG_SECURE` window protection while visible:

1. **Navigation**: Accessible via a `CRYPTO` pill/button in `DashboardScreen` header/action row (preserving the 3-metric rule on Dashboard) and/or top utility strip route `SynapseRoutes.CRYPTO_STATUS`.
2. **Cards & Controls**:
   - **Active Suite & Protection Tier Card**: Displays `"HYBRID PQC: X25519 + ML-KEM-768 • AES-256-GCM"`, signing suite `"ED25519 + ML-DSA-65"`, Keystore backing badge (`STRONGBOX` / `TEE` / `SOFTWARE`), Key Version, Key Age (`Xd / 90d`), Next Rotation, and Migration State (`VERIFIED_V2`).
   - **Device Fingerprint Dot-Matrix Grid (Compose Canvas / AGSL)**: 8x8 dot-matrix visual fingerprint derived deterministically from the device's `FP` + copyable/readable 60-digit Safety Number in `Space Mono` tabular figures (12 x 5-digit blocks) with QR Pairing export/scan triggers.
   - **Key Lifecycle Actions**:
     - `ROTATE KEYS` (`SpinningBorderButton` / `DarkGlassButton` >= 48dp): Live key rotation with progress state and non-blocking UX.
     - `PAIR / VERIFY DEVICE`: Generates signed `.synapsepair` / QR bundle and verifies peer bundle + safety number.
     - `EXPORT ARCHIVE` / `IMPORT ARCHIVE`: Choose Passphrase (`Argon2id`) or Paired Device (`X25519 + ML-KEM-768` or `1024`), writes/reads `.synapsebak` via SAF.
   - **Crypto Audit Log (`TerminalBootLog` CRT Terminal style)**: Monochrome scanline/terminal log showing key creation, rotation, migration, export/import verification, and downgrade blocks (never logging keys/plaintexts).
   - **Irreversible Crypto-Shred (`DitheredHoldButton`)**: Dedicated danger section at bottom using the existing ThreeUI `DitheredHoldButton` (`1200ms` Bayer 4x4 ordered dither AGSL shader with Canvas fallback) + confirmation modal to trigger `cryptoShredAllData()`.

---

## I. Security Properties Checklist vs. Signal-Protocol-Class Systems

| Security Property | Status in Synapse.WA | Justification & Scope |
|---|---|---|
| **Authentication** | **Met** | Hybrid `Ed25519 + ML-DSA-65` signatures on export manifests, pairing bundles, and optional model manifests; Android Keystore `BiometricPrompt` (`CryptoObject`) for sensitive inspection/export. |
| **Confidentiality (AEAD)** | **Met** | SQLCipher AES-256 + Envelope v2 (`AES-256-GCM` with HKDF per-record keys / `XChaCha20-Poly1305`) for DataStore, exports, and identities. |
| **Integrity & Context Binding (AAD)** | **Met** | Envelope v2 binds `Magic`, `Version`, `SuiteID`, `Flags`, `KeyId`, `KemBlob`, `KdfParams`, and record `context` into AEAD AAD; tamper of any bit fails closed. |
| **Forward Secrecy** | **Met (for transfers/exports)** | Every `.synapsebak` archive generates fresh ephemeral X25519 keys + fresh ML-KEM encapsulation and ephemeral Archive Content Key; ephemeral secrets zeroized immediately. |
| **Post-Compromise Security (Ratchet)** | **Not Applicable (Offline File Model)** | `localOffline` has no persistent network channel; each export is an independent ephemeral session. If a future transport plugin adds a persistent channel, an SPQR-style DH + periodic KEM ratchet is specified in §D.1. |
| **Post-Quantum Hybrid Protection** | **Met** | `X25519 + ML-KEM-768` (`ML-KEM-1024` archive option) and `Ed25519 + ML-DSA-65` on all exports/transfers/manifests; 256-bit symmetric keys at rest. |
| **Downgrade Resistance** | **Met** | `DownGuard` rejects legacy v1, unknown suites, or classical-only suites on all writes and imports; suite ID authenticated in AAD. |
| **Metadata Minimization** | **Met** | Core tables remain metadata-only (`PiiRedactingTimberTree`); exports omit unneeded transient signals; backups excluded (`allowBackup="false"`). |
| **Key Verification** | **Met** | 60-digit Safety Number + 8x8 Dot-Matrix visual fingerprint + QR/file pairing verification. |
| **Secure Deletion (Crypto-Shredding)** | **Met** | Deletes Keystore KEKs, zeroizes memory buffers, wipes wrapped DEKs, SQLCipher DB (`PRAGMA secure_delete=ON`), DataStore, caches, models, and staged exports. |

---

## J. Roadmap, Milestones, Test Strategy & Risk Register

### J.1 Milestones & Acceptance Criteria
1. **M1 — Crypto Core & Registry (`com.synapse.wa.crypto`)**: `CryptoSuite`, `EnvelopeV2`, `AeadService`, `KdfService` (HKDF + Argon2id), `DownGuard`. *AC*: Round-trip + every-field single-bit tamper + downgrade tests pass.
2. **M2 — Hardware Key Hierarchy**: `KeyManager` (StrongBox/TEE/Software detection, per-store DEKs, biometric `CryptoObject` KEK, rotation, crypto-shredding, invalidation recovery). *AC*: Rotation preserves data; invalidation recovers cleanly; shred destroys keys/files.
3. **M3 — Hybrid PQC Layer & `.synapsebak`**: `HybridKem` (`X25519 + ML-KEM-768/1024`), `HybridSigner` (`Ed25519 + ML-DSA-65`), `.synapsebak` export/import, Safety Number pairing, `.sig` model verification. *AC*: NIST ACVP KAT vectors pass; replay & cross-device tamper fail closed.
4. **M4 — App Integration & Crash-Safe Migration**: Wire into SQLCipher DB, DataStore prefs, Style Twin, `ModelManager`, `FlavorCloudStyleProvider`; journaled two-phase migration + forbidden-primitive CI rule. *AC*: Populated v1 migration + kill-at-every-phase tests pass; forbidden scan = 0.
5. **M5 — Monochrome Crypto Status UI & Audit**: `CryptoStatusScreen` + Compose Previews + TalkBack + `FLAG_SECURE` + performance benchmarks + full security audit. *AC*: `MonochromeDesignLintTest`, `ktlintCheck`, `detekt`, `lintLocalOfflineDebug`, and all unit/UI tests pass.

### J.2 Risk Register
- **Overclaiming Risk**: Docs/UI must **never** say "unbreakable", "quantum encryption", "Riemann", or "replaces WhatsApp encryption". Use exact phrasing: *"Hybrid post-quantum: X25519 + ML-KEM-768, Ed25519 + ML-DSA-65, AES-256-GCM (Synapse.WA local data & exports; WhatsApp protocol unchanged)."*
- **R8 Stripping Bouncy Castle PQC**: R8 minification in release builds can strip reflection-loaded JCA/PQC classes (`MLKEM*`, `MLDSA*`). *Mitigation*: Add explicit `proguard-rules.pro` keep rules for `org.bouncycastle.jcajce.provider.**` and `org.bouncycastle.pqc.**`, and verify release APK (`assembleLocalOfflineRelease`) + release unit/instrumentation tests.
- **Bouncy Castle APK Size & Startup**: ~6–8 MB raw JAR; mitigated by R8 shrinking + lazy initialization off main thread (`@IoDispatcher` / `@DefaultDispatcher`).
- **Argon2id Tuning on Mobile**: Excessive memory (`>128 MiB`) causes OOM on 8 GB devices under background pressure. *Mitigation*: Default `64 MiB` (`65536 KiB`, `t=3`, `p=1`), configurable down to `32 MiB` only if `availMem` low, never below `32 MiB`.
