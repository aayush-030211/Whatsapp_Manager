package com.synapse.wa.styletwin.data.security

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.KeyManager
import com.synapse.wa.crypto.KeyStoreScope
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Abstraction supplying the 32-byte database encryption key for SQLCipher. */
interface DatabaseKeyProvider {
    fun getOrCreateDatabaseKey(): ByteArray

    fun sealSecret(plaintext: ByteArray): ByteArray

    fun unsealSecret(sealedBlob: ByteArray): ByteArray?

    fun invalidateAndResetKey(): ByteArray
}

/**
 * Bridges [DatabaseKeyProvider] to the Envelope v2 [KeyManager] hierarchy while retaining
 * read-only v1 unwrap support strictly for [com.synapse.wa.crypto.CryptoMigrationCoordinator].
 */
@Singleton
class KeystoreMasterKeyManager private constructor(
    private val context: Context,
    private val prefs: StyleTwinPreferences,
    private val keyManager: KeyManager?,
    marker: Int,
) : DatabaseKeyProvider {
    init {
        check(marker == 0)
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        prefs: StyleTwinPreferences,
        keyManager: KeyManager,
    ) : this(context, prefs, keyManager, 0)

    /** Convenience constructor for isolated unit tests without Hilt/KeyManager wiring. */
    constructor(
        context: Context,
        prefs: StyleTwinPreferences,
    ) : this(context, prefs, null, 0)

    private val lock = Any()
    private val secureRandom = SecureRandom()
    private var legacyCachedDbKey: ByteArray? = null

    override fun getOrCreateDatabaseKey(): ByteArray {
        val km = keyManager
        if (km != null) {
            return when (val res = km.getOrProvisionDatabaseKeyBlocking()) {
                is CryptoResult.Success -> res.value
                is CryptoResult.Failure ->
                    error("Fail closed: database key unavailable (${res.error})")
            }
        }
        return getOrCreateLegacyKeyInTestOnly()
    }

    override fun sealSecret(plaintext: ByteArray): ByteArray {
        val km = keyManager
        if (km != null) {
            return runBlocking {
                when (val res = km.sealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, plaintext)) {
                    is CryptoResult.Success -> res.value
                    is CryptoResult.Failure ->
                        error("Failed to seal secret under Envelope v2: ${res.error}")
                }
            }
        }
        return sealLegacyV1(plaintext)
    }

    override fun unsealSecret(sealedBlob: ByteArray): ByteArray? {
        val km = keyManager
        if (km != null) {
            return runBlocking {
                when (val res = km.unsealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, sealedBlob)) {
                    is CryptoResult.Success -> res.value
                    is CryptoResult.Failure -> null
                }
            }
        }
        return unsealLegacyV1Secret(sealedBlob)
    }

    override fun invalidateAndResetKey(): ByteArray {
        val km = keyManager
        if (km != null) {
            runBlocking { km.cryptoShredAllData() }
            return getOrCreateDatabaseKey()
        }
        return synchronized(lock) {
            legacyCachedDbKey?.fill(0)
            legacyCachedDbKey = null
            deleteLegacyV1Alias()
            runBlocking { prefs.clearWrappedDbKeyBlob() }
            getOrCreateLegacyKeyInTestOnly()
        }
    }

    /**
     * Read-only v1 unwrap helper used exclusively during crash-safe v1 -> v2 migration.
     */
    fun unsealLegacyV1Secret(sealedBlob: ByteArray): ByteArray? =
        runCatching {
            if (sealedBlob.size < 2) return@runCatching null
            val ivLen = sealedBlob[0].toInt() and 0xFF
            if (ivLen == 0 || sealedBlob.size <= 1 + ivLen) return@runCatching null
            val iv = sealedBlob.copyOfRange(1, 1 + ivLen)
            val ciphertext = sealedBlob.copyOfRange(1 + ivLen, sealedBlob.size)
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        }.onFailure { err ->
            if (err is KeyPermanentlyInvalidatedException) {
                Timber.e("Legacy Android Keystore wrapping key permanently invalidated")
            } else {
                Timber.w(err, "Failed to unseal legacy v1 Keystore secret")
            }
        }.getOrNull()

    /** Deletes the legacy v1 Keystore alias if present; returns `true` if deleted. */
    fun deleteLegacyV1Alias(): Boolean =
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEYSTORE_ALIAS)) {
                ks.deleteEntry(KEYSTORE_ALIAS)
                true
            } else {
                false
            }
        }.getOrDefault(false)

    fun dbFile(): File = context.getDatabasePath(SynapseDatabase.DB_NAME)

    private fun getOrCreateLegacyKeyInTestOnly(): ByteArray =
        synchronized(lock) {
            legacyCachedDbKey?.let { return it.copyOf() }
            val existingBlob = runBlocking { prefs.getWrappedDbKeyBlob() }
            if (existingBlob != null) {
                val unwrapped = unsealLegacyV1Secret(existingBlob)
                if (unwrapped != null && unwrapped.size == DB_KEY_BYTES) {
                    legacyCachedDbKey = unwrapped.copyOf()
                    return unwrapped
                }
                error("Fail closed: legacy wrapped DB key could not be unwrapped")
            }
            val rawKey = ByteArray(DB_KEY_BYTES).also { secureRandom.nextBytes(it) }
            val wrapped = sealLegacyV1(rawKey)
            runBlocking { prefs.saveWrappedDbKeyBlob(wrapped) }
            legacyCachedDbKey = rawKey.copyOf()
            rawKey
        }

    private fun sealLegacyV1(plaintext: ByteArray): ByteArray {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val key =
            ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
                ?: error("Legacy v1 Keystore alias unavailable")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ciphertext.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(ciphertext, 0, this, 1 + iv.size, ciphertext.size)
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "synapse_wa_style_twin_master_aes_gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val CLOUD_BYO_CONTEXT = "cloud_byo_api_key"
        const val DB_KEY_BYTES = 32
    }
}
