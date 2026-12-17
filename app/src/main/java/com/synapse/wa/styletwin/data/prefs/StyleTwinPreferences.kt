package com.synapse.wa.styletwin.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.KeyManager
import com.synapse.wa.data.prefs.PrefsDataStoreRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

private val Context.styleTwinDataStore: DataStore<Preferences>
    get() = PrefsDataStoreRegistry.get(this, "style_twin_prefs")

/** Model runtime selection preference for Style Twin draft generation. */
enum class ProviderPreferenceMode {
    AUTO_HYBRID,
    RETRIEVAL_ONLY,
    CLOUD_BYO,
}

/** Snapshot of all Style Twin feature flags, safety bounds, and runtime configuration. */
data class StyleTwinPrefsState(
    val styleTwinEnabled: Boolean = false,
    val globalPause: Boolean = false,
    val dailyAutoCap: Int = DEFAULT_DAILY_AUTO_CAP,
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
    val disclosureEnabled: Boolean = false,
    val disclosurePrefix: String = DEFAULT_DISCLOSURE_PREFIX,
    val accessibilityCaptureEnabled: Boolean = false,
    val selectedModelPath: String? = null,
    val selectedModelSha256: String? = null,
    val selectedEmbedderPath: String? = null,
    val selectedEmbedderSha256: String? = null,
    val providerMode: ProviderPreferenceMode = ProviderPreferenceMode.AUTO_HYBRID,
    val userSelfNamesCsv: String = "",
    val autoCountWindowDay: Long = 0L,
    val autoCountUsedToday: Int = 0,
    val cloudOptInAcknowledged: Boolean = false,
) {
    val userSelfNames: List<String>
        get() =
            userSelfNamesCsv.split('|')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

    companion object {
        const val DEFAULT_DAILY_AUTO_CAP = 15
        const val MIN_DAILY_AUTO_CAP = 1
        const val MAX_DAILY_AUTO_CAP = 50
        const val DEFAULT_RETENTION_DAYS = 90
        const val DEFAULT_DISCLOSURE_PREFIX = "[Style Twin]"
    }
}

/**
 * Encrypted-backup-excluded DataStore backing Style Twin feature flags,
 * retention settings, quota counters, and Envelope v2 (`DEK_PREFS`) sealed sensitive values.
 */
@Singleton
class StyleTwinPreferences private constructor(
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

    private val dataStore = context.styleTwinDataStore

    val prefsFlow: Flow<StyleTwinPrefsState> =
        dataStore.data.map { prefs ->
            val modeName = prefs[Keys.PROVIDER_MODE] ?: ProviderPreferenceMode.AUTO_HYBRID.name
            val mode =
                runCatching { ProviderPreferenceMode.valueOf(modeName) }
                    .getOrDefault(ProviderPreferenceMode.AUTO_HYBRID)
            StyleTwinPrefsState(
                styleTwinEnabled = prefs[Keys.STYLE_TWIN_ENABLED] ?: false,
                globalPause = prefs[Keys.GLOBAL_PAUSE] ?: false,
                dailyAutoCap =
                    (prefs[Keys.DAILY_AUTO_CAP] ?: StyleTwinPrefsState.DEFAULT_DAILY_AUTO_CAP)
                        .coerceIn(StyleTwinPrefsState.MIN_DAILY_AUTO_CAP, StyleTwinPrefsState.MAX_DAILY_AUTO_CAP),
                retentionDays =
                    (prefs[Keys.RETENTION_DAYS] ?: StyleTwinPrefsState.DEFAULT_RETENTION_DAYS)
                        .coerceIn(7, 365),
                disclosureEnabled = prefs[Keys.DISCLOSURE_ENABLED] ?: false,
                disclosurePrefix =
                    prefs[Keys.DISCLOSURE_PREFIX] ?: StyleTwinPrefsState.DEFAULT_DISCLOSURE_PREFIX,
                accessibilityCaptureEnabled = prefs[Keys.ACCESSIBILITY_CAPTURE_ENABLED] ?: false,
                selectedModelPath = unsealStringIfNeeded("style_twin_model_path", prefs[Keys.SELECTED_MODEL_PATH]),
                selectedModelSha256 =
                    unsealStringIfNeeded("style_twin_model_sha256", prefs[Keys.SELECTED_MODEL_SHA256]),
                selectedEmbedderPath =
                    unsealStringIfNeeded("style_twin_embedder_path", prefs[Keys.SELECTED_EMBEDDER_PATH]),
                selectedEmbedderSha256 =
                    unsealStringIfNeeded("style_twin_embedder_sha256", prefs[Keys.SELECTED_EMBEDDER_SHA256]),
                providerMode = mode,
                userSelfNamesCsv =
                    unsealStringIfNeeded("style_twin_user_self_names", prefs[Keys.USER_SELF_NAMES]).orEmpty(),
                autoCountWindowDay = prefs[Keys.AUTO_COUNT_DAY] ?: 0L,
                autoCountUsedToday = prefs[Keys.AUTO_COUNT_USED] ?: 0,
                cloudOptInAcknowledged = prefs[Keys.CLOUD_OPT_IN_ACK] ?: false,
            )
        }

    suspend fun current(): StyleTwinPrefsState = prefsFlow.first()

    suspend fun setStyleTwinEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.STYLE_TWIN_ENABLED] = enabled }
    }

    suspend fun setGlobalPause(paused: Boolean) {
        dataStore.edit { it[Keys.GLOBAL_PAUSE] = paused }
    }

    suspend fun setDailyAutoCap(cap: Int) {
        dataStore.edit {
            it[Keys.DAILY_AUTO_CAP] =
                cap.coerceIn(StyleTwinPrefsState.MIN_DAILY_AUTO_CAP, StyleTwinPrefsState.MAX_DAILY_AUTO_CAP)
        }
    }

    suspend fun setRetentionDays(days: Int) {
        dataStore.edit { it[Keys.RETENTION_DAYS] = days.coerceIn(7, 365) }
    }

    suspend fun setDisclosure(
        enabled: Boolean,
        prefix: String = StyleTwinPrefsState.DEFAULT_DISCLOSURE_PREFIX,
    ) {
        val cleanPrefix = prefix.trim().ifBlank { StyleTwinPrefsState.DEFAULT_DISCLOSURE_PREFIX }.take(32)
        dataStore.edit {
            it[Keys.DISCLOSURE_ENABLED] = enabled
            it[Keys.DISCLOSURE_PREFIX] = cleanPrefix
        }
    }

    suspend fun setAccessibilityCaptureEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.ACCESSIBILITY_CAPTURE_ENABLED] = enabled }
    }

    suspend fun setSelectedModel(
        path: String?,
        sha256: String?,
    ) {
        val sealedPath = if (path.isNullOrBlank()) null else sealStringIfPossible("style_twin_model_path", path)
        val sealedSha = if (sha256.isNullOrBlank()) null else sealStringIfPossible("style_twin_model_sha256", sha256)
        dataStore.edit {
            if (sealedPath == null || sealedSha == null) {
                it.remove(Keys.SELECTED_MODEL_PATH)
                it.remove(Keys.SELECTED_MODEL_SHA256)
            } else {
                it[Keys.SELECTED_MODEL_PATH] = sealedPath
                it[Keys.SELECTED_MODEL_SHA256] = sealedSha
            }
        }
    }

    suspend fun setSelectedEmbedder(
        path: String?,
        sha256: String?,
    ) {
        val sealedPath = if (path.isNullOrBlank()) null else sealStringIfPossible("style_twin_embedder_path", path)
        val sealedSha =
            if (sha256.isNullOrBlank()) null else sealStringIfPossible("style_twin_embedder_sha256", sha256)
        dataStore.edit {
            if (sealedPath == null || sealedSha == null) {
                it.remove(Keys.SELECTED_EMBEDDER_PATH)
                it.remove(Keys.SELECTED_EMBEDDER_SHA256)
            } else {
                it[Keys.SELECTED_EMBEDDER_PATH] = sealedPath
                it[Keys.SELECTED_EMBEDDER_SHA256] = sealedSha
            }
        }
    }

    suspend fun setProviderMode(mode: ProviderPreferenceMode) {
        dataStore.edit { it[Keys.PROVIDER_MODE] = mode.name }
    }

    suspend fun setUserSelfNames(names: List<String>) {
        val serialized =
            names.map { it.replace("|", " ").trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("|")
        val sealed =
            if (serialized.isEmpty()) {
                ""
            } else {
                sealStringIfPossible("style_twin_user_self_names", serialized)
            }
        dataStore.edit { it[Keys.USER_SELF_NAMES] = sealed }
    }

    suspend fun setCloudOptInAcknowledged(acknowledged: Boolean) {
        dataStore.edit { it[Keys.CLOUD_OPT_IN_ACK] = acknowledged }
    }

    suspend fun incrementDailyAutoUsage(epochDay: Long): Int {
        var updatedCount = 0
        dataStore.edit { prefs ->
            val currentDay = prefs[Keys.AUTO_COUNT_DAY] ?: 0L
            val existingCount = if (currentDay == epochDay) (prefs[Keys.AUTO_COUNT_USED] ?: 0) else 0
            updatedCount = existingCount + 1
            prefs[Keys.AUTO_COUNT_DAY] = epochDay
            prefs[Keys.AUTO_COUNT_USED] = updatedCount
        }
        return updatedCount
    }

    suspend fun getWrappedDbKeyBlob(): ByteArray? {
        val encoded = dataStore.data.first()[Keys.WRAPPED_DB_KEY_B64] ?: return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }

    suspend fun saveWrappedDbKeyBlob(blob: ByteArray) {
        val encoded = Base64.getEncoder().encodeToString(blob)
        dataStore.edit { it[Keys.WRAPPED_DB_KEY_B64] = encoded }
    }

    suspend fun clearWrappedDbKeyBlob() {
        dataStore.edit { it.remove(Keys.WRAPPED_DB_KEY_B64) }
    }

    suspend fun getWrappedCloudApiKeyBlob(): ByteArray? {
        val encoded = dataStore.data.first()[Keys.WRAPPED_CLOUD_KEY_B64] ?: return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }

    suspend fun saveWrappedCloudApiKeyBlob(blob: ByteArray?) {
        dataStore.edit {
            if (blob == null) {
                it.remove(Keys.WRAPPED_CLOUD_KEY_B64)
            } else {
                it[Keys.WRAPPED_CLOUD_KEY_B64] = Base64.getEncoder().encodeToString(blob)
            }
        }
    }

    suspend fun wipeStyleTwinFeaturePrefsPreservingDbKey() {
        dataStore.edit { prefs ->
            val dbKeyBlob = prefs[Keys.WRAPPED_DB_KEY_B64]
            prefs.clear()
            if (dbKeyBlob != null) {
                prefs[Keys.WRAPPED_DB_KEY_B64] = dbKeyBlob
            }
        }
    }

    /** Returns `true` if any sensitive preference is stored in plaintext rather than `SYNV2:`. */
    suspend fun hasLegacyPlaintextSensitivePrefs(): Boolean {
        val prefs = dataStore.data.first()
        val sensitiveKeys =
            listOf(
                Keys.SELECTED_MODEL_PATH,
                Keys.SELECTED_MODEL_SHA256,
                Keys.SELECTED_EMBEDDER_PATH,
                Keys.SELECTED_EMBEDDER_SHA256,
                Keys.USER_SELF_NAMES,
            )
        return sensitiveKeys.any { key ->
            val v = prefs[key]
            !v.isNullOrEmpty() && !v.startsWith(ENVELOPE_V2_PREFIX)
        }
    }

    /**
     * Migrates sensitive plaintext entries to `SYNV2:` Envelope v2 (`DEK_PREFS`) and returns
     * a map of preference key name to plaintext value for decrypt-and-compare verification.
     */
    suspend fun migrateSensitivePrefsToV2(): Map<String, String> {
        val km = keyManager ?: return emptyMap()
        val prefs = dataStore.data.first()
        val snapshot = linkedMapOf<String, String>()
        val updates = mutableMapOf<Preferences.Key<String>, String>()
        for ((name, key) in sensitiveStringKeys()) {
            migrateSingleSensitivePref(km, name, key, prefs[key], snapshot, updates)
        }
        if (updates.isNotEmpty()) {
            dataStore.edit { mutable ->
                updates.forEach { (k, v) -> mutable[k] = v }
            }
        }
        return snapshot
    }

    private suspend fun migrateSingleSensitivePref(
        km: KeyManager,
        name: String,
        key: Preferences.Key<String>,
        raw: String?,
        snapshot: MutableMap<String, String>,
        updates: MutableMap<Preferences.Key<String>, String>,
    ) {
        if (raw.isNullOrEmpty()) return
        val plain = unsealStringIfNeeded(name, raw) ?: return
        snapshot[name] = plain
        if (!raw.startsWith(ENVELOPE_V2_PREFIX)) {
            sealPlainEntry(km, name, plain)?.let { updates[key] = it }
        }
    }

    private fun sensitiveStringKeys(): List<Pair<String, Preferences.Key<String>>> =
        listOf(
            "style_twin_model_path" to Keys.SELECTED_MODEL_PATH,
            "style_twin_model_sha256" to Keys.SELECTED_MODEL_SHA256,
            "style_twin_embedder_path" to Keys.SELECTED_EMBEDDER_PATH,
            "style_twin_embedder_sha256" to Keys.SELECTED_EMBEDDER_SHA256,
            "style_twin_user_self_names" to Keys.USER_SELF_NAMES,
        )

    private suspend fun sealPlainEntry(
        km: KeyManager,
        name: String,
        plain: String,
    ): String? {
        val plainBytes = plain.toByteArray(StandardCharsets.UTF_8)
        return try {
            val res = km.sealPreferenceValue(name, plainBytes)
            if (res is CryptoResult.Success) {
                ENVELOPE_V2_PREFIX + Base64.getEncoder().encodeToString(res.value)
            } else {
                null
            }
        } finally {
            plainBytes.fill(0)
        }
    }

    private suspend fun sealStringIfPossible(
        prefKey: String,
        value: String,
    ): String {
        val km = keyManager ?: return value
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        return try {
            when (val res = km.sealPreferenceValue(prefKey, bytes)) {
                is CryptoResult.Success -> ENVELOPE_V2_PREFIX + Base64.getEncoder().encodeToString(res.value)
                is CryptoResult.Failure ->
                    error("Failed to seal preference $prefKey: ${res.error}")
            }
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun unsealStringIfNeeded(
        prefKey: String,
        stored: String?,
    ): String? {
        if (stored == null) return null
        if (!stored.startsWith(ENVELOPE_V2_PREFIX)) return stored
        val km = keyManager ?: return null
        val blob =
            runCatching { Base64.getDecoder().decode(stored.removePrefix(ENVELOPE_V2_PREFIX)) }
                .getOrNull() ?: return null
        return when (val res = km.unsealPreferenceValue(prefKey, blob)) {
            is CryptoResult.Success -> {
                val plain = res.value
                try {
                    String(plain, StandardCharsets.UTF_8)
                } finally {
                    plain.fill(0)
                }
            }
            is CryptoResult.Failure -> {
                Timber.e("Fail closed: unable to unseal preference %s (%s)", prefKey, res.error)
                null
            }
        }
    }

    private object Keys {
        val STYLE_TWIN_ENABLED = booleanPreferencesKey("style_twin_enabled")
        val GLOBAL_PAUSE = booleanPreferencesKey("style_twin_global_pause")
        val DAILY_AUTO_CAP = intPreferencesKey("style_twin_daily_auto_cap")
        val RETENTION_DAYS = intPreferencesKey("style_twin_retention_days")
        val DISCLOSURE_ENABLED = booleanPreferencesKey("style_twin_disclosure_enabled")
        val DISCLOSURE_PREFIX = stringPreferencesKey("style_twin_disclosure_prefix")
        val ACCESSIBILITY_CAPTURE_ENABLED = booleanPreferencesKey("style_twin_a11y_capture")
        val SELECTED_MODEL_PATH = stringPreferencesKey("style_twin_model_path")
        val SELECTED_MODEL_SHA256 = stringPreferencesKey("style_twin_model_sha256")
        val SELECTED_EMBEDDER_PATH = stringPreferencesKey("style_twin_embedder_path")
        val SELECTED_EMBEDDER_SHA256 = stringPreferencesKey("style_twin_embedder_sha256")
        val PROVIDER_MODE = stringPreferencesKey("style_twin_provider_mode")
        val USER_SELF_NAMES = stringPreferencesKey("style_twin_user_self_names")
        val AUTO_COUNT_DAY = longPreferencesKey("style_twin_auto_day")
        val AUTO_COUNT_USED = intPreferencesKey("style_twin_auto_used")
        val WRAPPED_DB_KEY_B64 = stringPreferencesKey("style_twin_wrapped_db_key")
        val WRAPPED_CLOUD_KEY_B64 = stringPreferencesKey("style_twin_wrapped_cloud_key")
        val CLOUD_OPT_IN_ACK = booleanPreferencesKey("style_twin_cloud_ack")
    }

    companion object {
        private const val ENVELOPE_V2_PREFIX = "SYNV2:"
    }
}
