# Internal Kotlin & Storage Contracts: `com.synapse.wa.crypto`

## 1. Core Crypto Facade (`CryptoService` / `SynapseCryptoFacade`)
Single `@Singleton` Hilt entry point so feature modules never call JCA/BouncyCastle primitives directly:

```kotlin
sealed interface CryptoResult<out T> {
    data class Success<T>(val value: T) : CryptoResult<T>
    data class Failure(val error: CryptoError) : CryptoResult<Nothing>
}

sealed interface CryptoError {
    data class DowngradeRejected(val suiteId: Int, val reason: String) : CryptoError
    data class TamperOrAuthFailed(val context: String) : CryptoError
    data class ReplayDetected(val archiveId: String) : CryptoError
    data class KeyInvalidated(val scope: KeyStoreScope, val recoverable: Boolean) : CryptoError
    data class StorageKeyUnavailable(val reason: String) : CryptoError
    data class SignatureInvalid(val detail: String) : CryptoError
    data class MigrationFailed(val phase: MigrationPhase, val cause: Throwable?) : CryptoError
    data class InvalidInput(val reason: String) : CryptoError
}
```

## 2. `AeadService` & `EnvelopeCodec`
```kotlin
interface AeadService {
    fun seal(
        plaintext: ByteArray,
        key: ByteArray,
        keyId: String,
        context: String,
        suite: CryptoSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
    ): CryptoResult<ByteArray>

    fun open(
        envelopeBytes: ByteArray,
        key: ByteArray,
        expectedContext: String,
    ): CryptoResult<ByteArray>
}
```
- **Contract**: `open()` MUST invoke `DownGuard.requireAllowedForRead(suite)` and authenticate `(headerPrefix || expectedContext.toByteArray(UTF_8))` as AAD before returning plaintext.

## 3. `KeyManager`
```kotlin
interface KeyManager {
    suspend fun status(): CryptoStatusSnapshot
    suspend fun getOrProvisionDatabaseKey(): CryptoResult<ByteArray>
    suspend fun sealPreferenceValue(keyName: String, plaintext: ByteArray): CryptoResult<ByteArray>
    suspend fun unsealPreferenceValue(keyName: String, envelope: ByteArray): CryptoResult<ByteArray>
    suspend fun sealWithBiometricKey(cipher: Cipher, plaintext: ByteArray): CryptoResult<ByteArray>
    suspend fun createBiometricUnlockCipher(): CryptoResult<Cipher>
    suspend fun rotateAllKeys(): CryptoResult<KeyRotationSummary>
    suspend fun recoverInvalidatedBiometricKey(): CryptoResult<Unit>
    suspend fun cryptoShredAllData(): CryptoResult<Unit>
}
```

## 4. `HybridKem` & `HybridSigner`
```kotlin
interface HybridKem {
    fun generateKeyPair(variant: KemVariant = KemVariant.X25519_MLKEM768): HybridKemKeyPair
    fun encapsulate(recipientPublic: HybridKemPublicKey): CryptoResult<HybridEncapsulation>
    fun decapsulate(recipientSecret: HybridKemSecretKey, encapsulation: ByteArray, variant: KemVariant): CryptoResult<ByteArray>
}

interface HybridSigner {
    fun generateKeyPair(): HybridSigningKeyPair
    fun sign(secretKey: HybridSigningSecretKey, message: ByteArray, domain: String): CryptoResult<HybridSignature>
    fun verify(publicKey: HybridSigningPublicKey, message: ByteArray, signature: HybridSignature, domain: String): Boolean
}
```
- **Combiner Invariant**: `encapsulate`/`decapsulate` MUST bind `ss_PQ`, `ss_T`, `ct_PQ`, `ct_T`, `pk_PQ`, and `pk_T` into the final KDF output.

## 5. `ArchiveManager` (`.synapsebak` & `.synapsepair`)
- `exportArchive(outputUri: Uri, mode: ArchiveEncryptionMode, options: ArchiveScopeOptions): CryptoResult<BackupManifest>`
- `importArchive(inputUri: Uri, mode: ArchiveDecryptionMode): CryptoResult<ArchiveImportSummary>`
- `exportPairingBundle(): CryptoResult<PairingBundle>`
- `verifyAndTrustPeer(bundleBytes: ByteArray, peerLabel: String): CryptoResult<TrustedPeerSummary>`

## 6. `CryptoMigrationCoordinator`
- `runMigrationIfNeeded(): CryptoResult<MigrationReport>`
- Idempotent, journaled (`BACKUP_CREATED -> REWRAPPED_V2 -> VERIFIED -> LEGACY_CLEANED -> COMPLETED`), with automatic rollback on pre-verification failure and cleanup of legacy v1/RSA Keystore aliases.
