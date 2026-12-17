# Data Model: Post-Quantum Hybrid Cryptography (`001-pqc-crypto-upgrade`)

## 1. Domain & Wire Entities (`com.synapse.wa.crypto`)

### `CryptoSuite` (Enum / Registry)
- `id: Int` (uint16 wire code, e.g., `0x0001`, `0x0002`, `0x0101`, `0x0102`, `0x0201`, `0x0000` legacy sentinel)
- `displayName: String` (e.g., `"Hybrid PQC: X25519 + ML-KEM-768, AES-256-GCM"`)
- `aeadAlgorithm: AeadAlgorithm` (`AES_256_GCM_HKDF`, `XCHACHA20_POLY1305`)
- `kemAlgorithm: KemAlgorithm?` (`XWING_X25519_MLKEM768`, `HYBRID_X25519_MLKEM1024`)
- `sigAlgorithm: SigAlgorithm?` (`HYBRID_ED25519_MLDSA65`)
- `kdfAlgorithm: KdfAlgorithm` (`HKDF_SHA256`, `HKDF_SHA512`, `ARGON2ID_HKDF_SHA512`)
- `securityTier: Int` (minimum write/import floor enforced by `DownGuard`)
- `isDeprecated: Boolean` (`true` for `0x0000`)

### `CryptoEnvelope` (Envelope v2 Binary Format)
- `magic: ByteArray` (4B constant `"SYNV"`)
- `version: Int` (uint16 `2`)
- `suiteId: Int` (uint16 registered `CryptoSuite.id`; rejected if unknown or deprecated)
- `flags: Int` (uint16 bitmask: `0x01` hasKem, `0x02` hasKdfParams, `0x04` hasRecordSalt)
- `keyId: String` (UTF-8, `1..128` bytes; identifies KEK/DEK/recipient identity)
- `kemPayload: ByteArray` (optional; `0..65536` bytes: `ct_X25519(32B) || ct_MLKEM(1088B or 1568B)`)
- `kdfParams: ByteArray` (optional; record salt `16B` or Argon2id `salt(16B) || mKiB(4B) || t(4B) || p(4B)`)
- `nonce: ByteArray` (`12` bytes for AES-GCM, `24` bytes for XChaCha20-Poly1305)
- `ciphertextAndTag: ByteArray` (at least `16` bytes AEAD tag)
- **Constraint**: Full header prefix + caller `context` string MUST be authenticated as AEAD AAD.

### `KeyMetadata` & `ProtectionLevel`
- `storeScope: KeyStoreScope` (`DB`, `PREFS`, `IDENTITY`, `CLOUD_BYO`, `EXPORT_CACHE`)
- `keyId: String` (UUID/short digest, non-empty)
- `keyVersion: Int` (`>= 1`, monotonically incremented on rotation)
- `kekAlias: String` (`synapse_pqc_kek_storage_v{N}` or `synapse_pqc_kek_biometric_v{N}`)
- `protectionLevel: ProtectionLevel` (`STRONGBOX`, `TEE`, `SOFTWARE`, `UNKNOWN`)
- `biometricBound: Boolean`
- `createdAtMs: Long` (`> 0`)
- `rotatedAtMs: Long` (`>= createdAtMs`)
- `nextRotationAtMs: Long` (default `createdAtMs + 90 days`)
- `state: KeyHealthState` (`ACTIVE`, `ROTATING`, `INVALIDATED`, `SHREDDED`, `RECOVERY_REQUIRED`)

### `MigrationJournal`
- `journalId: String` (fixed `"v1_to_v2"`)
- `phase: MigrationPhase` (`IDLE`, `BACKUP_CREATED`, `REWRAPPED_V2`, `VERIFIED`, `LEGACY_CLEANED`, `COMPLETED`, `ROLLED_BACK`)
- `backupDirPath: String?` (atomic staging path under `filesDir/crypto_mig_bak`)
- `backupManifestSha256: String?` (64-char hex digest)
- `updatedAtMs: Long`
- `lastError: String?`

### `DeviceIdentity` & `PairingBundle`
- `deviceKeyId: String` (16-char hex digest of public bundle)
- `x25519PublicKey: ByteArray` (32B)
- `mlKem768PublicKey: ByteArray` (1184B)
- `mlKem1024PublicKey: ByteArray` (1568B)
- `ed25519PublicKey: ByteArray` (32B)
- `mlDsa65PublicKey: ByteArray` (1952B)
- `safetyNumber60: String` (12 groups of 5 digits = 60 digits)
- `fingerprintGrid8x8: Long` (64 bits representing the 8x8 monochrome dot-matrix grid)
- `signatureEd25519: ByteArray` (64B)
- `signatureMlDsa65: ByteArray` (3309B)

### `BackupManifest` & `CryptoAuditEvent`
- `BackupManifest`: `archiveId: String` (UUID), `createdAtMs: Long`, `senderDeviceKeyId: String`, `suiteId: Int`, `includesDatabase: Boolean`, `includesPrefs: Boolean`, `includesStyleTwin: Boolean`, `payloadSha256: String` (64-char hex), `signatureEd25519: ByteArray`, `signatureMlDsa65: ByteArray`.
- `CryptoAuditEvent` (stored in Room / encrypted log, **zero key/plaintext leakage**): `id: Long`, `timestampMs: Long`, `eventType: CryptoEventType` (`KEY_CREATED`, `MIGRATION_PHASE`, `KEY_ROTATED`, `ARCHIVE_EXPORTED`, `ARCHIVE_IMPORTED`, `PAIRING_VERIFIED`, `DOWNGRADE_BLOCKED`, `TAMPER_REJECTED`, `REPLAY_BLOCKED`, `KEY_INVALIDATED`, `SHRED_EXECUTED`), `suiteId: Int?`, `protectionLevel: ProtectionLevel`, `outcome: String`, `detail: String` (strictly non-PII, non-secret).

## 2. Persistence & Room Schema Impact
- `SynapseDatabase` bumps `version = 2 -> 3` with explicit `MIGRATION_2_3` adding:
  - `crypto_audit_events` (`CryptoAuditEventEntity`)
  - `crypto_trusted_peers` (`TrustedPeerEntity` — stores paired peer `deviceKeyId`, `label`, hybrid public keys, `safetyNumber60`, `pairedAtMs`)
  - `crypto_imported_archives` (`ImportedArchiveReplayEntity` — `archiveId` PK, `createdAtMs`, `importedAtMs` for replay rejection)
- `SynapsePreferencesDataStore` (`synapse_prefs`) & `StyleTwinPreferences` (`style_twin_prefs`):
  - Sensitive preference entries (`local_hash_salt`, `user_self_names`, model paths/digests, wrapped DB key blob, wrapped cloud key blob) are sealed via `Envelope v2` under `DEK_PREFS` / `KEK_STORAGE`.
- `filesDir/crypto/`:
  - `dek_store.bin` (Envelope v2 KEK-wrapped DEKs + `KeyMetadata` JSON sealed via `KEK_STORAGE`)
  - `identity_keys.bin` (Envelope v2 `DEK_IDENTITY`-encrypted private keys)
  - `migration_journal.json` (atomic crash-safe journal)
