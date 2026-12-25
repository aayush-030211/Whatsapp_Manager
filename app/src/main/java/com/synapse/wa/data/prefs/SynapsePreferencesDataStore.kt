package com.synapse.wa.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.KeyManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

private val Context.synapseDataStore: DataStore<Preferences>
    get() = PrefsDataStoreRegistry.get(this, "synapse_prefs")

/** Snapshot of user-configurable operational preferences. */
data class SynapsePreferences(
    val moveModeEnabled: Boolean = false,
    val dryRunDefault: Boolean = true,
    val maxChatsPerRun: Int = DEFAULT_MAX_CHATS_PER_RUN,
    val safTreeUri: String? = null,
    val reducedMotionOverride: Boolean = false,
    val deleteWhatsAppMediaOnCleanup: Boolean = false,
    val unknownSenderLinkWeight: Float = 0.40f,
) {
    companion object {
        const val MIN_CHATS_PER_RUN = 1
        const val DEFAULT_MAX_CHATS_PER_RUN = 10
        const val HARD_MAX_CHATS_PER_RUN = 25
    }
}

/**
 * Preferences DataStore repository isolating non-PII operational settings and
 * Envelope v2 (`DEK_PREFS`) protected installation hashing salt.
 */
@Singleton
class SynapsePreferencesDataStore private constructor(
    private val context: Context,
    private val keyManager: KeyManager?,
    marker: Int,
) {
    init {
        check(marker == 0)
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        keyManager: KeyManager,
    ) : this(context, keyManager, 0)

    /** Convenience constructor for unit tests without Hilt/KeyManager wiring. */
    constructor(context: Context) : this(context, null, 0)

    private val secureRandom = SecureRandom()

    private object Keys {
        val MOVE_MODE = booleanPreferencesKey("move_mode_enabled")
        val DRY_RUN_DEFAULT = booleanPreferencesKey("dry_run_default")
        val MAX_CHATS_PER_RUN = intPreferencesKey("max_chats_per_run")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val REDUCED_MOTION_OVERRIDE = booleanPreferencesKey("reduced_motion_override")
        val DELETE_WA_MEDIA = booleanPreferencesKey("delete_wa_media_on_cleanup")
        val UNKNOWN_LINK_WEIGHT = stringPreferencesKey("unknown_sender_link_weight")
        val LOCAL_HASH_SALT = stringPreferencesKey("local_hash_salt")
    }

    val preferencesFlow: Flow<SynapsePreferences> =
        context.synapseDataStore.data.map { prefs ->
            SynapsePreferences(
                moveModeEnabled = prefs[Keys.MOVE_MODE] ?: false,
                dryRunDefault = prefs[Keys.DRY_RUN_DEFAULT] ?: true,
                maxChatsPerRun =
                    (prefs[Keys.MAX_CHATS_PER_RUN] ?: SynapsePreferences.DEFAULT_MAX_CHATS_PER_RUN)
                        .coerceIn(SynapsePreferences.MIN_CHATS_PER_RUN, SynapsePreferences.HARD_MAX_CHATS_PER_RUN),
                safTreeUri = prefs[Keys.SAF_TREE_URI],
                reducedMotionOverride = prefs[Keys.REDUCED_MOTION_OVERRIDE] ?: false,
                deleteWhatsAppMediaOnCleanup = prefs[Keys.DELETE_WA_MEDIA] ?: false,
                unknownSenderLinkWeight = prefs[Keys.UNKNOWN_LINK_WEIGHT]?.toFloatOrNull() ?: 0.40f,
            )
        }

    suspend fun setMoveModeEnabled(enabled: Boolean) {
        context.synapseDataStore.edit { it[Keys.MOVE_MODE] = enabled }
    }

    suspend fun setDryRunDefault(enabled: Boolean) {
        context.synapseDataStore.edit { it[Keys.DRY_RUN_DEFAULT] = enabled }
    }

    suspend fun setMaxChatsPerRun(limit: Int) {
        val clamped =
            limit.coerceIn(
                SynapsePreferences.MIN_CHATS_PER_RUN,
                SynapsePreferences.HARD_MAX_CHATS_PER_RUN,
            )
        context.synapseDataStore.edit { it[Keys.MAX_CHATS_PER_RUN] = clamped }
    }

    suspend fun setSafTreeUri(uriString: String?) {
        context.synapseDataStore.edit {
            if (uriString.isNullOrBlank()) {
                it.remove(Keys.SAF_TREE_URI)
            } else {
                it[Keys.SAF_TREE_URI] = uriString
            }
        }
    }

    suspend fun setReducedMotionOverride(enabled: Boolean) {
        context.synapseDataStore.edit { it[Keys.REDUCED_MOTION_OVERRIDE] = enabled }
    }

    suspend fun setDeleteWhatsAppMediaOnCleanup(enabled: Boolean) {
        context.synapseDataStore.edit { it[Keys.DELETE_WA_MEDIA] = enabled }
    }

    suspend fun setUnknownSenderLinkWeight(weight: Float) {
        val bounded = weight.coerceIn(0f, 1f)
        context.synapseDataStore.edit { it[Keys.UNKNOWN_LINK_WEIGHT] = bounded.toString() }
    }

    /** Returns an installation-scoped random salt sealed under `DEK_PREFS` + Envelope v2 when available. */
    suspend fun getOrCreateLocalSalt(): String {
        val existing = context.synapseDataStore.data.first()[Keys.LOCAL_HASH_SALT]
        if (!existing.isNullOrEmpty()) {
            return unsealSaltIfNeeded(existing)
        }
        val bytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        bytes.fill(0)
        val encodedToStore = sealSaltIfPossible(hex)
        context.synapseDataStore.edit { prefs ->
            if (prefs[Keys.LOCAL_HASH_SALT].isNullOrEmpty()) {
                prefs[Keys.LOCAL_HASH_SALT] = encodedToStore
            }
        }
        val persisted = context.synapseDataStore.data.first()[Keys.LOCAL_HASH_SALT]
        return if (persisted.isNullOrEmpty()) hex else unsealSaltIfNeeded(persisted)
    }

    /** Restores an imported salt (used by `.synapsebak` archive import), sealing under Envelope v2. */
    suspend fun restoreLocalSalt(saltHex: String) {
        if (saltHex.isBlank()) return
        val sealed = sealSaltIfPossible(saltHex)
        context.synapseDataStore.edit { it[Keys.LOCAL_HASH_SALT] = sealed }
    }

    /** Returns `true` if a legacy unencrypted `local_hash_salt` exists awaiting v2 sealing. */
    suspend fun hasLegacyPlaintextSalt(): Boolean {
        val raw = context.synapseDataStore.data.first()[Keys.LOCAL_HASH_SALT] ?: return false
        return !raw.startsWith(ENVELOPE_V2_PREFIX)
    }

    /** Migrates any legacy plaintext `local_hash_salt` to Envelope v2 (`DEK_PREFS`), returning plain value if done. */
    suspend fun migrateLocalSaltToV2(): String? {
        val raw = context.synapseDataStore.data.first()[Keys.LOCAL_HASH_SALT] ?: return null

        val plain =
            if (raw.startsWith(ENVELOPE_V2_PREFIX)) {
                // Already sealed under Envelope v2. Attempt to unseal with current key material;
                // if unsealing fails (e.g. sealed with a DEK from a previous interrupted migration),
                // keep the raw sealed value so the caller can decide how to handle it.
                val km = keyManager ?: return raw
                val blob =
                    runCatching { Base64.getDecoder().decode(raw.removePrefix(ENVELOPE_V2_PREFIX)) }
                        .getOrElse { return raw }
                when (val res = km.unsealPreferenceValue(PREF_KEY_LOCAL_SALT, blob)) {
                    is CryptoResult.Success -> {
                        val plainBytes = res.value
                        try {
                            String(plainBytes, StandardCharsets.UTF_8)
                        } finally {
                            plainBytes.fill(0)
                        }
                    }
                    is CryptoResult.Failure -> {
                        Timber.w(
                            "Cannot unseal pre-sealed local_hash_salt (%s); keeping sealed value as-is",
                            res.error,
                        )
                        raw
                    }
                }
            } else {
                // Legacy plaintext v1 salt — no unsealing needed.
                raw
            }

        if (!raw.startsWith(ENVELOPE_V2_PREFIX) && keyManager != null) {
            val sealed = sealSaltIfPossible(plain)
            context.synapseDataStore.edit { it[Keys.LOCAL_HASH_SALT] = sealed }
        }
        return plain
    }

    /** Reads the currently persisted `local_hash_salt` value (unsealed) for migration verification. */
    suspend fun readDecryptedLocalSaltForVerification(): String? {
        val raw = context.synapseDataStore.data.first()[Keys.LOCAL_HASH_SALT] ?: return null
        return unsealSaltIfNeeded(raw)
    }

    private suspend fun sealSaltIfPossible(hex: String): String {
        val km = keyManager ?: return hex
        val plainBytes = hex.toByteArray(StandardCharsets.UTF_8)
        return try {
            when (val res = km.sealPreferenceValue(PREF_KEY_LOCAL_SALT, plainBytes)) {
                is CryptoResult.Success -> ENVELOPE_V2_PREFIX + Base64.getEncoder().encodeToString(res.value)
                is CryptoResult.Failure ->
                    error("Failed to seal local_hash_salt: ${res.error}")
            }
        } finally {
            plainBytes.fill(0)
        }
    }

    private suspend fun unsealSaltIfNeeded(stored: String): String {
        if (!stored.startsWith(ENVELOPE_V2_PREFIX)) {
            return stored
        }
        val km = checkNotNull(keyManager) { "Sealed local_hash_salt cannot be opened without KeyManager" }
        val blob =
            runCatching { Base64.getDecoder().decode(stored.removePrefix(ENVELOPE_V2_PREFIX)) }
                .getOrElse { error("Corrupted sealed local_hash_salt") }
        return when (val res = km.unsealPreferenceValue(PREF_KEY_LOCAL_SALT, blob)) {
            is CryptoResult.Success -> {
                val plainBytes = res.value
                try {
                    String(plainBytes, StandardCharsets.UTF_8)
                } finally {
                    plainBytes.fill(0)
                }
            }
            is CryptoResult.Failure -> {
                Timber.e("Fail closed: unable to unseal local_hash_salt (%s)", res.error)
                error("Unable to unseal local_hash_salt: ${res.error}")
            }
        }
    }

    companion object {
        private const val ENVELOPE_V2_PREFIX = "SYNV2:"
        private const val PREF_KEY_LOCAL_SALT = "local_hash_salt"
    }
}
