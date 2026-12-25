package com.synapse.wa.crypto

import android.content.Context
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.data.prefs.PrefsDataStoreRegistry
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.data.security.DatabaseCipherMigrator
import com.synapse.wa.styletwin.data.security.KeystoreMasterKeyManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Crash-safe, journaled, idempotent two-phase migration coordinator upgrading v1 Keystore
 * blobs and plaintext DataStore entries to Envelope v2 (`DEK_DB`, `DEK_PREFS`, `DEK_IDENTITY`,
 * `DEK_CLOUD_BYO`) backed by StrongBox/TEE KEKs, with automatic rollback on pre-verification
 * failures and defensive cleanup of legacy v1/RSA Keystore aliases.
 */
@Singleton
class CryptoMigrationCoordinator
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val keyManager: DefaultKeyManager,
        private val kekBackend: KekBackend,
        private val synapsePrefs: SynapsePreferencesDataStore,
        private val styleTwinPrefs: StyleTwinPreferences,
        private val cipherMigrator: DatabaseCipherMigrator,
        private val legacyKeyManager: KeystoreMasterKeyManager,
        private val kdfService: KdfService,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) {
        private val migrationMutex = Mutex()
        private val secureRandom = SecureRandom()

        /** Reads the current crash-safe migration journal from disk. */
        fun readJournal(): MigrationJournal {
            val file = journalFile()
            if (!file.exists()) return MigrationJournal()
            return runCatching {
                val json = JSONObject(file.readText(StandardCharsets.UTF_8))
                MigrationJournal(
                    journalId = json.optString("journalId", MigrationJournal.DEFAULT_JOURNAL_ID),
                    phase =
                        runCatching {
                            MigrationPhase.valueOf(json.optString("phase", MigrationPhase.IDLE.name))
                        }.getOrDefault(MigrationPhase.IDLE),
                    backupDirPath = json.optString("backupDirPath").takeIf { it.isNotBlank() },
                    backupManifestSha256 = json.optString("backupManifestSha256").takeIf { it.isNotBlank() },
                    updatedAtMs = json.optLong("updatedAtMs", 0L),
                    lastError = json.optString("lastError").takeIf { it.isNotBlank() },
                )
            }.getOrDefault(MigrationJournal())
        }

        /**
         * Executes or resumes the two-phase v1 -> v2 migration idempotently.
         *
         * @param stopAfterPhaseForTest optional fault-injection point for deterministic crash tests.
         */
        suspend fun runMigrationIfNeeded(
            stopAfterPhaseForTest: MigrationPhase? = null,
        ): CryptoResult<MigrationReport> =
            withContext(dispatchers.io) {
                migrationMutex.withLock {
                    runMigrationLocked(stopAfterPhaseForTest)
                }
            }

        /**
         * Rolls back from an active `crypto_mig_bak` staging snapshot if a crash occurred before
         * [MigrationPhase.VERIFIED].
         */
        suspend fun rollbackIfInterrupted(): Boolean =
            withContext(dispatchers.io) {
                migrationMutex.withLock {
                    val current = readJournal()
                    if (current.phase == MigrationPhase.BACKUP_CREATED ||
                        current.phase == MigrationPhase.REWRAPPED_V2
                    ) {
                        rollbackFromJournal(current, "Interrupted at ${current.phase}")
                        true
                    } else {
                        false
                    }
                }
            }

        private suspend fun runMigrationLocked(stopAfterPhaseForTest: MigrationPhase?): CryptoResult<MigrationReport> {
            val existingJournal = readJournal()
            keyManager.updateMigrationPhase(existingJournal.phase)

            if (existingJournal.phase == MigrationPhase.COMPLETED && isFullyMigrated()) {
                return CryptoResult.Success(
                    MigrationReport(
                        finalPhase = MigrationPhase.COMPLETED,
                        migratedFromLegacy = false,
                        verifiedEntries = 0,
                        cleanedLegacyAliases = 0,
                        protectionLevel = keyManager.currentStorageProtectionLevel(),
                    ),
                )
            }

            if (existingJournal.phase == MigrationPhase.BACKUP_CREATED ||
                existingJournal.phase == MigrationPhase.REWRAPPED_V2
            ) {
                rollbackFromJournal(existingJournal, "Recovered from pre-verification interruption")
            }

            if (existingJournal.phase == MigrationPhase.VERIFIED ||
                existingJournal.phase == MigrationPhase.LEGACY_CLEANED
            ) {
                return finishCleanupPhase(existingJournal, verifiedEntries = 0, migratedFromLegacy = true)
            }

            val dbFile = context.getDatabasePath(SynapseDatabase.DB_NAME)
            val datastoreDir = File(context.filesDir, "datastore")
            val hasStylePrefsFile = File(datastoreDir, "style_twin_prefs.preferences_pb").exists()
            val hasSynapsePrefsFile = File(datastoreDir, "synapse_prefs.preferences_pb").exists()
            val legacyDbBlob = if (hasStylePrefsFile) styleTwinPrefs.getWrappedDbKeyBlob() else null
            val hasLegacySalt = if (hasSynapsePrefsFile) synapsePrefs.hasLegacyPlaintextSalt() else false
            val hasLegacyStPrefs =
                if (hasStylePrefsFile) styleTwinPrefs.hasLegacyPlaintextSensitivePrefs() else false
            val hasLegacyAlias = hasAnyLegacyKeystoreAlias()
            val isFreshInstall =
                !keyManager.hasDekStoreFile() &&
                    !dbFile.exists() &&
                    legacyDbBlob == null &&
                    !hasLegacySalt &&
                    !hasLegacyStPrefs &&
                    !hasLegacyAlias

            if (isFreshInstall) {
                val dbKeyRes = keyManager.getOrProvisionDatabaseKey()
                if (dbKeyRes is CryptoResult.Failure) {
                    return CryptoResult.Failure(
                        CryptoError.MigrationFailed(MigrationPhase.IDLE, null),
                    )
                }
                (dbKeyRes as CryptoResult.Success).value.fill(0)
                val completed =
                    MigrationJournal(
                        phase = MigrationPhase.COMPLETED,
                        updatedAtMs = timeProvider.nowMs(),
                    )
                persistJournal(completed)
                keyManager.updateMigrationPhase(MigrationPhase.COMPLETED)
                return CryptoResult.Success(
                    MigrationReport(
                        finalPhase = MigrationPhase.COMPLETED,
                        migratedFromLegacy = false,
                        verifiedEntries = 0,
                        cleanedLegacyAliases = 0,
                        protectionLevel = keyManager.currentStorageProtectionLevel(),
                    ),
                )
            }

            return executeTwoPhaseMigration(dbFile, legacyDbBlob, stopAfterPhaseForTest)
        }

        private suspend fun executeTwoPhaseMigration(
            dbFile: File,
            legacyDbBlob: ByteArray?,
            stopAfterPhaseForTest: MigrationPhase?,
        ): CryptoResult<MigrationReport> {
            val backupResult = createBackupSnapshot(dbFile)
            if (backupResult is CryptoResult.Failure) return backupResult
            var journal = (backupResult as CryptoResult.Success).value
            if (stopAfterPhaseForTest == MigrationPhase.BACKUP_CREATED) {
                return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.BACKUP_CREATED, null))
            }

            var dekDb: ByteArray? = null
            var legacyCloudKey: ByteArray? = null
            return try {
                val rewrapRes = performRewrapPhase(dbFile, legacyDbBlob, journal)
                if (rewrapRes is CryptoResult.Failure) {
                    rollbackFromJournal(journal, "Rewrap failed: ${rewrapRes.error}")
                    rewrapRes
                } else {
                    val ctx = (rewrapRes as CryptoResult.Success).value
                    dekDb = ctx.dekDb
                    legacyCloudKey = ctx.legacyCloudKey
                    journal = ctx.journal
                    verifyAndComplete(ctx, stopAfterPhaseForTest)
                }
            } finally {
                dekDb?.fill(0)
                legacyCloudKey?.fill(0)
            }
        }

        private suspend fun verifyAndComplete(
            ctx: RewrapContext,
            stopAfterPhaseForTest: MigrationPhase?,
        ): CryptoResult<MigrationReport> {
            if (stopAfterPhaseForTest == MigrationPhase.REWRAPPED_V2) {
                return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.REWRAPPED_V2, null))
            }
            val verifyRes =
                verifyMigratedState(
                    expectedDbDek = ctx.dekDb,
                    expectedSalt = ctx.expectedSalt,
                    expectedStylePrefs = ctx.expectedStylePrefs,
                    expectedCloudKey = ctx.legacyCloudKey,
                    journal = ctx.journal,
                )
            if (verifyRes is CryptoResult.Failure) {
                rollbackFromJournal(ctx.journal, "Verification failed: ${verifyRes.error}")
                return verifyRes
            }
            val verifiedOutcome = (verifyRes as CryptoResult.Success).value
            if (stopAfterPhaseForTest == MigrationPhase.VERIFIED) {
                return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.VERIFIED, null))
            }
            return finishCleanupPhase(
                journal = verifiedOutcome.first,
                verifiedEntries = verifiedOutcome.second,
                migratedFromLegacy = true,
            )
        }

        private fun createBackupSnapshot(dbFile: File): CryptoResult<MigrationJournal> =
            runCatching {
                val backupDir = File(context.filesDir, BACKUP_DIR_NAME)
                shredDirectory(backupDir)
                backupDir.mkdirs()

                val filesToCopy =
                    listOf(
                        dbFile to "synapse_wa.db",
                        File("${dbFile.absolutePath}-wal") to "synapse_wa.db-wal",
                        File("${dbFile.absolutePath}-shm") to "synapse_wa.db-shm",
                        File(context.filesDir, "datastore/synapse_prefs.preferences_pb") to
                            "synapse_prefs.preferences_pb",
                        File(context.filesDir, "datastore/style_twin_prefs.preferences_pb") to
                            "style_twin_prefs.preferences_pb",
                        File(context.filesDir, "${DefaultKeyManager.CRYPTO_DIR_NAME}/dek_store.bin") to
                            "dek_store.bin",
                    )
                val digestInput = StringBuilder()
                for ((src, destName) in filesToCopy) {
                    if (src.exists() && src.isFile) {
                        val dest = File(backupDir, destName)
                        src.copyTo(dest, overwrite = true)
                        val fileSha = kdfService.sha256(dest.readBytes()).joinToString("") { "%02x".format(it) }
                        digestInput.append(destName).append(':').append(fileSha).append('\n')
                    }
                }
                val manifestSha =
                    kdfService.sha256(digestInput.toString().toByteArray(StandardCharsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }

                val journal =
                    MigrationJournal(
                        phase = MigrationPhase.BACKUP_CREATED,
                        backupDirPath = backupDir.absolutePath,
                        backupManifestSha256 = manifestSha,
                        updatedAtMs = timeProvider.nowMs(),
                    )
                persistJournal(journal)
                keyManager.updateMigrationPhase(MigrationPhase.BACKUP_CREATED)
                CryptoResult.Success(journal)
            }.getOrElse { err ->
                CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.BACKUP_CREATED, err))
            }

        private suspend fun performRewrapPhase(
            dbFile: File,
            legacyDbBlob: ByteArray?,
            prevJournal: MigrationJournal,
        ): CryptoResult<RewrapContext> {
            val dekRes = resolveDatabaseDek(dbFile, legacyDbBlob)
            if (dekRes is CryptoResult.Failure) return dekRes
            val dekDb = (dekRes as CryptoResult.Success).value

            val legacyCloudBlob = styleTwinPrefs.getWrappedCloudApiKeyBlob()
            val legacyCloudPlain =
                if (legacyCloudBlob != null) legacyKeyManager.unsealLegacyV1Secret(legacyCloudBlob) else null

            val storeOk = ensureDekStoreProvisioned(dekDb, legacyCloudPlain)
            if (storeOk is CryptoResult.Failure) {
                dekDb.fill(0)
                legacyCloudPlain?.fill(0)
                return storeOk
            }

            val expectedSalt = synapsePrefs.migrateLocalSaltToV2()
            val expectedStylePrefs = styleTwinPrefs.migrateSensitivePrefsToV2()
            val nextJournal =
                prevJournal.copy(
                    phase = MigrationPhase.REWRAPPED_V2,
                    updatedAtMs = timeProvider.nowMs(),
                )
            persistJournal(nextJournal)
            keyManager.updateMigrationPhase(MigrationPhase.REWRAPPED_V2)

            return CryptoResult.Success(
                RewrapContext(
                    dekDb = dekDb,
                    legacyCloudKey = legacyCloudPlain,
                    expectedSalt = expectedSalt,
                    expectedStylePrefs = expectedStylePrefs,
                    journal = nextJournal,
                ),
            )
        }

        private fun resolveDatabaseDek(
            dbFile: File,
            legacyDbBlob: ByteArray?,
        ): CryptoResult<ByteArray> =
            when {
                keyManager.hasDekStoreFile() -> {
                    val res = keyManager.getDekCopyForVerification(KeyStoreScope.DB)
                    if (res is CryptoResult.Failure) {
                        CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.REWRAPPED_V2, null))
                    } else {
                        res
                    }
                }
                legacyDbBlob != null -> {
                    val unwrapped = legacyKeyManager.unsealLegacyV1Secret(legacyDbBlob)
                    if (unwrapped == null || unwrapped.size != DefaultKeyManager.DEK_BYTES) {
                        CryptoResult.Failure(
                            CryptoError.MigrationFailed(
                                MigrationPhase.REWRAPPED_V2,
                                IllegalStateException("Legacy v1 DEK_DB could not be unwrapped"),
                            ),
                        )
                    } else {
                        CryptoResult.Success(unwrapped)
                    }
                }
                dbFile.exists() && cipherMigrator.isPlaintextSqliteFile(dbFile) -> {
                    val key = ByteArray(DefaultKeyManager.DEK_BYTES).also { secureRandom.nextBytes(it) }
                    cipherMigrator.ensureEncryptedIfPlaintext(dbFile, key)
                    CryptoResult.Success(key)
                }
                dbFile.exists() && dbFile.length() > 0L ->
                    CryptoResult.Failure(
                        CryptoError.MigrationFailed(
                            MigrationPhase.REWRAPPED_V2,
                            IllegalStateException("Encrypted DB exists without v1 or v2 wrapped key"),
                        ),
                    )
                else ->
                    CryptoResult.Success(
                        ByteArray(DefaultKeyManager.DEK_BYTES).also { secureRandom.nextBytes(it) },
                    )
            }

        private suspend fun ensureDekStoreProvisioned(
            dekDb: ByteArray,
            legacyCloudPlain: ByteArray?,
        ): CryptoResult<Unit> {
            if (!keyManager.hasDekStoreFile()) {
                val provRes = keyManager.provisionFromMigratedKeys(dekDb, dekCloudByo = null)
                if (provRes is CryptoResult.Failure) {
                    return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.REWRAPPED_V2, null))
                }
            }
            if (legacyCloudPlain != null) {
                val sealedCloud =
                    keyManager.sealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, legacyCloudPlain)
                if (sealedCloud is CryptoResult.Failure) {
                    return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.REWRAPPED_V2, null))
                }
                styleTwinPrefs.saveWrappedCloudApiKeyBlob((sealedCloud as CryptoResult.Success).value)
            }
            return CryptoResult.Success(Unit)
        }

        private suspend fun verifyMigratedState(
            expectedDbDek: ByteArray,
            expectedSalt: String?,
            expectedStylePrefs: Map<String, String>,
            expectedCloudKey: ByteArray?,
            journal: MigrationJournal,
        ): CryptoResult<Pair<MigrationJournal, Int>> {
            val dbAndSaltRes = verifyDbAndSalt(expectedDbDek, expectedSalt)
            if (dbAndSaltRes is CryptoResult.Failure) return dbAndSaltRes
            val styleAndCloudRes = verifyStylePrefsAndCloudKey(expectedStylePrefs, expectedCloudKey)
            if (styleAndCloudRes is CryptoResult.Failure) return styleAndCloudRes

            val verifiedCount =
                (dbAndSaltRes as CryptoResult.Success).value +
                    (styleAndCloudRes as CryptoResult.Success).value
            val nextJournal =
                journal.copy(
                    phase = MigrationPhase.VERIFIED,
                    updatedAtMs = timeProvider.nowMs(),
                )
            persistJournal(nextJournal)
            keyManager.updateMigrationPhase(MigrationPhase.VERIFIED)
            return CryptoResult.Success(nextJournal to verifiedCount)
        }

        private suspend fun verifyDbAndSalt(
            expectedDbDek: ByteArray,
            expectedSalt: String?,
        ): CryptoResult<Int> {
            val actualDbRes = keyManager.getDekCopyForVerification(KeyStoreScope.DB)
            if (actualDbRes is CryptoResult.Failure) {
                return CryptoResult.Failure(CryptoError.MigrationFailed(MigrationPhase.VERIFIED, null))
            }
            val actualDbDek = (actualDbRes as CryptoResult.Success).value
            val dbMatch = actualDbDek.contentEquals(expectedDbDek)
            actualDbDek.fill(0)
            if (!dbMatch) {
                return CryptoResult.Failure(
                    CryptoError.MigrationFailed(
                        MigrationPhase.VERIFIED,
                        IllegalStateException("DEK_DB decrypt-and-compare mismatch"),
                    ),
                )
            }
            var count = 1
            if (expectedSalt != null) {
                if (synapsePrefs.readDecryptedLocalSaltForVerification() != expectedSalt) {
                    return CryptoResult.Failure(
                        CryptoError.MigrationFailed(
                            MigrationPhase.VERIFIED,
                            IllegalStateException("local_hash_salt decrypt-and-compare mismatch"),
                        ),
                    )
                }
                count++
            }
            return CryptoResult.Success(count)
        }

        private suspend fun verifyStylePrefsAndCloudKey(
            expectedStylePrefs: Map<String, String>,
            expectedCloudKey: ByteArray?,
        ): CryptoResult<Int> {
            var count = 0
            if (expectedStylePrefs.isNotEmpty()) {
                val actualState = styleTwinPrefs.current()
                val checks =
                    mapOf(
                        "style_twin_model_path" to actualState.selectedModelPath,
                        "style_twin_model_sha256" to actualState.selectedModelSha256,
                        "style_twin_embedder_path" to actualState.selectedEmbedderPath,
                        "style_twin_embedder_sha256" to actualState.selectedEmbedderSha256,
                        "style_twin_user_self_names" to actualState.userSelfNamesCsv,
                    )
                for ((k, expectedVal) in expectedStylePrefs) {
                    if (checks[k] != expectedVal) {
                        return CryptoResult.Failure(
                            CryptoError.MigrationFailed(
                                MigrationPhase.VERIFIED,
                                IllegalStateException("StyleTwin pref $k mismatch after migration"),
                            ),
                        )
                    }
                    count++
                }
            }
            if (expectedCloudKey != null) {
                val wrappedCloud = styleTwinPrefs.getWrappedCloudApiKeyBlob()
                val openedCloud =
                    if (wrappedCloud != null) {
                        keyManager.unsealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, wrappedCloud)
                    } else {
                        null
                    }
                val cloudBytes = (openedCloud as? CryptoResult.Success)?.value
                val cloudMatch = cloudBytes?.contentEquals(expectedCloudKey) == true
                cloudBytes?.fill(0)
                if (!cloudMatch) {
                    return CryptoResult.Failure(
                        CryptoError.MigrationFailed(
                            MigrationPhase.VERIFIED,
                            IllegalStateException("Cloud BYO key mismatch after migration"),
                        ),
                    )
                }
                count++
            }
            return CryptoResult.Success(count)
        }

        private suspend fun finishCleanupPhase(
            journal: MigrationJournal,
            verifiedEntries: Int,
            migratedFromLegacy: Boolean,
        ): CryptoResult<MigrationReport> {
            var cleanedAliases = 0
            if (legacyKeyManager.deleteLegacyV1Alias()) {
                cleanedAliases++
            }
            for (alias in kekBackend.listAliases()) {
                if (kekBackend.isLegacyRsaAlias(alias) && kekBackend.deleteAlias(alias)) {
                    cleanedAliases++
                }
            }
            styleTwinPrefs.clearWrappedDbKeyBlob()

            journal.backupDirPath?.let { path ->
                shredDirectory(File(path))
            }
            shredDirectory(File(context.filesDir, BACKUP_DIR_NAME))

            val cleanedJournal =
                journal.copy(
                    phase = MigrationPhase.LEGACY_CLEANED,
                    updatedAtMs = timeProvider.nowMs(),
                )
            persistJournal(cleanedJournal)

            val completed =
                MigrationJournal(
                    journalId = cleanedJournal.journalId,
                    phase = MigrationPhase.COMPLETED,
                    backupDirPath = null,
                    backupManifestSha256 = null,
                    updatedAtMs = timeProvider.nowMs(),
                    lastError = null,
                )
            persistJournal(completed)
            keyManager.updateMigrationPhase(MigrationPhase.COMPLETED)

            return CryptoResult.Success(
                MigrationReport(
                    finalPhase = MigrationPhase.COMPLETED,
                    migratedFromLegacy = migratedFromLegacy,
                    verifiedEntries = verifiedEntries,
                    cleanedLegacyAliases = cleanedAliases,
                    protectionLevel = keyManager.status().protectionLevel,
                ),
            )
        }

        private suspend fun rollbackFromJournal(
            journal: MigrationJournal,
            reason: String,
        ) {
            Timber.w("Rolling back v1->v2 migration: %s", reason)
            keyManager.clearCachedKeys()
            val backupDir = journal.backupDirPath?.let { File(it) } ?: File(context.filesDir, BACKUP_DIR_NAME)
            if (backupDir.exists()) {
                val dbTarget = context.getDatabasePath(SynapseDatabase.DB_NAME)
                val cryptoDir = File(context.filesDir, DefaultKeyManager.CRYPTO_DIR_NAME)

                restoreIfExists(File(backupDir, "synapse_wa.db"), dbTarget)
                restoreIfExists(File(backupDir, "synapse_wa.db-wal"), File("${dbTarget.absolutePath}-wal"))
                restoreIfExists(File(backupDir, "synapse_wa.db-shm"), File("${dbTarget.absolutePath}-shm"))
                PrefsDataStoreRegistry.restoreFromBackupFile(
                    context = context,
                    name = "synapse_prefs",
                    backupFile = File(backupDir, "synapse_prefs.preferences_pb"),
                )
                PrefsDataStoreRegistry.restoreFromBackupFile(
                    context = context,
                    name = "style_twin_prefs",
                    backupFile = File(backupDir, "style_twin_prefs.preferences_pb"),
                )
                val dekBak = File(backupDir, "dek_store.bin")
                val dekTarget = File(cryptoDir, DefaultKeyManager.DEK_STORE_FILENAME)
                if (dekBak.exists()) {
                    restoreIfExists(dekBak, dekTarget)
                } else {
                    dekTarget.delete()
                }
            }
            val rolledBack =
                MigrationJournal(
                    journalId = journal.journalId,
                    phase = MigrationPhase.ROLLED_BACK,
                    backupDirPath = null,
                    backupManifestSha256 = null,
                    updatedAtMs = timeProvider.nowMs(),
                    lastError = reason,
                )
            persistJournal(rolledBack)
            keyManager.updateMigrationPhase(MigrationPhase.ROLLED_BACK)
        }

        private suspend fun isFullyMigrated(): Boolean {
            if (!keyManager.hasDekStoreFile()) return false
            if (synapsePrefs.hasLegacyPlaintextSalt()) return false
            if (styleTwinPrefs.hasLegacyPlaintextSensitivePrefs()) return false
            return !hasAnyLegacyKeystoreAlias()
        }

        private fun hasAnyLegacyKeystoreAlias(): Boolean =
            kekBackend.hasAlias(DefaultKeyManager.LEGACY_V1_KEYSTORE_ALIAS) ||
                kekBackend.listAliases().any { kekBackend.isLegacyRsaAlias(it) }

        private fun restoreIfExists(
            src: File,
            dest: File,
        ) {
            if (src.exists() && src.isFile) {
                dest.parentFile?.mkdirs()
                src.copyTo(dest, overwrite = true)
            }
        }

        private fun persistJournal(journal: MigrationJournal) {
            val file = journalFile()
            file.parentFile?.mkdirs()
            val json =
                JSONObject().apply {
                    put("journalId", journal.journalId)
                    put("phase", journal.phase.name)
                    if (journal.backupDirPath != null) put("backupDirPath", journal.backupDirPath)
                    if (journal.backupManifestSha256 != null) {
                        put("backupManifestSha256", journal.backupManifestSha256)
                    }
                    put("updatedAtMs", journal.updatedAtMs)
                    if (journal.lastError != null) put("lastError", journal.lastError)
                }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.toString().toByteArray(StandardCharsets.UTF_8))
                out.fd.sync()
            }
            if (file.exists()) file.delete()
            check(tmp.renameTo(file)) { "Failed atomic journal rename" }
        }

        private fun journalFile(): File =
            File(File(context.filesDir, DefaultKeyManager.CRYPTO_DIR_NAME), JOURNAL_FILENAME)

        private fun shredDirectory(dir: File) {
            if (!dir.exists()) return
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    shredDirectory(child)
                } else {
                    runCatching {
                        if (child.isFile && child.length() in 1L..MAX_SHRED_BYTES) {
                            FileOutputStream(child).use { out ->
                                out.write(ByteArray(child.length().toInt()))
                                out.fd.sync()
                            }
                        }
                    }
                    child.delete()
                }
            }
            dir.delete()
        }

        private class RewrapContext(
            val dekDb: ByteArray,
            val legacyCloudKey: ByteArray?,
            val expectedSalt: String?,
            val expectedStylePrefs: Map<String, String>,
            val journal: MigrationJournal,
        )

        companion object {
            const val JOURNAL_FILENAME = "migration_journal.json"
            const val BACKUP_DIR_NAME = "crypto_mig_bak"
            private const val CLOUD_BYO_CONTEXT = "cloud_byo_api_key"
            private const val MAX_SHRED_BYTES = 4 * 1024 * 1024L
        }
    }
