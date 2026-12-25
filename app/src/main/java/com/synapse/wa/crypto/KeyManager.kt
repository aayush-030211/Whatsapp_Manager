package com.synapse.wa.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.prefs.PrefsDataStoreRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hardware-backed Keystore abstraction for KEK provisioning, security-level detection,
 * Envelope v2 DEK wrapping, and biometric `CryptoObject` cipher creation.
 */
interface KekBackend {
    /** Returns the [ProtectionLevel] of [alias], provisioning it if absent. */
    fun ensureStorageKek(alias: String): CryptoResult<ProtectionLevel>

    /** Ensures a biometric-bound AES-256-GCM KEK exists at [alias]. */
    fun ensureBiometricKek(alias: String): CryptoResult<ProtectionLevel>

    /** Creates an initialized `ENCRYPT_MODE` [Cipher] for `BiometricPrompt.CryptoObject`. */
    fun createBiometricEncryptCipher(alias: String): CryptoResult<Cipher>

    /** Creates an initialized `DECRYPT_MODE` [Cipher] for `BiometricPrompt.CryptoObject`. */
    fun createBiometricDecryptCipher(
        alias: String,
        iv: ByteArray,
    ): CryptoResult<Cipher>

    /** Wraps [plaintext] under [alias] into an Envelope v2 binary payload with [context] AAD. */
    fun wrapWithStorageKek(
        alias: String,
        keyId: String,
        context: String,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray>

    /** Unwraps an Envelope v2 [envelopeBytes] payload using [alias] and [expectedContext] AAD. */
    fun unwrapWithStorageKek(
        alias: String,
        expectedContext: String,
        envelopeBytes: ByteArray,
    ): CryptoResult<ByteArray>

    /** Seals [plaintext] using an already-unlocked biometric [cipher] into Envelope v2 format. */
    fun sealWithUnlockedCipher(
        cipher: Cipher,
        keyId: String,
        context: String,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray>

    /** Unseals an Envelope v2 [envelopeBytes] payload using an already-unlocked biometric [cipher]. */
    fun unsealWithUnlockedCipher(
        cipher: Cipher,
        expectedContext: String,
        envelopeBytes: ByteArray,
    ): CryptoResult<ByteArray>

    /** Extracts the 12-byte IV from a biometric-sealed Envelope v2 payload prior to prompt unlock. */
    fun extractEnvelopeNonce(envelopeBytes: ByteArray): CryptoResult<ByteArray>

    /** Returns `true` if [alias] currently exists in the backing Keystore. */
    fun hasAlias(alias: String): Boolean

    /** Deletes [alias] from the backing Keystore if present. */
    fun deleteAlias(alias: String): Boolean

    /** Lists all aliases currently present in the backing Keystore. */
    fun listAliases(): List<String>

    /** Returns the detected [ProtectionLevel] of an existing [alias]. */
    fun getProtectionLevel(alias: String): ProtectionLevel

    /** Returns `true` if [alias] is a legacy asymmetric RSA entry requiring cleanup. */
    fun isLegacyRsaAlias(alias: String): Boolean
}

/**
 * Production [KekBackend] using `AndroidKeyStore` with StrongBox-first provisioning,
 * TEE/Software fallback, `KeyInfo.securityLevel` reporting, and `BiometricPrompt` `CryptoObject` support.
 */
@Singleton
class AndroidKeystoreKekBackend
    @Inject
    constructor() : KekBackend {
        override fun ensureStorageKek(alias: String): CryptoResult<ProtectionLevel> =
            runCatching {
                val ks = loadKeystore()
                val existing = ks.getKey(alias, null) as? SecretKey
                if (existing != null) {
                    return@runCatching CryptoResult.Success(detectProtectionLevel(existing))
                }
                val generated = generateStorageKeyStrongBoxFirst(alias)
                CryptoResult.Success(detectProtectionLevel(generated))
            }.getOrElse { err ->
                CryptoResult.Failure(
                    CryptoError.StorageKeyUnavailable(
                        "Unable to provision storage KEK ($alias): ${err.message ?: err.javaClass.simpleName}",
                    ),
                )
            }

        override fun ensureBiometricKek(alias: String): CryptoResult<ProtectionLevel> =
            runCatching {
                val ks = loadKeystore()
                val existing = ks.getKey(alias, null) as? SecretKey
                if (existing != null) {
                    return@runCatching CryptoResult.Success(detectProtectionLevel(existing))
                }
                val generated = generateBiometricKey(alias)
                CryptoResult.Success(detectProtectionLevel(generated))
            }.getOrElse { err ->
                if (err is KeyPermanentlyInvalidatedException) {
                    CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
                } else {
                    CryptoResult.Failure(
                        CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                    )
                }
            }

        override fun createBiometricEncryptCipher(alias: String): CryptoResult<Cipher> =
            runCatching {
                val ensure = ensureBiometricKek(alias)
                if (ensure is CryptoResult.Failure) return ensure
                val ks = loadKeystore()
                val key =
                    ks.getKey(alias, null) as? SecretKey
                        ?: return CryptoResult.Failure(
                            CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                        )
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                CryptoResult.Success(cipher)
            }.getOrElse { err ->
                if (err is KeyPermanentlyInvalidatedException) {
                    CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
                } else {
                    CryptoResult.Failure(
                        CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                    )
                }
            }

        override fun createBiometricDecryptCipher(
            alias: String,
            iv: ByteArray,
        ): CryptoResult<Cipher> =
            runCatching {
                val ks = loadKeystore()
                val key =
                    ks.getKey(alias, null) as? SecretKey
                        ?: return CryptoResult.Failure(
                            CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                        )
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                CryptoResult.Success(cipher)
            }.getOrElse { err ->
                if (err is KeyPermanentlyInvalidatedException) {
                    CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
                } else {
                    CryptoResult.Failure(
                        CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                    )
                }
            }

        override fun wrapWithStorageKek(
            alias: String,
            keyId: String,
            context: String,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> {
            val ensure = ensureStorageKek(alias)
            if (ensure is CryptoResult.Failure) return ensure
            return runCatching {
                val ks = loadKeystore()
                val key =
                    ks.getKey(alias, null) as? SecretKey
                        ?: return CryptoResult.Failure(
                            CryptoError.StorageKeyUnavailable("Storage KEK missing: $alias"),
                        )
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                sealWithInitializedCipher(cipher, keyId, context, plaintext)
            }.getOrElse { err ->
                CryptoResult.Failure(
                    CryptoError.StorageKeyUnavailable(
                        "Failed to wrap DEK under $alias: ${err.message ?: err.javaClass.simpleName}",
                    ),
                )
            }
        }

        override fun unwrapWithStorageKek(
            alias: String,
            expectedContext: String,
            envelopeBytes: ByteArray,
        ): CryptoResult<ByteArray> {
            val decodedRes = EnvelopeCodec.decode(envelopeBytes)
            if (decodedRes is CryptoResult.Failure) return decodedRes
            val decoded = (decodedRes as CryptoResult.Success).value
            if (decoded.suite != CryptoSuite.LOCAL_AES256GCM_HKDF) {
                return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(
                        decoded.suite.id,
                        "Unexpected suite ${decoded.suite.name} for storage KEK unwrap",
                    ),
                )
            }
            return runCatching {
                val ks = loadKeystore()
                val key =
                    ks.getKey(alias, null) as? SecretKey
                        ?: return CryptoResult.Failure(
                            CryptoError.StorageKeyUnavailable("Storage KEK unavailable: $alias"),
                        )
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(GCM_TAG_BITS, decoded.envelope.nonce),
                )
                val aad = EnvelopeCodec.buildAad(decoded.headerPrefix, expectedContext)
                cipher.updateAAD(aad)
                val plaintext = cipher.doFinal(decoded.envelope.ciphertextAndTag)
                CryptoResult.Success(plaintext)
            }.getOrElse { err ->
                if (err is KeyPermanentlyInvalidatedException) {
                    CryptoResult.Failure(CryptoError.StorageKeyUnavailable("Storage KEK invalidated: $alias"))
                } else {
                    CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
                }
            }
        }

        override fun sealWithUnlockedCipher(
            cipher: Cipher,
            keyId: String,
            context: String,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> =
            runCatching {
                sealWithInitializedCipher(cipher, keyId, context, plaintext)
            }.getOrElse { err ->
                if (err is KeyPermanentlyInvalidatedException) {
                    CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
                } else {
                    CryptoResult.Failure(CryptoError.TamperOrAuthFailed(context))
                }
            }

        override fun unsealWithUnlockedCipher(
            cipher: Cipher,
            expectedContext: String,
            envelopeBytes: ByteArray,
        ): CryptoResult<ByteArray> {
            val decodedRes = EnvelopeCodec.decode(envelopeBytes)
            if (decodedRes is CryptoResult.Failure) return decodedRes
            val decoded = (decodedRes as CryptoResult.Success).value
            return runCatching {
                val aad = EnvelopeCodec.buildAad(decoded.headerPrefix, expectedContext)
                cipher.updateAAD(aad)
                CryptoResult.Success(cipher.doFinal(decoded.envelope.ciphertextAndTag))
            }.getOrElse {
                CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
            }
        }

        override fun extractEnvelopeNonce(envelopeBytes: ByteArray): CryptoResult<ByteArray> {
            val decodedRes = EnvelopeCodec.decode(envelopeBytes)
            if (decodedRes is CryptoResult.Failure) return decodedRes
            return CryptoResult.Success((decodedRes as CryptoResult.Success).value.envelope.nonce.copyOf())
        }

        override fun hasAlias(alias: String): Boolean =
            runCatching { loadKeystore().containsAlias(alias) }.getOrDefault(false)

        override fun deleteAlias(alias: String): Boolean =
            runCatching {
                val ks = loadKeystore()
                if (ks.containsAlias(alias)) {
                    ks.deleteEntry(alias)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

        override fun listAliases(): List<String> =
            runCatching {
                val ks = loadKeystore()
                ks.aliases().toList()
            }.getOrDefault(emptyList())

        override fun getProtectionLevel(alias: String): ProtectionLevel =
            runCatching {
                val ks = loadKeystore()
                val key = ks.getKey(alias, null) as? SecretKey ?: return@runCatching ProtectionLevel.UNKNOWN
                detectProtectionLevel(key)
            }.getOrDefault(ProtectionLevel.UNKNOWN)

        override fun isLegacyRsaAlias(alias: String): Boolean {
            if (alias.startsWith("synapse_rsa_", ignoreCase = true)) return true
            return runCatching {
                val ks = loadKeystore()
                val cert = ks.getCertificate(alias) ?: return@runCatching false
                cert.publicKey?.algorithm.equals("RSA", ignoreCase = true)
            }.getOrDefault(false)
        }

        private fun sealWithInitializedCipher(
            cipher: Cipher,
            keyId: String,
            context: String,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> {
            val keyIdBytes = keyId.toByteArray(StandardCharsets.UTF_8)
            val suite = CryptoSuite.LOCAL_AES256GCM_HKDF
            val headerPrefix =
                EnvelopeCodec.buildHeaderPrefix(
                    suiteId = suite.id,
                    flags = 0,
                    keyIdBytes = keyIdBytes,
                    kemPayload = ByteArray(0),
                    kdfParams = ByteArray(0),
                )
            val aad = EnvelopeCodec.buildAad(headerPrefix, context)
            cipher.updateAAD(aad)
            val ciphertextAndTag = cipher.doFinal(plaintext)
            val iv = cipher.iv
            val envelope =
                CryptoEnvelope(
                    magic = EnvelopeCodec.MAGIC_BYTES.copyOf(),
                    version = EnvelopeCodec.VERSION_V2,
                    suiteId = suite.id,
                    flags = 0,
                    keyId = keyId,
                    kemPayload = ByteArray(0),
                    kdfParams = ByteArray(0),
                    nonce = iv,
                    ciphertextAndTag = ciphertextAndTag,
                )
            return EnvelopeCodec.encode(envelope)
        }

        private fun loadKeystore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        private fun generateStorageKeyStrongBoxFirst(alias: String): SecretKey {
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val strongBoxSpec = buildStorageSpec(alias, useStrongBox = true)
            return try {
                keyGen.init(strongBoxSpec)
                keyGen.generateKey()
            } catch (_: StrongBoxUnavailableException) {
                keyGen.init(buildStorageSpec(alias, useStrongBox = false))
                keyGen.generateKey()
            } catch (err: ProviderException) {
                if (isStrongBoxUnavailable(err)) {
                    keyGen.init(buildStorageSpec(alias, useStrongBox = false))
                    keyGen.generateKey()
                } else {
                    throw err
                }
            }
        }

        private fun generateBiometricKey(alias: String): SecretKey {
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val builder =
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(
                        0,
                        KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                    )
                    .setInvalidatedByBiometricEnrollment(true)
            keyGen.init(builder.build())
            return keyGen.generateKey()
        }

        private fun buildStorageSpec(
            alias: String,
            useStrongBox: Boolean,
        ): KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .apply {
                    if (useStrongBox) {
                        setIsStrongBoxBacked(true)
                    }
                }
                .build()

        private fun detectProtectionLevel(key: SecretKey): ProtectionLevel =
            runCatching {
                val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
                val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> ProtectionLevel.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> ProtectionLevel.TEE
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> ProtectionLevel.SOFTWARE
                    else -> ProtectionLevel.UNKNOWN
                }
            }.getOrDefault(ProtectionLevel.UNKNOWN)

        private fun isStrongBoxUnavailable(err: Throwable): Boolean {
            var cur: Throwable? = err
            while (cur != null) {
                if (cur is StrongBoxUnavailableException) return true
                if (cur.message?.contains("StrongBox", ignoreCase = true) == true) return true
                cur = cur.cause
            }
            return false
        }

        companion object {
            const val ANDROID_KEYSTORE = "AndroidKeyStore"
            private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
            private const val GCM_TAG_BITS = 128
        }
    }

/**
 * Full device hybrid PQC identity key material; call [zeroize] immediately after use.
 */
data class DeviceIdentityKeyBundle(
    val identity: DeviceIdentity,
    val x25519PrivateKey: ByteArray,
    val mlKem768PrivateKey: ByteArray,
    val mlKem1024PrivateKey: ByteArray,
    val ed25519PrivateKey: ByteArray,
    val mlDsa65PrivateKey: ByteArray,
) {
    /** Extracts a [HybridKemSecretKey] for [variant] sharing the device's X25519 key. */
    fun toKemSecretKey(variant: KemVariant): HybridKemSecretKey =
        when (variant) {
            KemVariant.X25519_MLKEM768 ->
                HybridKemSecretKey(
                    variant = KemVariant.X25519_MLKEM768,
                    x25519PrivateKey = x25519PrivateKey.copyOf(),
                    x25519PublicKey = identity.x25519PublicKey.copyOf(),
                    mlKemPrivateKey = mlKem768PrivateKey.copyOf(),
                    mlKemPublicKey = identity.mlKem768PublicKey.copyOf(),
                )

            KemVariant.X25519_MLKEM1024 ->
                HybridKemSecretKey(
                    variant = KemVariant.X25519_MLKEM1024,
                    x25519PrivateKey = x25519PrivateKey.copyOf(),
                    x25519PublicKey = identity.x25519PublicKey.copyOf(),
                    mlKemPrivateKey = mlKem1024PrivateKey.copyOf(),
                    mlKemPublicKey = identity.mlKem1024PublicKey.copyOf(),
                )
        }

    /** Extracts a [HybridSigningSecretKey] (`Ed25519 + ML-DSA-65`). */
    fun toSigningSecretKey(): HybridSigningSecretKey =
        HybridSigningSecretKey(
            ed25519PrivateKey = ed25519PrivateKey.copyOf(),
            mlDsa65PrivateKey = mlDsa65PrivateKey.copyOf(),
        )

    /** Overwrites all private key material in memory with zeros. */
    fun zeroize() {
        x25519PrivateKey.fill(0)
        mlKem768PrivateKey.fill(0)
        mlKem1024PrivateKey.fill(0)
        ed25519PrivateKey.fill(0)
        mlDsa65PrivateKey.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentityKeyBundle) return false
        return identity == other.identity &&
            x25519PrivateKey.contentEquals(other.x25519PrivateKey) &&
            mlKem768PrivateKey.contentEquals(other.mlKem768PrivateKey) &&
            mlKem1024PrivateKey.contentEquals(other.mlKem1024PrivateKey) &&
            ed25519PrivateKey.contentEquals(other.ed25519PrivateKey) &&
            mlDsa65PrivateKey.contentEquals(other.mlDsa65PrivateKey)
    }

    override fun hashCode(): Int {
        var result = identity.hashCode()
        result = 31 * result + x25519PrivateKey.contentHashCode()
        result = 31 * result + mlKem768PrivateKey.contentHashCode()
        result = 31 * result + mlKem1024PrivateKey.contentHashCode()
        result = 31 * result + ed25519PrivateKey.contentHashCode()
        result = 31 * result + mlDsa65PrivateKey.contentHashCode()
        return result
    }
}

/**
 * Contract managing the hardware-rooted Keystore KEKs, per-store 256-bit DEKs,
 * biometric `CryptoObject` protection, live key rotation, invalidation recovery, and crypto-shredding.
 */
interface KeyManager {
    /** Returns the consolidated security posture snapshot. */
    suspend fun status(): CryptoStatusSnapshot

    /** Returns a copy of the 32-byte SQLCipher database DEK, provisioning on fresh installs. */
    suspend fun getOrProvisionDatabaseKey(): CryptoResult<ByteArray>

    /** Seals a preference value under `DEK_PREFS` using Envelope v2 and key-scoped AAD. */
    suspend fun sealPreferenceValue(
        keyName: String,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray>

    /** Unseals a preference value sealed under `DEK_PREFS` verifying key-scoped AAD. */
    suspend fun unsealPreferenceValue(
        keyName: String,
        envelope: ByteArray,
    ): CryptoResult<ByteArray>

    /** Seals [plaintext] with an unlocked `BiometricPrompt.CryptoObject` [cipher]. */
    suspend fun sealWithBiometricKey(
        cipher: Cipher,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray>

    /** Creates an initialized [Cipher] bound to `KEK_BIOMETRIC` for `BiometricPrompt.CryptoObject`. */
    suspend fun createBiometricUnlockCipher(): CryptoResult<Cipher>

    /** Rotates `KEK_STORAGE` and `DEK_DB` live (`PRAGMA rekey` / `changePassword`), re-wrapping all DEKs. */
    suspend fun rotateAllKeys(): CryptoResult<KeyRotationSummary>

    /** Re-provisions `KEK_BIOMETRIC` after `KeyPermanentlyInvalidatedException` without touching `DEK_DB`. */
    suspend fun recoverInvalidatedBiometricKey(): CryptoResult<Unit>

    /** Irreversibly destroys all Keystore KEKs, memory DEKs, DB, DataStore, models, and crypto files. */
    suspend fun cryptoShredAllData(): CryptoResult<Unit>

    /** Seals [plaintext] under the DEK belonging to [scope] with Envelope v2 and [context] AAD. */
    suspend fun sealForScope(
        scope: KeyStoreScope,
        context: String,
        plaintext: ByteArray,
        suite: CryptoSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
    ): CryptoResult<ByteArray>

    /** Unseals an Envelope v2 [envelope] under the DEK belonging to [scope] and [expectedContext] AAD. */
    suspend fun unsealForScope(
        scope: KeyStoreScope,
        expectedContext: String,
        envelope: ByteArray,
    ): CryptoResult<ByteArray>

    /** Unseals a biometric-protected Envelope v2 payload using an unlocked [cipher]. */
    suspend fun unsealWithBiometricKey(
        cipher: Cipher,
        envelope: ByteArray,
    ): CryptoResult<ByteArray>

    /** Returns the device's public + private hybrid identity bundle (caller must call `.zeroize()`). */
    suspend fun getOrProvisionIdentityKeys(): CryptoResult<DeviceIdentityKeyBundle>

    /** Returns the device's public hybrid identity and deterministic 60-digit safety number / 8x8 grid. */
    suspend fun getDeviceIdentity(): CryptoResult<DeviceIdentity>

    /** Synchronous lock-safe database DEK accessor for `SupportOpenHelperFactory` initialization. */
    fun getOrProvisionDatabaseKeyBlocking(): CryptoResult<ByteArray>
}

/**
 * Default [KeyManager] managing `KEK_STORAGE` (StrongBox -> TEE), `KEK_BIOMETRIC`,
 * per-store 256-bit DEKs in `filesDir/crypto/dek_store.bin`, and `DeviceIdentity` keys in
 * `filesDir/crypto/identity_keys.bin`.
 */
@Singleton
@Suppress("TooManyFunctions")
class DefaultKeyManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val kekBackend: KekBackend,
        private val aeadService: AeadService,
        private val kdfService: KdfService,
        private val hybridKem: HybridKem,
        private val hybridSigner: HybridSigner,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) : KeyManager {
        private val lock = Any()
        private val secureRandom = SecureRandom()
        private val storeCodec = DekStoreCodec(context, kekBackend)
        private val rotationExecutor =
            KeyRotationExecutor(
                kekBackend = kekBackend,
                storeCodec = storeCodec,
                timeProvider = timeProvider,
                secureRandom = secureRandom,
            )
        private val identityHelper =
            IdentityProvisioningHelper(
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                kdfService = kdfService,
                storeCodec = storeCodec,
            )
        private val auditDispatcher = KeyAuditDispatcher(timeProvider)

        private var loadedStore: DekStoreState? = null

        @Volatile
        private var recoveryState: KeyRecoveryState = KeyRecoveryState.HEALTHY

        @Volatile
        private var healthState: KeyHealthState = KeyHealthState.ACTIVE

        @Volatile
        private var migrationPhase: MigrationPhase = MigrationPhase.IDLE

        @Volatile
        private var cachedIdentity: DeviceIdentity? = null

        @Volatile
        private var databaseRekeyHook: ((ByteArray) -> Boolean)? = null

        @Volatile
        private var prefsResealHook: (suspend () -> Unit)? = null

        /** Registers the live SQLCipher `changePassword(ByteArray)` rekey hook. */
        fun registerDatabaseRekeyHook(hook: (ByteArray) -> Boolean) {
            databaseRekeyHook = hook
        }

        /** Registers an optional DataStore re-sealing hook invoked after `DEK_PREFS` rotation. */
        fun registerPrefsResealHook(hook: suspend () -> Unit) {
            prefsResealHook = hook
        }

        /** Updates the tracked migration phase surfaced in [CryptoStatusSnapshot]. */
        fun updateMigrationPhase(phase: MigrationPhase) {
            migrationPhase = phase
        }

        /** Attaches a sink for audit events and replays any events emitted before DB initialization. */
        fun attachAuditListener(listener: (CryptoAuditEvent) -> Unit) = auditDispatcher.attach(listener)

        /** Zeroizes all cached in-memory DEKs without deleting persistent files. */
        fun clearCachedKeys() {
            synchronized(lock) {
                loadedStore?.zeroize()
                loadedStore = null
            }
        }

        override suspend fun status(): CryptoStatusSnapshot =
            withContext(dispatchers.io) {
                if (healthState == KeyHealthState.SHREDDED) {
                    return@withContext shreddedStatusSnapshot()
                }
                val store = (ensureStoreLoaded(allowFreshProvision = false) as? CryptoResult.Success)?.value
                val identity = (getDeviceIdentity() as? CryptoResult.Success)?.value
                val dbMeta = store?.metadata?.get(KeyStoreScope.DB)
                val nowMs = timeProvider.nowMs()
                val ageDays =
                    if (dbMeta != null && dbMeta.rotatedAtMs > 0L && nowMs >= dbMeta.rotatedAtMs) {
                        ((nowMs - dbMeta.rotatedAtMs) / MILLIS_PER_DAY).toInt()
                    } else {
                        0
                    }
                CryptoStatusSnapshot(
                    activeLocalSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
                    activeArchiveSuite = CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM,
                    signingSuiteLabel = "ED25519 + ML-DSA-65",
                    protectionLevel = dbMeta?.protectionLevel ?: kekBackend.getProtectionLevel(currentStorageAlias()),
                    keyVersion = store?.keyVersion ?: 1,
                    createdAtMs = dbMeta?.createdAtMs ?: 0L,
                    rotatedAtMs = dbMeta?.rotatedAtMs ?: 0L,
                    nextRotationAtMs = dbMeta?.nextRotationAtMs ?: 0L,
                    keyAgeDays = ageDays,
                    rotationIntervalDays = CryptoStatusSnapshot.DEFAULT_ROTATION_DAYS,
                    keyHealthState = healthState,
                    recoveryState = recoveryState,
                    migrationPhase = migrationPhase,
                    deviceKeyId = identity?.deviceKeyId,
                    safetyNumber60 = identity?.safetyNumber60,
                    fingerprintGrid8x8 = identity?.fingerprintGrid8x8,
                    trustedPeersCount = 0,
                    keyMetadataByScope = store?.metadata ?: emptyMap(),
                )
            }

        private fun shreddedStatusSnapshot(): CryptoStatusSnapshot =
            CryptoStatusSnapshot(
                activeLocalSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
                activeArchiveSuite = CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM,
                signingSuiteLabel = "ED25519 + ML-DSA-65",
                protectionLevel = ProtectionLevel.UNKNOWN,
                keyVersion = 1,
                createdAtMs = 0L,
                rotatedAtMs = 0L,
                nextRotationAtMs = 0L,
                keyAgeDays = 0,
                rotationIntervalDays = CryptoStatusSnapshot.DEFAULT_ROTATION_DAYS,
                keyHealthState = KeyHealthState.SHREDDED,
                recoveryState = recoveryState,
                migrationPhase = migrationPhase,
                deviceKeyId = null,
                safetyNumber60 = null,
                fingerprintGrid8x8 = null,
                trustedPeersCount = 0,
                keyMetadataByScope = emptyMap(),
            )

        override suspend fun getOrProvisionDatabaseKey(): CryptoResult<ByteArray> =
            withContext(dispatchers.io) { getOrProvisionDatabaseKeyBlocking() }

        override fun getOrProvisionDatabaseKeyBlocking(): CryptoResult<ByteArray> =
            synchronized(lock) {
                val res = ensureStoreLoadedLocked(allowFreshProvision = true)
                if (res is CryptoResult.Failure) return res
                val dek = (res as CryptoResult.Success).value.deks[KeyStoreScope.DB]
                if (dek == null) {
                    CryptoResult.Failure(CryptoError.StorageKeyUnavailable("DB DEK missing from store"))
                } else {
                    CryptoResult.Success(dek.copyOf())
                }
            }

        override suspend fun sealPreferenceValue(
            keyName: String,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> {
            if (keyName.isBlank()) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Preference keyName must not be blank"))
            }
            return sealForScope(KeyStoreScope.PREFS, "prefs:$keyName:v2", plaintext)
        }

        override suspend fun unsealPreferenceValue(
            keyName: String,
            envelope: ByteArray,
        ): CryptoResult<ByteArray> {
            if (keyName.isBlank()) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Preference keyName must not be blank"))
            }
            return unsealForScope(KeyStoreScope.PREFS, "prefs:$keyName:v2", envelope)
        }

        override suspend fun sealWithBiometricKey(
            cipher: Cipher,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> =
            withContext(dispatchers.io) {
                val res =
                    kekBackend.sealWithUnlockedCipher(cipher, BIOMETRIC_KEK_ALIAS, BIOMETRIC_CONTEXT, plaintext)
                if (res is CryptoResult.Failure && res.error is CryptoError.KeyInvalidated) {
                    markBiometricInvalidated()
                }
                res
            }

        override suspend fun unsealWithBiometricKey(
            cipher: Cipher,
            envelope: ByteArray,
        ): CryptoResult<ByteArray> =
            withContext(dispatchers.io) {
                val res = kekBackend.unsealWithUnlockedCipher(cipher, BIOMETRIC_CONTEXT, envelope)
                if (res is CryptoResult.Failure && res.error is CryptoError.TamperOrAuthFailed) {
                    emitAudit(
                        CryptoEventType.TAMPER_REJECTED,
                        kekBackend.getProtectionLevel(BIOMETRIC_KEK_ALIAS),
                        "REJECTED",
                        "Biometric envelope auth failed",
                    )
                }
                res
            }

        override suspend fun createBiometricUnlockCipher(): CryptoResult<Cipher> =
            withContext(dispatchers.io) {
                val res = kekBackend.createBiometricEncryptCipher(BIOMETRIC_KEK_ALIAS)
                if (res is CryptoResult.Failure && res.error is CryptoError.KeyInvalidated) {
                    markBiometricInvalidated()
                }
                res
            }

        /** Creates a biometric `DECRYPT_MODE` [Cipher] bound to [envelope]'s IV for `BiometricPrompt.CryptoObject`. */
        suspend fun createBiometricDecryptCipherFor(envelope: ByteArray): CryptoResult<Cipher> =
            withContext(dispatchers.io) {
                val ivRes = kekBackend.extractEnvelopeNonce(envelope)
                if (ivRes is CryptoResult.Failure) return@withContext ivRes
                val iv = (ivRes as CryptoResult.Success).value
                val res = kekBackend.createBiometricDecryptCipher(BIOMETRIC_KEK_ALIAS, iv)
                if (res is CryptoResult.Failure && res.error is CryptoError.KeyInvalidated) {
                    recoveryState = KeyRecoveryState.BIOMETRIC_KEY_INVALIDATED
                }
                res
            }

        override suspend fun sealForScope(
            scope: KeyStoreScope,
            context: String,
            plaintext: ByteArray,
            suite: CryptoSuite,
        ): CryptoResult<ByteArray> =
            withContext(dispatchers.io) {
                val storeRes = ensureStoreLoaded(allowFreshProvision = true)
                if (storeRes is CryptoResult.Failure) return@withContext storeRes
                val store = (storeRes as CryptoResult.Success).value
                val dek =
                    synchronized(lock) { loadedStore?.deks?.get(scope)?.copyOf() }
                        ?: store.deks[scope]?.copyOf()
                        ?: return@withContext CryptoResult.Failure(
                            CryptoError.StorageKeyUnavailable("DEK missing for $scope"),
                        )
                val keyId = store.metadata[scope]?.keyId ?: "${scope.name.lowercase()}_v${store.keyVersion}"
                try {
                    aeadService.seal(plaintext, dek, keyId, context, suite)
                } finally {
                    dek.fill(0)
                }
            }

        override suspend fun unsealForScope(
            scope: KeyStoreScope,
            expectedContext: String,
            envelope: ByteArray,
        ): CryptoResult<ByteArray> =
            withContext(dispatchers.io) {
                val storeRes = ensureStoreLoaded(allowFreshProvision = true)
                if (storeRes is CryptoResult.Failure) return@withContext storeRes
                val dek =
                    synchronized(lock) { loadedStore?.deks?.get(scope)?.copyOf() }
                        ?: return@withContext CryptoResult.Failure(
                            CryptoError.StorageKeyUnavailable("DEK missing for $scope"),
                        )
                try {
                    val opened = aeadService.open(envelope, dek, expectedContext)
                    if (opened is CryptoResult.Failure) {
                        logUnsealFailure(opened.error, expectedContext)
                    }
                    opened
                } finally {
                    dek.fill(0)
                }
            }

        override suspend fun rotateAllKeys(): CryptoResult<KeyRotationSummary> =
            withContext(dispatchers.io) {
                val res = synchronized(lock) { rotateAllKeysLocked() }
                if (res is CryptoResult.Success) {
                    runCatching { prefsResealHook?.invoke() }
                }
                res
            }

        override suspend fun recoverInvalidatedBiometricKey(): CryptoResult<Unit> =
            withContext(dispatchers.io) {
                kekBackend.deleteAlias(BIOMETRIC_KEK_ALIAS)
                val ensureRes = kekBackend.ensureBiometricKek(BIOMETRIC_KEK_ALIAS)
                if (ensureRes is CryptoResult.Failure) return@withContext ensureRes
                val level = (ensureRes as CryptoResult.Success).value
                synchronized(lock) {
                    loadedStore?.let { current ->
                        val updatedMeta =
                            current.metadata.mapValues { (_, meta) ->
                                if (meta.biometricBound) {
                                    meta.copy(protectionLevel = level, state = KeyHealthState.ACTIVE)
                                } else {
                                    meta
                                }
                            }
                        loadedStore = current.copy(metadata = updatedMeta)
                    }
                    recoveryState = KeyRecoveryState.HEALTHY
                    if (healthState == KeyHealthState.INVALIDATED) {
                        healthState = KeyHealthState.ACTIVE
                    }
                }
                emitAudit(CryptoEventType.KEY_CREATED, level, "RECOVERED", "Re-provisioned KEK_BIOMETRIC")
                CryptoResult.Success(Unit)
            }

        override suspend fun cryptoShredAllData(): CryptoResult<Unit> =
            withContext(dispatchers.io) {
                synchronized(lock) {
                    loadedStore?.zeroize()
                    loadedStore = null
                    cachedIdentity = null
                    healthState = KeyHealthState.SHREDDED
                }
                purgeKeystoreEntries()
                PrefsDataStoreRegistry.clearAllUnder(context.filesDir)
                storeCodec.shredAllPersistentFiles()
                emitAudit(
                    CryptoEventType.SHRED_EXECUTED,
                    ProtectionLevel.UNKNOWN,
                    "SHREDDED",
                    "All Keystore KEKs, DEKs, DB, DataStore, and models wiped",
                )
                CryptoResult.Success(Unit)
            }

        override suspend fun getOrProvisionIdentityKeys(): CryptoResult<DeviceIdentityKeyBundle> =
            withContext(dispatchers.io) {
                if (healthState == KeyHealthState.SHREDDED) {
                    return@withContext CryptoResult.Failure(
                        CryptoError.StorageKeyUnavailable("Keys have been crypto-shredded"),
                    )
                }
                val idFile = storeCodec.identityKeysFile()
                if (idFile.exists()) {
                    val opened = unsealForScope(KeyStoreScope.IDENTITY, IDENTITY_CONTEXT, idFile.readBytes())
                    if (opened is CryptoResult.Failure) return@withContext opened
                    val plain = (opened as CryptoResult.Success).value
                    return@withContext try {
                        val parsed = storeCodec.decodeIdentityBundle(plain)
                        if (parsed is CryptoResult.Success) cachedIdentity = parsed.value.identity
                        parsed
                    } finally {
                        plain.fill(0)
                    }
                }
                provisionIdentityBundle(idFile)
            }

        override suspend fun getDeviceIdentity(): CryptoResult<DeviceIdentity> {
            cachedIdentity?.let { return CryptoResult.Success(it) }
            val res = getOrProvisionIdentityKeys()
            if (res is CryptoResult.Failure) return res
            val bundle = (res as CryptoResult.Success).value
            val id = bundle.identity
            bundle.zeroize()
            return CryptoResult.Success(id)
        }

        /** Provisions `dek_store.bin` from unwrapped v1 keys during crash-safe migration. */
        internal fun provisionFromMigratedKeys(
            dekDb: ByteArray,
            dekCloudByo: ByteArray?,
        ): CryptoResult<ProtectionLevel> =
            synchronized(lock) {
                val res = rotationExecutor.provisionStore(dekDb = dekDb, dekCloudByo = dekCloudByo)
                when (res) {
                    is CryptoResult.Success -> {
                        val (state, level) = res.value
                        loadedStore?.zeroize()
                        loadedStore = state
                        recoveryState = KeyRecoveryState.HEALTHY
                        healthState = KeyHealthState.ACTIVE
                        emitAudit(
                            CryptoEventType.KEY_CREATED,
                            level,
                            "SUCCESS",
                            "Provisioned v2 DEK store from migration",
                        )
                        CryptoResult.Success(level)
                    }
                    is CryptoResult.Failure -> {
                        recoveryState = KeyRecoveryState.STORAGE_KEY_UNAVAILABLE
                        healthState = KeyHealthState.RECOVERY_REQUIRED
                        res
                    }
                }
            }

        /** Returns `true` if `dek_store.bin` already exists on disk without creating directories. */
        internal fun hasDekStoreFile(): Boolean =
            File(File(context.filesDir, CRYPTO_DIR_NAME), DEK_STORE_FILENAME).exists()

        /** Returns the storage KEK [ProtectionLevel] without provisioning PQC identity keys. */
        internal fun currentStorageProtectionLevel(): ProtectionLevel {
            val cachedLevel = synchronized(lock) { loadedStore?.metadata?.get(KeyStoreScope.DB)?.protectionLevel }
            return cachedLevel ?: kekBackend.getProtectionLevel(currentStorageAlias())
        }

        /** Returns a copy of the DEK for [scope] for migration verification. */
        internal fun getDekCopyForVerification(scope: KeyStoreScope): CryptoResult<ByteArray> =
            synchronized(lock) {
                val res = ensureStoreLoadedLocked(allowFreshProvision = false)
                if (res is CryptoResult.Failure) return res
                val dek = (res as CryptoResult.Success).value.deks[scope]
                if (dek == null) {
                    CryptoResult.Failure(CryptoError.StorageKeyUnavailable("Missing DEK for $scope"))
                } else {
                    CryptoResult.Success(dek.copyOf())
                }
            }

        private fun rotateAllKeysLocked(): CryptoResult<KeyRotationSummary> {
            val storeRes = ensureStoreLoadedLocked(allowFreshProvision = true)
            if (storeRes is CryptoResult.Failure) return storeRes
            val current = (storeRes as CryptoResult.Success).value
            healthState = KeyHealthState.ROTATING
            val result =
                rotationExecutor.rotateStore(
                    current = current,
                    allAliases = findAllStorageAliases(),
                    rekeyHook = databaseRekeyHook,
                )
            return when (result) {
                is CryptoResult.Success -> {
                    val (candidateState, summary) = result.value
                    loadedStore = candidateState
                    healthState = KeyHealthState.ACTIVE
                    recoveryState = KeyRecoveryState.HEALTHY
                    emitAudit(
                        CryptoEventType.KEY_ROTATED,
                        summary.protectionLevel,
                        "SUCCESS",
                        "Rotated to keyVersion=${summary.newKeyVersion} rekeyedDb=${summary.rekeyedDatabase}",
                    )
                    CryptoResult.Success(summary)
                }
                is CryptoResult.Failure -> {
                    healthState =
                        if (result.error is CryptoError.StorageKeyUnavailable) {
                            KeyHealthState.RECOVERY_REQUIRED
                        } else {
                            KeyHealthState.ACTIVE
                        }
                    result
                }
            }
        }

        private suspend fun provisionIdentityBundle(idFile: File): CryptoResult<DeviceIdentityKeyBundle> {
            val (bundle, encoded) = identityHelper.generateAndEncode()
            val sealedRes =
                try {
                    sealForScope(KeyStoreScope.IDENTITY, IDENTITY_CONTEXT, encoded)
                } finally {
                    encoded.fill(0)
                }
            if (sealedRes is CryptoResult.Failure) {
                bundle.zeroize()
                return sealedRes
            }
            storeCodec.writeFileAtomic(idFile, (sealedRes as CryptoResult.Success).value)
            cachedIdentity = bundle.identity
            emitAudit(
                CryptoEventType.KEY_CREATED,
                kekBackend.getProtectionLevel(currentStorageAlias()),
                "SUCCESS",
                "Provisioned Hybrid PQC DeviceIdentity (${bundle.identity.deviceKeyId})",
            )
            return CryptoResult.Success(bundle)
        }

        private suspend fun ensureStoreLoaded(allowFreshProvision: Boolean): CryptoResult<DekStoreState> =
            synchronized(lock) { ensureStoreLoadedLocked(allowFreshProvision) }

        private fun ensureStoreLoadedLocked(allowFreshProvision: Boolean): CryptoResult<DekStoreState> {
            if (healthState == KeyHealthState.SHREDDED) {
                return CryptoResult.Failure(
                    CryptoError.StorageKeyUnavailable("Keys have been crypto-shredded"),
                )
            }
            loadedStore?.let { return CryptoResult.Success(it) }
            if (storeCodec.dekStoreFile().exists()) {
                val readRes = storeCodec.readAndUnwrapStore(findActiveStorageAlias(), findAllStorageAliases())
                if (readRes is CryptoResult.Failure) {
                    recoveryState = KeyRecoveryState.STORAGE_KEY_UNAVAILABLE
                    healthState = KeyHealthState.RECOVERY_REQUIRED
                    return readRes
                }
                val loaded = (readRes as CryptoResult.Success).value
                loadedStore = loaded
                recoveryState = KeyRecoveryState.HEALTHY
                healthState = KeyHealthState.ACTIVE
                return CryptoResult.Success(loaded)
            }
            val dbFile = context.getDatabasePath(com.synapse.wa.data.db.SynapseDatabase.DB_NAME)
            val encryptedDbPresent =
                dbFile.exists() && dbFile.length() > 0L && !storeCodec.isPlaintextSqliteHeader(dbFile)
            return when {
                encryptedDbPresent -> {
                    val msg = "Encrypted database exists without v2 DEK store; failing closed"
                    Timber.e(msg)
                    recoveryState = KeyRecoveryState.STORAGE_KEY_UNAVAILABLE
                    healthState = KeyHealthState.RECOVERY_REQUIRED
                    CryptoResult.Failure(CryptoError.StorageKeyUnavailable(msg))
                }
                !allowFreshProvision ->
                    CryptoResult.Failure(CryptoError.StorageKeyUnavailable("DEK store not yet provisioned"))
                else -> provisionFreshStoreLocked()
            }
        }

        private fun provisionFreshStoreLocked(): CryptoResult<DekStoreState> {
            val res = rotationExecutor.provisionStore(dekDb = null, dekCloudByo = null)
            return when (res) {
                is CryptoResult.Success -> {
                    val (state, level) = res.value
                    loadedStore = state
                    recoveryState = KeyRecoveryState.HEALTHY
                    healthState = KeyHealthState.ACTIVE
                    emitAudit(
                        CryptoEventType.KEY_CREATED,
                        level,
                        "SUCCESS",
                        "Provisioned fresh v2 DEK hierarchy ($level)",
                    )
                    CryptoResult.Success(state)
                }
                is CryptoResult.Failure -> {
                    recoveryState = KeyRecoveryState.STORAGE_KEY_UNAVAILABLE
                    healthState = KeyHealthState.RECOVERY_REQUIRED
                    res
                }
            }
        }

        private fun purgeKeystoreEntries() = rotationExecutor.purgeAllSynapseKeystoreEntries()

        private fun markBiometricInvalidated() {
            recoveryState = KeyRecoveryState.BIOMETRIC_KEY_INVALIDATED
            healthState = KeyHealthState.INVALIDATED
            emitAudit(
                CryptoEventType.KEY_INVALIDATED,
                ProtectionLevel.UNKNOWN,
                "INVALIDATED",
                "KEK_BIOMETRIC invalidated",
            )
        }

        private fun logUnsealFailure(
            err: CryptoError,
            expectedContext: String,
        ) {
            if (err is CryptoError.DowngradeRejected) {
                emitAudit(
                    CryptoEventType.DOWNGRADE_BLOCKED,
                    kekBackend.getProtectionLevel(currentStorageAlias()),
                    "BLOCKED",
                    "Blocked suite 0x${err.suiteId.toString(16)} on $expectedContext",
                )
            } else if (err is CryptoError.TamperOrAuthFailed) {
                emitAudit(
                    CryptoEventType.TAMPER_REJECTED,
                    kekBackend.getProtectionLevel(currentStorageAlias()),
                    "REJECTED",
                    "AEAD auth failed for $expectedContext",
                )
            }
        }

        private fun findAllStorageAliases(): List<String> = rotationExecutor.findAllStorageAliases()

        private fun findActiveStorageAlias(): String = findAllStorageAliases().firstOrNull() ?: STORAGE_KEK_ALIAS_V2

        private fun currentStorageAlias(): String =
            synchronized(lock) { loadedStore?.storageKekAlias ?: findActiveStorageAlias() }

        private fun emitAudit(
            eventType: CryptoEventType,
            protectionLevel: ProtectionLevel,
            outcome: String,
            detail: String,
            suiteId: Int? = CryptoSuite.LOCAL_AES256GCM_HKDF.id,
        ) = auditDispatcher.emit(eventType, protectionLevel, outcome, detail, suiteId)

        companion object {
            const val CRYPTO_DIR_NAME = "crypto"
            const val DEK_STORE_FILENAME = "dek_store.bin"
            const val IDENTITY_KEYS_FILENAME = "identity_keys.bin"
            const val STORAGE_KEK_ALIAS_PREFIX = "synapse_pqc_kek_storage_v2_"
            const val STORAGE_KEK_ALIAS_V2 = "synapse_pqc_kek_storage_v2"
            const val BIOMETRIC_KEK_ALIAS = "synapse_pqc_kek_biometric_v2"
            const val LEGACY_V1_KEYSTORE_ALIAS = "synapse_wa_style_twin_master_aes_gcm"
            const val DEK_BYTES = 32
            const val ROTATION_INTERVAL_MS = 90L * 24L * 60L * 60L * 1000L
            private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
            private const val IDENTITY_CONTEXT = "synapse:device_identity:v2"
            private const val BIOMETRIC_CONTEXT = "synapse:biometric_gate:v2"

            /** Computes the deterministic 16-char hex deviceKeyId from all hybrid public keys. */
            fun computeDeviceKeyId(
                kdfService: KdfService,
                x25519Pk: ByteArray,
                mlKem768Pk: ByteArray,
                mlKem1024Pk: ByteArray,
                ed25519Pk: ByteArray,
                mlDsa65Pk: ByteArray,
            ): String =
                IdentityProvisioningHelper.computeDeviceKeyId(
                    kdfService,
                    x25519Pk,
                    mlKem768Pk,
                    mlKem1024Pk,
                    ed25519Pk,
                    mlDsa65Pk,
                )
        }
    }

internal class IdentityProvisioningHelper(
    private val hybridKem: HybridKem,
    private val hybridSigner: HybridSigner,
    private val kdfService: KdfService,
    private val storeCodec: DekStoreCodec,
) {
    fun generateAndEncode(): Pair<DeviceIdentityKeyBundle, ByteArray> {
        val kem768 = hybridKem.generateKeyPair(KemVariant.X25519_MLKEM768)
        val kem1024 = hybridKem.generateKeyPair(KemVariant.X25519_MLKEM1024)
        val sigPair = hybridSigner.generateKeyPair()

        val x25519Pub = kem768.publicKey.x25519PublicKey.copyOf()
        val mlKem768Pub = kem768.publicKey.mlKemPublicKey.copyOf()
        val mlKem1024Pub = kem1024.publicKey.mlKemPublicKey.copyOf()
        val ed25519Pub = sigPair.publicKey.ed25519PublicKey.copyOf()
        val mlDsa65Pub = sigPair.publicKey.mlDsa65PublicKey.copyOf()
        val (safetyNumber, grid) =
            hybridSigner.deriveDeviceFingerprint(x25519Pub, mlKem768Pub, ed25519Pub, mlDsa65Pub)
        val deviceKeyId =
            computeDeviceKeyId(kdfService, x25519Pub, mlKem768Pub, mlKem1024Pub, ed25519Pub, mlDsa65Pub)
        val identity =
            DeviceIdentity(
                deviceKeyId = deviceKeyId,
                x25519PublicKey = x25519Pub,
                mlKem768PublicKey = mlKem768Pub,
                mlKem1024PublicKey = mlKem1024Pub,
                ed25519PublicKey = ed25519Pub,
                mlDsa65PublicKey = mlDsa65Pub,
                safetyNumber60 = safetyNumber,
                fingerprintGrid8x8 = grid,
            )
        val bundle =
            DeviceIdentityKeyBundle(
                identity = identity,
                x25519PrivateKey = kem768.secretKey.x25519PrivateKey.copyOf(),
                mlKem768PrivateKey = kem768.secretKey.mlKemPrivateKey.copyOf(),
                mlKem1024PrivateKey = kem1024.secretKey.mlKemPrivateKey.copyOf(),
                ed25519PrivateKey = sigPair.secretKey.ed25519PrivateKey.copyOf(),
                mlDsa65PrivateKey = sigPair.secretKey.mlDsa65PrivateKey.copyOf(),
            )
        kem768.secretKey.zeroize()
        kem1024.secretKey.zeroize()
        sigPair.secretKey.zeroize()
        return bundle to storeCodec.encodeIdentityBundle(bundle)
    }

    companion object {
        fun computeDeviceKeyId(
            kdfService: KdfService,
            x25519Pk: ByteArray,
            mlKem768Pk: ByteArray,
            mlKem1024Pk: ByteArray,
            ed25519Pk: ByteArray,
            mlDsa65Pk: ByteArray,
        ): String {
            val total =
                ByteArray(
                    x25519Pk.size + mlKem768Pk.size + mlKem1024Pk.size + ed25519Pk.size + mlDsa65Pk.size,
                )
            var pos = 0
            for (part in listOf(x25519Pk, mlKem768Pk, mlKem1024Pk, ed25519Pk, mlDsa65Pk)) {
                System.arraycopy(part, 0, total, pos, part.size)
                pos += part.size
            }
            return kdfService.sha256(total).take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

internal class KeyAuditDispatcher(
    private val timeProvider: TimeProvider,
) {
    private val listeners = CopyOnWriteArrayList<(CryptoAuditEvent) -> Unit>()
    private val pendingBuffer = mutableListOf<CryptoAuditEvent>()

    fun attach(listener: (CryptoAuditEvent) -> Unit) {
        listeners += listener
        val drained =
            synchronized(pendingBuffer) {
                pendingBuffer.toList().also { pendingBuffer.clear() }
            }
        drained.forEach(listener)
    }

    fun emit(
        eventType: CryptoEventType,
        protectionLevel: ProtectionLevel,
        outcome: String,
        detail: String,
        suiteId: Int?,
    ) {
        val event =
            CryptoAuditEvent(
                timestampMs = timeProvider.nowMs(),
                eventType = eventType,
                suiteId = suiteId,
                protectionLevel = protectionLevel,
                outcome = outcome,
                detail = detail,
            )
        if (listeners.isEmpty()) {
            synchronized(pendingBuffer) {
                if (pendingBuffer.size >= MAX_BUFFERED_AUDIT_EVENTS) {
                    pendingBuffer.removeAt(0)
                }
                pendingBuffer += event
            }
        } else {
            listeners.forEach { it(event) }
        }
    }

    companion object {
        private const val MAX_BUFFERED_AUDIT_EVENTS = 64
    }
}

internal class DekStoreState(
    val storageKekAlias: String,
    val biometricKekAlias: String,
    val keyVersion: Int,
    val deks: Map<KeyStoreScope, ByteArray>,
    val metadata: Map<KeyStoreScope, KeyMetadata>,
) {
    fun copy(metadata: Map<KeyStoreScope, KeyMetadata>): DekStoreState =
        DekStoreState(storageKekAlias, biometricKekAlias, keyVersion, deks, metadata)

    fun zeroize() {
        deks.values.forEach { it.fill(0) }
    }
}

/** Executes two-phase DEK/KEK rotation with decrypt-and-compare verification and rollback. */
internal class KeyRotationExecutor(
    private val kekBackend: KekBackend,
    private val storeCodec: DekStoreCodec,
    private val timeProvider: TimeProvider,
    private val secureRandom: SecureRandom,
) {
    fun provisionStore(
        dekDb: ByteArray?,
        dekCloudByo: ByteArray?,
    ): CryptoResult<Pair<DekStoreState, ProtectionLevel>> {
        if (dekDb != null) {
            require(dekDb.size == DefaultKeyManager.DEK_BYTES) {
                "DEK_DB must be ${DefaultKeyManager.DEK_BYTES} bytes"
            }
        }
        val alias = DefaultKeyManager.STORAGE_KEK_ALIAS_V2
        val kekRes = kekBackend.ensureStorageKek(alias)
        if (kekRes is CryptoResult.Failure) return kekRes
        val level = (kekRes as CryptoResult.Success).value
        val nowMs = timeProvider.nowMs()
        val deks =
            mutableMapOf(
                KeyStoreScope.DB to (dekDb?.copyOf() ?: randomDek()),
                KeyStoreScope.PREFS to randomDek(),
                KeyStoreScope.IDENTITY to randomDek(),
                KeyStoreScope.CLOUD_BYO to (dekCloudByo?.copyOf() ?: randomDek()),
                KeyStoreScope.EXPORT_CACHE to randomDek(),
            )
        val meta =
            KeyStoreScope.entries.associateWith { scope ->
                KeyMetadata(
                    storeScope = scope,
                    keyId = "${scope.name.lowercase()}_" + UUID.randomUUID().toString().take(8),
                    keyVersion = 1,
                    kekAlias = alias,
                    protectionLevel = level,
                    biometricBound = scope == KeyStoreScope.IDENTITY,
                    createdAtMs = nowMs,
                    rotatedAtMs = nowMs,
                    nextRotationAtMs = nowMs + DefaultKeyManager.ROTATION_INTERVAL_MS,
                    state = KeyHealthState.ACTIVE,
                )
            }
        val state =
            DekStoreState(
                storageKekAlias = alias,
                biometricKekAlias = DefaultKeyManager.BIOMETRIC_KEK_ALIAS,
                keyVersion = 1,
                deks = deks,
                metadata = meta,
            )
        val persistRes = storeCodec.persistStore(state)
        if (persistRes is CryptoResult.Failure) {
            state.zeroize()
            return persistRes
        }
        return CryptoResult.Success(state to level)
    }

    fun purgeAllSynapseKeystoreEntries() {
        for (alias in kekBackend.listAliases()) {
            if (alias.startsWith("synapse_", ignoreCase = true) || kekBackend.isLegacyRsaAlias(alias)) {
                kekBackend.deleteAlias(alias)
            }
        }
        kekBackend.deleteAlias(DefaultKeyManager.LEGACY_V1_KEYSTORE_ALIAS)
        kekBackend.deleteAlias(DefaultKeyManager.STORAGE_KEK_ALIAS_V2)
        kekBackend.deleteAlias(DefaultKeyManager.BIOMETRIC_KEK_ALIAS)
    }

    private fun randomDek(): ByteArray = ByteArray(DefaultKeyManager.DEK_BYTES).also { secureRandom.nextBytes(it) }

    fun findAllStorageAliases(): List<String> =
        kekBackend.listAliases()
            .filter {
                it == DefaultKeyManager.STORAGE_KEK_ALIAS_V2 ||
                    it.startsWith(DefaultKeyManager.STORAGE_KEK_ALIAS_PREFIX)
            }
            .sortedByDescending { alias ->
                if (alias == DefaultKeyManager.STORAGE_KEK_ALIAS_V2) {
                    1
                } else {
                    alias.removePrefix("${DefaultKeyManager.STORAGE_KEK_ALIAS_PREFIX}r").toIntOrNull() ?: 0
                }
            }

    fun rotateStore(
        current: DekStoreState,
        allAliases: List<String>,
        rekeyHook: ((ByteArray) -> Boolean)?,
    ): CryptoResult<Pair<DekStoreState, KeyRotationSummary>> {
        val newVersion = current.keyVersion + 1
        val newKekAlias =
            if (newVersion <= 1) {
                DefaultKeyManager.STORAGE_KEK_ALIAS_V2
            } else {
                "${DefaultKeyManager.STORAGE_KEK_ALIAS_PREFIX}r$newVersion"
            }
        val kekRes = kekBackend.ensureStorageKek(newKekAlias)
        if (kekRes is CryptoResult.Failure) return kekRes
        val protectionLevel = (kekRes as CryptoResult.Success).value
        val nowMs = timeProvider.nowMs()
        val nextRotationMs = nowMs + DefaultKeyManager.ROTATION_INTERVAL_MS
        val newDbDek = ByteArray(DefaultKeyManager.DEK_BYTES).also { secureRandom.nextBytes(it) }
        val newExportDek = ByteArray(DefaultKeyManager.DEK_BYTES).also { secureRandom.nextBytes(it) }
        val rollbackDbDek = current.deks[KeyStoreScope.DB]?.copyOf()
        val backupFile = stageDekStoreRotationBackup()

        return try {
            val rekeyedDb = rekeyHook?.invoke(newDbDek.copyOf()) ?: false
            val candidate =
                buildRotatedState(
                    current = current,
                    newVersion = newVersion,
                    newKekAlias = newKekAlias,
                    protectionLevel = protectionLevel,
                    nowMs = nowMs,
                    nextRotationMs = nextRotationMs,
                    newDbDek = newDbDek,
                    newExportDek = newExportDek,
                )
            commitRotation(
                current = current,
                candidateState = candidate,
                allAliases = allAliases,
                newDbDek = newDbDek,
                rollbackDbDek = rollbackDbDek,
                rekeyHook = rekeyHook,
                backupFile = backupFile,
                rekeyedDb = rekeyedDb,
            )
        } finally {
            newDbDek.fill(0)
            newExportDek.fill(0)
            rollbackDbDek?.fill(0)
        }
    }

    private fun commitRotation(
        current: DekStoreState,
        candidateState: DekStoreState,
        allAliases: List<String>,
        newDbDek: ByteArray,
        rollbackDbDek: ByteArray?,
        rekeyHook: ((ByteArray) -> Boolean)?,
        backupFile: File?,
        rekeyedDb: Boolean,
    ): CryptoResult<Pair<DekStoreState, KeyRotationSummary>> {
        val dekFile = storeCodec.dekStoreFile()
        val writeRes = storeCodec.persistStore(candidateState)
        if (writeRes is CryptoResult.Failure) {
            revertFailedRotation(candidateState, rollbackDbDek, rekeyHook, backupFile, dekFile)
            return writeRes
        }
        val verifyRes =
            storeCodec.readAndUnwrapStore(
                candidateState.storageKekAlias,
                (allAliases + candidateState.storageKekAlias).distinct(),
            )
        if (verifyRes is CryptoResult.Failure) {
            revertFailedRotation(candidateState, rollbackDbDek, rekeyHook, backupFile, dekFile)
            return verifyRes
        }
        val verified = (verifyRes as CryptoResult.Success).value
        val dbMatches = verified.deks[KeyStoreScope.DB]?.contentEquals(newDbDek) == true
        verified.zeroize()
        if (!dbMatches) {
            revertFailedRotation(candidateState, rollbackDbDek, rekeyHook, backupFile, dekFile)
            return CryptoResult.Failure(
                CryptoError.TamperOrAuthFailed("Rotated DEK decrypt-and-compare mismatch"),
            )
        }
        val oldKekAlias = current.storageKekAlias
        current.zeroize()
        if (oldKekAlias != candidateState.storageKekAlias) {
            kekBackend.deleteAlias(oldKekAlias)
        }
        backupFile?.let { storeCodec.shredFile(it) }
        val meta = candidateState.metadata.getValue(KeyStoreScope.DB)
        return CryptoResult.Success(
            candidateState to
                KeyRotationSummary(
                    newKeyVersion = candidateState.keyVersion,
                    rotatedAtMs = meta.rotatedAtMs,
                    nextRotationAtMs = meta.nextRotationAtMs,
                    protectionLevel = meta.protectionLevel,
                    rekeyedDatabase = rekeyedDb,
                ),
        )
    }

    private fun revertFailedRotation(
        candidateState: DekStoreState,
        rollbackDbDek: ByteArray?,
        rekeyHook: ((ByteArray) -> Boolean)?,
        backupFile: File?,
        dekFile: File,
    ) {
        rollbackDbDek?.let { rekeyHook?.invoke(it) }
        backupFile?.let { bak -> if (bak.exists()) bak.copyTo(dekFile, overwrite = true) }
        kekBackend.deleteAlias(candidateState.storageKekAlias)
        candidateState.zeroize()
    }

    private fun buildRotatedState(
        current: DekStoreState,
        newVersion: Int,
        newKekAlias: String,
        protectionLevel: ProtectionLevel,
        nowMs: Long,
        nextRotationMs: Long,
        newDbDek: ByteArray,
        newExportDek: ByteArray,
    ): DekStoreState {
        val rotatedDeks =
            current.deks.mapValues { (scope, bytes) ->
                when (scope) {
                    KeyStoreScope.DB -> newDbDek.copyOf()
                    KeyStoreScope.EXPORT_CACHE -> newExportDek.copyOf()
                    else -> bytes.copyOf()
                }
            }
        val rotatedMeta =
            current.metadata.mapValues { (scope, meta) ->
                meta.copy(
                    keyId = "${scope.name.lowercase()}_v$newVersion",
                    keyVersion = newVersion,
                    kekAlias = newKekAlias,
                    protectionLevel = protectionLevel,
                    rotatedAtMs = nowMs,
                    nextRotationAtMs = nextRotationMs,
                    state = KeyHealthState.ACTIVE,
                )
            }
        return DekStoreState(
            storageKekAlias = newKekAlias,
            biometricKekAlias = current.biometricKekAlias,
            keyVersion = newVersion,
            deks = rotatedDeks,
            metadata = rotatedMeta,
        )
    }

    private fun stageDekStoreRotationBackup(): File? {
        val dekFile = storeCodec.dekStoreFile()
        if (!dekFile.exists()) return null
        return File(storeCodec.cryptoDir(), "dek_store.bin.rot_bak").also { bak ->
            dekFile.copyTo(bak, overwrite = true)
        }
    }
}

/** Handles `dek_store.bin` and `identity_keys.bin` persistence, atomic writes, and shredding. */
internal class DekStoreCodec(
    private val context: Context,
    private val kekBackend: KekBackend,
) {
    fun cryptoDir(): File = File(context.filesDir, DefaultKeyManager.CRYPTO_DIR_NAME).apply { mkdirs() }

    fun dekStoreFile(): File = File(cryptoDir(), DefaultKeyManager.DEK_STORE_FILENAME)

    fun identityKeysFile(): File = File(cryptoDir(), DefaultKeyManager.IDENTITY_KEYS_FILENAME)

    fun persistStore(state: DekStoreState): CryptoResult<Unit> {
        val json = JSONObject()
        json.put("storageKekAlias", state.storageKekAlias)
        json.put("biometricKekAlias", state.biometricKekAlias)
        json.put("keyVersion", state.keyVersion)
        val deksJson = JSONObject()
        for (scope in KeyStoreScope.entries) {
            val meta = state.metadata[scope]
            val rawKey = state.deks[scope]
            if (meta != null && rawKey != null) {
                deksJson.put(scope.name, encodeScopeMetadata(meta, rawKey))
            }
        }
        json.put("deks", deksJson)
        val plainBytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        val wrappedRes =
            try {
                kekBackend.wrapWithStorageKek(
                    alias = state.storageKekAlias,
                    keyId = "kek_v${state.keyVersion}",
                    context = DEK_STORE_CONTEXT,
                    plaintext = plainBytes,
                )
            } finally {
                plainBytes.fill(0)
            }
        if (wrappedRes is CryptoResult.Failure) return wrappedRes
        writeFileAtomic(dekStoreFile(), (wrappedRes as CryptoResult.Success).value)
        return CryptoResult.Success(Unit)
    }

    fun readAndUnwrapStore(
        preferredAlias: String,
        allStorageAliases: List<String>,
    ): CryptoResult<DekStoreState> {
        val bytes = dekStoreFile().readBytes()
        val candidates = (listOf(preferredAlias) + allStorageAliases.filter { it != preferredAlias }).distinct()
        val unwrapped =
            candidates
                .filter { kekBackend.hasAlias(it) }
                .firstNotNullOfOrNull { alias ->
                    (kekBackend.unwrapWithStorageKek(alias, DEK_STORE_CONTEXT, bytes) as? CryptoResult.Success)?.value
                }
                ?: return CryptoResult.Failure(
                    CryptoError.StorageKeyUnavailable("Unable to unwrap dek_store.bin with AndroidKeyStore KEK"),
                )

        return parseDekStoreJson(unwrapped)
    }

    fun encodeIdentityBundle(bundle: DeviceIdentityKeyBundle): ByteArray {
        val enc = Base64.getEncoder()
        return JSONObject().apply {
            put("deviceKeyId", bundle.identity.deviceKeyId)
            put("x25519Pub", enc.encodeToString(bundle.identity.x25519PublicKey))
            put("x25519Priv", enc.encodeToString(bundle.x25519PrivateKey))
            put("mlKem768Pub", enc.encodeToString(bundle.identity.mlKem768PublicKey))
            put("mlKem768Priv", enc.encodeToString(bundle.mlKem768PrivateKey))
            put("mlKem1024Pub", enc.encodeToString(bundle.identity.mlKem1024PublicKey))
            put("mlKem1024Priv", enc.encodeToString(bundle.mlKem1024PrivateKey))
            put("ed25519Pub", enc.encodeToString(bundle.identity.ed25519PublicKey))
            put("ed25519Priv", enc.encodeToString(bundle.ed25519PrivateKey))
            put("mlDsa65Pub", enc.encodeToString(bundle.identity.mlDsa65PublicKey))
            put("mlDsa65Priv", enc.encodeToString(bundle.mlDsa65PrivateKey))
            put("safetyNumber60", bundle.identity.safetyNumber60)
            put("fingerprintGrid8x8", bundle.identity.fingerprintGrid8x8)
        }.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeIdentityBundle(bytes: ByteArray): CryptoResult<DeviceIdentityKeyBundle> =
        runCatching {
            val dec = Base64.getDecoder()
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val identity =
                DeviceIdentity(
                    deviceKeyId = json.getString("deviceKeyId"),
                    x25519PublicKey = dec.decode(json.getString("x25519Pub")),
                    mlKem768PublicKey = dec.decode(json.getString("mlKem768Pub")),
                    mlKem1024PublicKey = dec.decode(json.getString("mlKem1024Pub")),
                    ed25519PublicKey = dec.decode(json.getString("ed25519Pub")),
                    mlDsa65PublicKey = dec.decode(json.getString("mlDsa65Pub")),
                    safetyNumber60 = json.getString("safetyNumber60"),
                    fingerprintGrid8x8 = json.getLong("fingerprintGrid8x8"),
                )
            CryptoResult.Success(
                DeviceIdentityKeyBundle(
                    identity = identity,
                    x25519PrivateKey = dec.decode(json.getString("x25519Priv")),
                    mlKem768PrivateKey = dec.decode(json.getString("mlKem768Priv")),
                    mlKem1024PrivateKey = dec.decode(json.getString("mlKem1024Priv")),
                    ed25519PrivateKey = dec.decode(json.getString("ed25519Priv")),
                    mlDsa65PrivateKey = dec.decode(json.getString("mlDsa65Priv")),
                ),
            )
        }.getOrElse { err ->
            CryptoResult.Failure(CryptoError.TamperOrAuthFailed("Identity bundle decode failed: ${err.message}"))
        }

    fun writeFileAtomic(
        target: File,
        bytes: ByteArray,
    ) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "Atomic rename failed for ${target.name}" }
    }

    fun shredFile(file: File) {
        if (!file.exists()) return
        runCatching {
            if (file.isFile) {
                val len = file.length().coerceAtMost(MAX_SHRED_OVERWRITE_BYTES).toInt()
                if (len > 0) {
                    FileOutputStream(file).use { out ->
                        out.write(ByteArray(len))
                        out.fd.sync()
                    }
                }
            }
        }
        file.delete()
    }

    fun shredAllPersistentFiles() {
        shredDirectory(cryptoDir())
        shredDirectory(File(context.filesDir, "crypto_mig_bak"))
        shredDirectory(File(context.filesDir, "styletwin_models"))
        shredDirectory(File(context.cacheDir, "crypto_export_tmp"))
        val dsDir = File(context.filesDir, "datastore")
        shredFile(File(dsDir, "synapse_prefs.preferences_pb"))
        shredFile(File(dsDir, "style_twin_prefs.preferences_pb"))
        val dbFile = context.getDatabasePath(com.synapse.wa.data.db.SynapseDatabase.DB_NAME)
        shredFile(dbFile)
        shredFile(File("${dbFile.absolutePath}-wal"))
        shredFile(File("${dbFile.absolutePath}-shm"))
        shredFile(File("${dbFile.absolutePath}-journal"))
    }

    fun isPlaintextSqliteHeader(file: File): Boolean {
        if (!file.exists() || file.length() < SQLITE_HEADER_BYTES.size) return false
        val header = ByteArray(SQLITE_HEADER_BYTES.size)
        file.inputStream().use { input ->
            if (input.read(header) < header.size) return false
        }
        return header.contentEquals(SQLITE_HEADER_BYTES)
    }

    private fun encodeScopeMetadata(
        meta: KeyMetadata,
        rawKey: ByteArray,
    ): JSONObject =
        JSONObject().apply {
            put("keyId", meta.keyId)
            put("keyVersion", meta.keyVersion)
            put("kekAlias", meta.kekAlias)
            put("protectionLevel", meta.protectionLevel.name)
            put("biometricBound", meta.biometricBound)
            put("createdAtMs", meta.createdAtMs)
            put("rotatedAtMs", meta.rotatedAtMs)
            put("nextRotationAtMs", meta.nextRotationAtMs)
            put("state", meta.state.name)
            put("keyB64", Base64.getEncoder().encodeToString(rawKey))
        }

    private fun parseDekStoreJson(unwrapped: ByteArray): CryptoResult<DekStoreState> =
        try {
            val root = JSONObject(String(unwrapped, StandardCharsets.UTF_8))
            val storageAlias = root.getString("storageKekAlias")
            val biometricAlias =
                root.optString("biometricKekAlias", DefaultKeyManager.BIOMETRIC_KEK_ALIAS)
            val keyVersion = root.getInt("keyVersion")
            val deksJson = root.getJSONObject("deks")
            val deks = mutableMapOf<KeyStoreScope, ByteArray>()
            val meta = mutableMapOf<KeyStoreScope, KeyMetadata>()
            val liveProtection = kekBackend.getProtectionLevel(storageAlias)

            for (scope in KeyStoreScope.entries) {
                if (deksJson.has(scope.name)) {
                    val entry = deksJson.getJSONObject(scope.name)
                    deks[scope] = Base64.getDecoder().decode(entry.getString("keyB64"))
                    meta[scope] = parseScopeMetadata(scope, entry, liveProtection)
                }
            }
            CryptoResult.Success(DekStoreState(storageAlias, biometricAlias, keyVersion, deks, meta))
        } catch (err: Exception) {
            CryptoResult.Failure(
                CryptoError.StorageKeyUnavailable("Corrupted DEK store metadata: ${err.message}"),
            )
        } finally {
            unwrapped.fill(0)
        }

    private fun parseScopeMetadata(
        scope: KeyStoreScope,
        entry: JSONObject,
        liveProtection: ProtectionLevel,
    ): KeyMetadata =
        KeyMetadata(
            storeScope = scope,
            keyId = entry.getString("keyId"),
            keyVersion = entry.getInt("keyVersion"),
            kekAlias = entry.getString("kekAlias"),
            protectionLevel =
                if (liveProtection != ProtectionLevel.UNKNOWN) {
                    liveProtection
                } else {
                    runCatching { ProtectionLevel.valueOf(entry.getString("protectionLevel")) }
                        .getOrDefault(ProtectionLevel.UNKNOWN)
                },
            biometricBound = entry.getBoolean("biometricBound"),
            createdAtMs = entry.getLong("createdAtMs"),
            rotatedAtMs = entry.getLong("rotatedAtMs"),
            nextRotationAtMs = entry.getLong("nextRotationAtMs"),
            state =
                runCatching { KeyHealthState.valueOf(entry.getString("state")) }
                    .getOrDefault(KeyHealthState.ACTIVE),
        )

    private fun shredDirectory(dir: File) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) shredDirectory(child) else shredFile(child)
        }
        dir.delete()
    }

    companion object {
        private const val DEK_STORE_CONTEXT = "synapse:dek_store:v2"
        private const val MAX_SHRED_OVERWRITE_BYTES = 4 * 1024 * 1024L
        private val SQLITE_HEADER_BYTES = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
    }
}
