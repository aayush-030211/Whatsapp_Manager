package com.synapse.wa.crypto

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.data.prefs.PrefsDataStoreRegistry
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.styletwin.data.db.StyleTwinMigrations
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.data.security.DatabaseCipherMigrator
import com.synapse.wa.styletwin.data.security.KeystoreMasterKeyManager
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
class KeyManagerAndMigrationTest {
    private lateinit var context: Context
    private lateinit var kekBackend: FakeKekBackend
    private lateinit var kdfService: DefaultKdfService
    private lateinit var aeadService: DefaultAeadService
    private lateinit var hybridKem: DefaultHybridKem
    private lateinit var hybridSigner: DefaultHybridSigner
    private lateinit var clock: FixedClock
    private lateinit var dispatchers: TestDispatcherProvider
    private lateinit var keyManager: DefaultKeyManager
    private lateinit var synapsePrefs: SynapsePreferencesDataStore
    private lateinit var styleTwinPrefs: StyleTwinPreferences

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        runBlocking { PrefsDataStoreRegistry.clearAllUnder(context.filesDir) }
        cleanupDiskState()
        kekBackend = FakeKekBackend(ProtectionLevel.STRONGBOX)
        kdfService = DefaultKdfService()
        aeadService = DefaultAeadService(kdfService)
        hybridKem = DefaultHybridKem(kdfService)
        hybridSigner = DefaultHybridSigner(kdfService)
        clock = FixedClock(1_765_000_000_000L)
        dispatchers = TestDispatcherProvider()
        keyManager =
            DefaultKeyManager(
                context = context,
                kekBackend = kekBackend,
                aeadService = aeadService,
                kdfService = kdfService,
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                timeProvider = clock,
                dispatchers = dispatchers,
            )
        synapsePrefs = SynapsePreferencesDataStore(context, keyManager)
        styleTwinPrefs = StyleTwinPreferences(context, keyManager)
    }

    @After
    fun teardown() {
        runBlocking { keyManager.cryptoShredAllData() }
        cleanupDiskState()
    }

    @Test
    fun `keyManager provisions StrongBox or TEE fallback, seals prefs, rotates, recovers, and shreds`() =
        runTest {
            val dbKey1 = (keyManager.getOrProvisionDatabaseKey() as CryptoResult.Success).value
            assertThat(dbKey1.size).isEqualTo(32)
            val snap1 = keyManager.status()
            assertThat(snap1.protectionLevel).isEqualTo(ProtectionLevel.STRONGBOX)
            assertThat(snap1.keyVersion).isEqualTo(1)
            assertThat(snap1.keyHealthState).isEqualTo(KeyHealthState.ACTIVE)

            // Seal & unseal preference with AAD context verification
            val plain = "secret_salt_abc123".toByteArray(StandardCharsets.UTF_8)
            val sealed = (keyManager.sealPreferenceValue("local_hash_salt", plain) as CryptoResult.Success).value
            val opened = (keyManager.unsealPreferenceValue("local_hash_salt", sealed) as CryptoResult.Success).value
            assertThat(opened).isEqualTo(plain)
            val wrongCtx = keyManager.unsealPreferenceValue("wrong_key", sealed)
            assertThat(wrongCtx).isInstanceOf(CryptoResult.Failure::class.java)

            // Live rotation increments version, replaces DB DEK, deletes old KEK alias, preserves prefs DEK
            var hookCalled = false
            keyManager.registerDatabaseRekeyHook { newBytes ->
                hookCalled = newBytes.size == 32 && !newBytes.contentEquals(dbKey1)
                true
            }
            val rot = (keyManager.rotateAllKeys() as CryptoResult.Success).value
            assertThat(rot.newKeyVersion).isEqualTo(2)
            assertThat(rot.rekeyedDatabase).isTrue()
            assertThat(hookCalled).isTrue()
            assertThat(kekBackend.hasAlias(DefaultKeyManager.STORAGE_KEK_ALIAS_V2)).isFalse()

            val dbKey2 = (keyManager.getOrProvisionDatabaseKey() as CryptoResult.Success).value
            assertThat(dbKey2).isNotEqualTo(dbKey1)
            val openedAfterRot =
                (keyManager.unsealPreferenceValue("local_hash_salt", sealed) as CryptoResult.Success).value
            assertThat(openedAfterRot).isEqualTo(plain)

            // Biometric CryptoObject & KeyPermanentlyInvalidatedException recovery preserves DEK_DB
            val bioCipher = (keyManager.createBiometricUnlockCipher() as CryptoResult.Success).value
            val bioSealed =
                (keyManager.sealWithBiometricKey(bioCipher, "dna_secret".toByteArray()) as CryptoResult.Success).value
            val bioDecrypt = (keyManager.createBiometricDecryptCipherFor(bioSealed) as CryptoResult.Success).value
            val bioPlain = (keyManager.unsealWithBiometricKey(bioDecrypt, bioSealed) as CryptoResult.Success).value
            assertThat(String(bioPlain, StandardCharsets.UTF_8)).isEqualTo("dna_secret")

            kekBackend.simulateBiometricInvalidated = true
            val invalidatedRes = keyManager.createBiometricUnlockCipher()
            assertThat(invalidatedRes).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat((invalidatedRes as CryptoResult.Failure).error)
                .isInstanceOf(CryptoError.KeyInvalidated::class.java)
            assertThat(keyManager.status().recoveryState).isEqualTo(KeyRecoveryState.BIOMETRIC_KEY_INVALIDATED)

            kekBackend.simulateBiometricInvalidated = false
            assertThat(keyManager.recoverInvalidatedBiometricKey()).isInstanceOf(CryptoResult.Success::class.java)
            assertThat(keyManager.status().recoveryState).isEqualTo(KeyRecoveryState.HEALTHY)
            val dbKeyAfterBioRecovery = (keyManager.getOrProvisionDatabaseKey() as CryptoResult.Success).value
            assertThat(dbKeyAfterBioRecovery).isEqualTo(dbKey2)

            // Irreversible crypto-shredding destroys KEKs, dek_store.bin, identity_keys.bin, prefs
            assertThat(keyManager.getDeviceIdentity()).isInstanceOf(CryptoResult.Success::class.java)
            assertThat(keyManager.cryptoShredAllData()).isInstanceOf(CryptoResult.Success::class.java)
            assertThat(kekBackend.listAliases()).isEmpty()
            assertThat(File(context.filesDir, "crypto/dek_store.bin").exists()).isFalse()
            assertThat(File(context.filesDir, "crypto/identity_keys.bin").exists()).isFalse()
            assertThat(keyManager.status().keyHealthState).isEqualTo(KeyHealthState.SHREDDED)
        }

    @Test
    fun `missing storage KEK against existing dek_store fails closed without generating blank key`() =
        runTest {
            val origKey = (keyManager.getOrProvisionDatabaseKey() as CryptoResult.Success).value
            assertThat(origKey.size).isEqualTo(32)
            keyManager.clearCachedKeys()
            kekBackend.deleteAlias(DefaultKeyManager.STORAGE_KEK_ALIAS_V2)

            val res = keyManager.getOrProvisionDatabaseKey()
            assertThat(res).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat((res as CryptoResult.Failure).error)
                .isInstanceOf(CryptoError.StorageKeyUnavailable::class.java)
            assertThat(keyManager.status().recoveryState).isEqualTo(KeyRecoveryState.STORAGE_KEY_UNAVAILABLE)
        }

    @Test
    fun `room MIGRATION_2_3 preserves v2 rows and creates crypto audit, peer, and replay tables`() =
        runTest {
            val dbName = "mig_v2_v3_${System.nanoTime()}.db"
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()

            val v2Sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            createExactV2Schema(v2Sqlite)
            v2Sqlite.execSQL(
                "INSERT INTO chats VALUES ('c_v2', 'com.whatsapp', 'Priya', 'priya', 0, 1, 0, 100, 100, 100)",
            )
            v2Sqlite.version = 2
            v2Sqlite.close()

            val migrated =
                Room.databaseBuilder(context, SynapseDatabase::class.java, dbName)
                    .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
                    .addMigrations(StyleTwinMigrations.MIGRATION_1_2, StyleTwinMigrations.MIGRATION_2_3)
                    .allowMainThreadQueries()
                    .build()
            try {
                assertThat(migrated.chatDao().getByKey("c_v2")?.displayTitle).isEqualTo("Priya")
                migrated.cryptoAuditDao().insert(
                    CryptoAuditEventEntity(
                        timestampMs = 5000L,
                        eventType = CryptoEventType.KEY_CREATED.name,
                        suiteId = CryptoSuite.LOCAL_AES256GCM_HKDF.id,
                        protectionLevel = ProtectionLevel.TEE.name,
                        outcome = "SUCCESS",
                        detail = "Migrated v2->v3",
                    ),
                )
                assertThat(migrated.cryptoAuditDao().getRecent(10)).hasSize(1)
                migrated.importedArchiveReplayDao().insert(
                    ImportedArchiveReplayEntity(
                        archiveId = "arch-1",
                        createdAtMs = 4000L,
                        importedAtMs = 5000L,
                        senderDeviceKeyId = "dev1",
                        suiteId = CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM.id,
                    ),
                )
                assertThat(migrated.importedArchiveReplayDao().exists("arch-1")).isTrue()
            } finally {
                migrated.close()
                dbFile.delete()
            }
        }

    @Test
    fun `journaled migration upgrades legacy v1 secrets, cleans RSA aliases, and recovers from crashes`() =
        runTest {
            val v1DbDek = ByteArray(32) { (it + 11).toByte() }
            val v1CloudKey = "AIza-test-byo-key".toByteArray(StandardCharsets.UTF_8)
            val v1MasterKey = kekBackend.createPlainKey("synapse_wa_style_twin_master_aes_gcm")
            kekBackend.createPlainKey("synapse_rsa_legacy_key")

            // Seed v1 prefs (plaintext salt + plaintext self names + v1 wrapped DB/cloud blobs)
            val plainSynapsePrefs = SynapsePreferencesDataStore(context)
            val plainStylePrefs = StyleTwinPreferences(context)
            val legacySalt = plainSynapsePrefs.getOrCreateLocalSalt()
            plainStylePrefs.setUserSelfNames(listOf("Aarav", "Me"))
            plainStylePrefs.setSelectedModel("/data/user/0/model.litertlm", "abcd1234")
            plainStylePrefs.saveWrappedDbKeyBlob(sealLegacyBlob(v1MasterKey, v1DbDek))
            plainStylePrefs.saveWrappedCloudApiKeyBlob(sealLegacyBlob(v1MasterKey, v1CloudKey))

            val legacyMgrSpy = spyk(KeystoreMasterKeyManager(context, styleTwinPrefs, keyManager))
            every { legacyMgrSpy.unsealLegacyV1Secret(any()) } answers {
                val blob = firstArg<ByteArray>()
                unsealLegacyBlob(v1MasterKey, blob)
            }
            every { legacyMgrSpy.deleteLegacyV1Alias() } answers {
                kekBackend.deleteAlias(DefaultKeyManager.LEGACY_V1_KEYSTORE_ALIAS)
            }

            val coordinator =
                CryptoMigrationCoordinator(
                    context = context,
                    keyManager = keyManager,
                    kekBackend = kekBackend,
                    synapsePrefs = synapsePrefs,
                    styleTwinPrefs = styleTwinPrefs,
                    cipherMigrator = DatabaseCipherMigrator(),
                    legacyKeyManager = legacyMgrSpy,
                    kdfService = kdfService,
                    timeProvider = clock,
                    dispatchers = dispatchers,
                )

            // 1. Simulate crash at BACKUP_CREATED -> next run rolls back cleanly and succeeds
            val crash1 = coordinator.runMigrationIfNeeded(stopAfterPhaseForTest = MigrationPhase.BACKUP_CREATED)
            assertThat(crash1).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat(coordinator.readJournal().phase).isEqualTo(MigrationPhase.BACKUP_CREATED)

            // Simulate crash at REWRAPPED_V2 after rollback recovery
            assertThat(coordinator.rollbackIfInterrupted()).isTrue()
            assertThat(coordinator.readJournal().phase).isEqualTo(MigrationPhase.ROLLED_BACK)

            val crash2 = coordinator.runMigrationIfNeeded(stopAfterPhaseForTest = MigrationPhase.REWRAPPED_V2)
            assertThat(crash2).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat(coordinator.readJournal().phase).isEqualTo(MigrationPhase.REWRAPPED_V2)

            // Simulate crash at VERIFIED -> next run resumes LEGACY_CLEANED -> COMPLETED
            assertThat(coordinator.rollbackIfInterrupted()).isTrue()
            val crash3 = coordinator.runMigrationIfNeeded(stopAfterPhaseForTest = MigrationPhase.VERIFIED)
            assertThat(crash3).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat(coordinator.readJournal().phase).isEqualTo(MigrationPhase.VERIFIED)

            val completed = (coordinator.runMigrationIfNeeded() as CryptoResult.Success).value
            assertThat(completed.finalPhase).isEqualTo(MigrationPhase.COMPLETED)
            assertThat(completed.cleanedLegacyAliases).isAtLeast(2)

            // Verify legacy aliases removed, DEK_DB preserved, prefs encrypted & readable
            assertThat(kekBackend.hasAlias("synapse_rsa_legacy_key")).isFalse()
            assertThat(kekBackend.hasAlias(DefaultKeyManager.LEGACY_V1_KEYSTORE_ALIAS)).isFalse()
            val migratedDbKey = (keyManager.getOrProvisionDatabaseKey() as CryptoResult.Success).value
            assertThat(migratedDbKey).isEqualTo(v1DbDek)
            assertThat(synapsePrefs.hasLegacyPlaintextSalt()).isFalse()
            assertThat(synapsePrefs.getOrCreateLocalSalt()).isEqualTo(legacySalt)
            assertThat(styleTwinPrefs.hasLegacyPlaintextSensitivePrefs()).isFalse()
            val stState = styleTwinPrefs.current()
            assertThat(stState.userSelfNames).containsExactly("Aarav", "Me")
            assertThat(stState.selectedModelPath).isEqualTo("/data/user/0/model.litertlm")

            val cloudBlob = styleTwinPrefs.getWrappedCloudApiKeyBlob()!!
            val unsealedCloud =
                (
                    keyManager.unsealForScope(KeyStoreScope.CLOUD_BYO, "cloud_byo_api_key", cloudBlob)
                        as CryptoResult.Success
                ).value
            assertThat(unsealedCloud).isEqualTo(v1CloudKey)

            // Idempotent repeat call
            val second = (coordinator.runMigrationIfNeeded() as CryptoResult.Success).value
            assertThat(second.finalPhase).isEqualTo(MigrationPhase.COMPLETED)
            assertThat(second.migratedFromLegacy).isFalse()
        }

    private fun sealLegacyBlob(
        key: SecretKey,
        plaintext: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ct.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
        }
    }

    private fun unsealLegacyBlob(
        key: SecretKey,
        blob: ByteArray,
    ): ByteArray? =
        runCatching {
            val ivLen = blob[0].toInt() and 0xFF
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val ct = blob.copyOfRange(1 + ivLen, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        }.getOrNull()

    private fun cleanupDiskState() {
        File(context.filesDir, "crypto").deleteRecursively()
        File(context.filesDir, "crypto_mig_bak").deleteRecursively()
        File(context.filesDir, "datastore").deleteRecursively()
        context.getDatabasePath(SynapseDatabase.DB_NAME).delete()
    }

    private fun createExactV2Schema(db: SQLiteDatabase) {
        createV1CoreTables(db)
        createV2StyleTwinTables(db)
    }

    private fun createV1CoreTables(db: SQLiteDatabase) {
        val stmts =
            listOf(
                "CREATE TABLE IF NOT EXISTS `chats` (`chat_key` TEXT NOT NULL, " +
                    "`source_package` TEXT NOT NULL, `display_title` TEXT NOT NULL, " +
                    "`normalized_title` TEXT NOT NULL, `is_group` INTEGER NOT NULL, " +
                    "`is_allowlisted` INTEGER NOT NULL, `is_pinned_exempt` INTEGER NOT NULL, " +
                    "`last_active_at_ms` INTEGER NOT NULL, `created_at_ms` INTEGER NOT NULL, " +
                    "`updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`chat_key`))",
                "CREATE INDEX IF NOT EXISTS `index_chats_source_package_normalized_title` " +
                    "ON `chats` (`source_package`, `normalized_title`)",
                "CREATE INDEX IF NOT EXISTS `index_chats_is_group` ON `chats` (`is_group`)",
                "CREATE INDEX IF NOT EXISTS `index_chats_is_allowlisted` ON `chats` (`is_allowlisted`)",
                "CREATE INDEX IF NOT EXISTS `index_chats_last_active_at_ms` ON `chats` (`last_active_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `sorted_files` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`source_uri` TEXT NOT NULL, `source_path` TEXT NOT NULL, `dest_path` TEXT NOT NULL, " +
                    "`group_chat_key` TEXT, `assigned_group_title` TEXT NOT NULL, " +
                    "`sanitized_folder_name` TEXT NOT NULL, `media_type` TEXT NOT NULL, " +
                    "`size_bytes` INTEGER NOT NULL, `sha256` TEXT NOT NULL, " +
                    "`is_duplicate_skipped` INTEGER NOT NULL, `is_moved_source_deleted` INTEGER NOT NULL, " +
                    "`attribution_status` TEXT NOT NULL, `attribution_confidence` REAL NOT NULL, " +
                    "`attribution_reason` TEXT NOT NULL, `source_modified_at_ms` INTEGER NOT NULL, " +
                    "`sorted_at_ms` INTEGER NOT NULL, `verify_status` TEXT NOT NULL, " +
                    "FOREIGN KEY(`group_chat_key`) REFERENCES `chats`(`chat_key`) " +
                    "ON UPDATE NO ACTION ON DELETE SET NULL)",
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_sorted_files_source_uri` ON `sorted_files` (`source_uri`)",
                "CREATE INDEX IF NOT EXISTS `index_sorted_files_sha256` ON `sorted_files` (`sha256`)",
                "CREATE INDEX IF NOT EXISTS `index_sorted_files_group_chat_key` ON `sorted_files` (`group_chat_key`)",
                "CREATE INDEX IF NOT EXISTS `index_sorted_files_attribution_status` " +
                    "ON `sorted_files` (`attribution_status`)",
                "CREATE INDEX IF NOT EXISTS `index_sorted_files_verify_status` ON `sorted_files` (`verify_status`)",
                "CREATE TABLE IF NOT EXISTS `junk_queue` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`chat_key` TEXT NOT NULL, `source_package` TEXT NOT NULL, " +
                    "`chat_title_snapshot` TEXT NOT NULL, `is_group` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                    "`matched_rule_id` TEXT NOT NULL, `matched_rule_label` TEXT NOT NULL, " +
                    "`spam_score` REAL NOT NULL, `trigger_source` TEXT NOT NULL, " +
                    "`last_message_timestamp_ms` INTEGER NOT NULL, `queued_at_ms` INTEGER NOT NULL, " +
                    "`updated_at_ms` INTEGER NOT NULL, FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE INDEX IF NOT EXISTS `index_junk_queue_chat_key_status` ON `junk_queue` (`chat_key`, `status`)",
                "CREATE INDEX IF NOT EXISTS `index_junk_queue_status_queued_at_ms` " +
                    "ON `junk_queue` (`status`, `queued_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `spam_rules` (`rule_id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                    "`pattern` TEXT NOT NULL, `is_regex` INTEGER NOT NULL, `weight` REAL NOT NULL, " +
                    "`is_enabled` INTEGER NOT NULL, `is_built_in` INTEGER NOT NULL, " +
                    "`match_count` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`rule_id`))",
                "CREATE TABLE IF NOT EXISTS `ttl_rules` (`rule_id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                    "`target_type` TEXT NOT NULL, `retention_days` INTEGER NOT NULL, " +
                    "`is_enabled` INTEGER NOT NULL, `exclude_allowlisted` INTEGER NOT NULL, " +
                    "`exclude_pinned` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`rule_id`))",
                "CREATE TABLE IF NOT EXISTS `learned_attribution_hints` " +
                    "(`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source_subdir` TEXT NOT NULL, " +
                    "`media_type` TEXT NOT NULL, `hour_bucket` INTEGER NOT NULL, " +
                    "`target_chat_key` TEXT NOT NULL, `hit_count` INTEGER NOT NULL, " +
                    "`last_used_at_ms` INTEGER NOT NULL, FOREIGN KEY(`target_chat_key`) " +
                    "REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "`index_learned_attribution_hints_source_subdir_media_type_hour_bucket_target_chat_key` " +
                    "ON `learned_attribution_hints` (`source_subdir`, `media_type`, `hour_bucket`, `target_chat_key`)",
                "CREATE INDEX IF NOT EXISTS `index_learned_attribution_hints_target_chat_key` " +
                    "ON `learned_attribution_hints` (`target_chat_key`)",
                "CREATE TABLE IF NOT EXISTS `attribution_signals` " +
                    "(`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `chat_key` TEXT NOT NULL, " +
                    "`chat_title` TEXT NOT NULL, `source_package` TEXT NOT NULL, `is_group` INTEGER NOT NULL, " +
                    "`media_type_hint` TEXT, `posted_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL)",
                "CREATE INDEX IF NOT EXISTS `index_attribution_signals_posted_at_ms` " +
                    "ON `attribution_signals` (`posted_at_ms`)",
                "CREATE INDEX IF NOT EXISTS `index_attribution_signals_expires_at_ms` " +
                    "ON `attribution_signals` (`expires_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `cleanup_runs` (`run_id` TEXT NOT NULL, " +
                    "`started_at_ms` INTEGER NOT NULL, `finished_at_ms` INTEGER, `is_dry_run` INTEGER NOT NULL, " +
                    "`confirm_token_digest` TEXT NOT NULL, `requested_count` INTEGER NOT NULL, " +
                    "`deleted_count` INTEGER NOT NULL, `failed_count` INTEGER NOT NULL, " +
                    "`skipped_count` INTEGER NOT NULL, `status` TEXT NOT NULL, `abort_reason` TEXT, " +
                    "PRIMARY KEY(`run_id`))",
                "CREATE TABLE IF NOT EXISTS `cleanup_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`run_id` TEXT NOT NULL, `queue_item_id` INTEGER, `chat_key` TEXT NOT NULL, " +
                    "`chat_title_snapshot` TEXT NOT NULL, `source_package` TEXT NOT NULL, " +
                    "`outcome` TEXT NOT NULL, `selector_tier_used` TEXT NOT NULL, `failure_reason` TEXT, " +
                    "`attempted_at_ms` INTEGER NOT NULL, `duration_ms` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`run_id`) REFERENCES `cleanup_runs`(`run_id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE, " +
                    "FOREIGN KEY(`queue_item_id`) REFERENCES `junk_queue`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE SET NULL)",
                "CREATE INDEX IF NOT EXISTS `index_cleanup_items_run_id` ON `cleanup_items` (`run_id`)",
                "CREATE INDEX IF NOT EXISTS `index_cleanup_items_queue_item_id` " +
                    "ON `cleanup_items` (`queue_item_id`)",
            )
        stmts.forEach { db.execSQL(it) }
    }

    private fun createV2StyleTwinTables(db: SQLiteDatabase) {
        val stmts =
            listOf(
                "CREATE TABLE IF NOT EXISTS `style_consent_records` (`chat_key` TEXT NOT NULL, " +
                    "`contact_title_snapshot` TEXT NOT NULL, `scope` TEXT NOT NULL, `level` TEXT NOT NULL, " +
                    "`cluster_tag` TEXT NOT NULL, `disclosure_enabled` INTEGER NOT NULL, " +
                    "`capture_sent_enabled` INTEGER NOT NULL, `granted_at_ms` INTEGER, `revoked_at_ms` INTEGER, " +
                    "`updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`chat_key`), " +
                    "FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE INDEX IF NOT EXISTS `index_style_consent_records_level` ON `style_consent_records` (`level`)",
                "CREATE INDEX IF NOT EXISTS `index_style_consent_records_cluster_tag` " +
                    "ON `style_consent_records` (`cluster_tag`)",
                "CREATE INDEX IF NOT EXISTS `index_style_consent_records_updated_at_ms` " +
                    "ON `style_consent_records` (`updated_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `style_samples` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`chat_key` TEXT NOT NULL, `sample_hash` TEXT NOT NULL, `source` TEXT NOT NULL, " +
                    "`direction` TEXT NOT NULL, `text_body` TEXT NOT NULL, `is_sensitive_flagged` INTEGER NOT NULL, " +
                    "`timestamp_ms` INTEGER NOT NULL, `created_at_ms` INTEGER NOT NULL, " +
                    "`expires_at_ms` INTEGER NOT NULL, FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_samples_chat_key_sample_hash` " +
                    "ON `style_samples` (`chat_key`, `sample_hash`)",
                "CREATE INDEX IF NOT EXISTS `index_style_samples_chat_key_timestamp_ms` " +
                    "ON `style_samples` (`chat_key`, `timestamp_ms`)",
                "CREATE INDEX IF NOT EXISTS `index_style_samples_expires_at_ms` " +
                    "ON `style_samples` (`expires_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `style_profiles` (`profile_key` TEXT NOT NULL, " +
                    "`cluster_tag` TEXT NOT NULL, `sample_count` INTEGER NOT NULL, `median_length` INTEGER NOT NULL, " +
                    "`p75_length` INTEGER NOT NULL, `split_probability` REAL NOT NULL, " +
                    "`median_burst_parts` REAL NOT NULL, `lowercase_ratio` REAL NOT NULL, " +
                    "`period_drop_rate` REAL NOT NULL, `question_repeat_rate` REAL NOT NULL, " +
                    "`exclamation_rate` REAL NOT NULL, `elongation_rate` REAL NOT NULL, " +
                    "`emoji_per_msg_rate` REAL NOT NULL, `script_mix_json` TEXT NOT NULL, " +
                    "`top_slang_json` TEXT NOT NULL, `laugh_tokens_json` TEXT NOT NULL, " +
                    "`greetings_json` TEXT NOT NULL, `signoffs_json` TEXT NOT NULL, " +
                    "`updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`profile_key`))",
                "CREATE INDEX IF NOT EXISTS `index_style_profiles_cluster_tag` ON `style_profiles` (`cluster_tag`)",
                "CREATE INDEX IF NOT EXISTS `index_style_profiles_updated_at_ms` " +
                    "ON `style_profiles` (`updated_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `style_emoji_stats` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`profile_key` TEXT NOT NULL, `grapheme` TEXT NOT NULL, `usage_count` INTEGER NOT NULL, " +
                    "`inline_count` INTEGER NOT NULL, `end_count` INTEGER NOT NULL, " +
                    "`standalone_count` INTEGER NOT NULL, `repeat_count` INTEGER NOT NULL, " +
                    "`primary_context` TEXT NOT NULL, `updated_at_ms` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`profile_key`) REFERENCES `style_profiles`(`profile_key`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_emoji_stats_profile_key_grapheme` " +
                    "ON `style_emoji_stats` (`profile_key`, `grapheme`)",
                "CREATE INDEX IF NOT EXISTS `index_style_emoji_stats_profile_key_usage_count` " +
                    "ON `style_emoji_stats` (`profile_key`, `usage_count`)",
                "CREATE TABLE IF NOT EXISTS `style_exchange_pairs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`chat_key` TEXT NOT NULL, `cluster_tag` TEXT NOT NULL, `inbound_context` TEXT NOT NULL, " +
                    "`user_reply` TEXT NOT NULL, `pair_hash` TEXT NOT NULL, `embedding_blob` BLOB NOT NULL, " +
                    "`embedding_dim` INTEGER NOT NULL, `embedder_version` INTEGER NOT NULL, " +
                    "`feedback_weight` REAL NOT NULL, `timestamp_ms` INTEGER NOT NULL, " +
                    "`expires_at_ms` INTEGER NOT NULL, FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_exchange_pairs_chat_key_pair_hash` " +
                    "ON `style_exchange_pairs` (`chat_key`, `pair_hash`)",
                "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_chat_key_timestamp_ms` " +
                    "ON `style_exchange_pairs` (`chat_key`, `timestamp_ms`)",
                "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_cluster_tag` " +
                    "ON `style_exchange_pairs` (`cluster_tag`)",
                "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_expires_at_ms` " +
                    "ON `style_exchange_pairs` (`expires_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `style_draft_logs` (`draft_id` TEXT NOT NULL, " +
                    "`chat_key` TEXT NOT NULL, `provider_used` TEXT NOT NULL, `fidelity_score` REAL NOT NULL, " +
                    "`safety_blocked_reason` TEXT, `latency_ms` INTEGER NOT NULL, `generated_text` TEXT NOT NULL, " +
                    "`final_edited_text` TEXT, `outcome` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, " +
                    "`expires_at_ms` INTEGER NOT NULL, PRIMARY KEY(`draft_id`), " +
                    "FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE INDEX IF NOT EXISTS `index_style_draft_logs_chat_key_created_at_ms` " +
                    "ON `style_draft_logs` (`chat_key`, `created_at_ms`)",
                "CREATE INDEX IF NOT EXISTS `index_style_draft_logs_outcome` ON `style_draft_logs` (`outcome`)",
                "CREATE INDEX IF NOT EXISTS `index_style_draft_logs_expires_at_ms` " +
                    "ON `style_draft_logs` (`expires_at_ms`)",
                "CREATE TABLE IF NOT EXISTS `style_reply_audits` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`draft_id` TEXT NOT NULL, `chat_key` TEXT NOT NULL, `consent_level` TEXT NOT NULL, " +
                    "`consent_token_digest` TEXT NOT NULL, `delivery_channel` TEXT NOT NULL, " +
                    "`scheduled_delay_ms` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                    "`created_at_ms` INTEGER NOT NULL, `expires_at_ms` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`draft_id`) REFERENCES `style_draft_logs`(`draft_id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
                "CREATE INDEX IF NOT EXISTS `index_style_reply_audits_chat_key_created_at_ms` " +
                    "ON `style_reply_audits` (`chat_key`, `created_at_ms`)",
                "CREATE INDEX IF NOT EXISTS `index_style_reply_audits_draft_id` " +
                    "ON `style_reply_audits` (`draft_id`)",
                "CREATE INDEX IF NOT EXISTS `index_style_reply_audits_status` ON `style_reply_audits` (`status`)",
                "CREATE TABLE IF NOT EXISTS `style_typing_stats` (`chat_key` TEXT NOT NULL, " +
                    "`median_reply_latency_ms` INTEGER NOT NULL, `p25_reply_latency_ms` INTEGER NOT NULL, " +
                    "`p75_reply_latency_ms` INTEGER NOT NULL, `median_wpm` REAL NOT NULL, " +
                    "`pause_ratio` REAL NOT NULL, `correction_rate` REAL NOT NULL, " +
                    "`observation_count` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`chat_key`), FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
        stmts.forEach { db.execSQL(it) }
    }
}

internal class FakeKekBackend(
    private val level: ProtectionLevel,
) : KekBackend {
    private val keys = linkedMapOf<String, SecretKey>()
    private val secureRandom = SecureRandom()
    var simulateBiometricInvalidated: Boolean = false

    fun createPlainKey(alias: String): SecretKey {
        val gen = KeyGenerator.getInstance("AES").apply { init(256, secureRandom) }
        return gen.generateKey().also { keys[alias] = it }
    }

    override fun ensureStorageKek(alias: String): CryptoResult<ProtectionLevel> {
        keys.getOrPut(alias) { createPlainKey(alias) }
        return CryptoResult.Success(level)
    }

    override fun ensureBiometricKek(alias: String): CryptoResult<ProtectionLevel> {
        if (simulateBiometricInvalidated) {
            return CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
        }
        keys.getOrPut(alias) { createPlainKey(alias) }
        return CryptoResult.Success(level)
    }

    override fun createBiometricEncryptCipher(alias: String): CryptoResult<Cipher> {
        if (simulateBiometricInvalidated) {
            return CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
        }
        val key = keys.getOrPut(alias) { createPlainKey(alias) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return CryptoResult.Success(cipher)
    }

    override fun createBiometricDecryptCipher(
        alias: String,
        iv: ByteArray,
    ): CryptoResult<Cipher> {
        if (simulateBiometricInvalidated) {
            return CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true))
        }
        val key =
            keys[alias]
                ?: return CryptoResult.Failure(
                    CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, recoverable = true),
                )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return CryptoResult.Success(cipher)
    }

    override fun wrapWithStorageKek(
        alias: String,
        keyId: String,
        context: String,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray> {
        val key = keys.getOrPut(alias) { createPlainKey(alias) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return sealWithUnlockedCipher(cipher, keyId, context, plaintext)
    }

    override fun unwrapWithStorageKek(
        alias: String,
        expectedContext: String,
        envelopeBytes: ByteArray,
    ): CryptoResult<ByteArray> {
        val decoded = EnvelopeCodec.decode(envelopeBytes)
        if (decoded is CryptoResult.Failure) return decoded
        val env = (decoded as CryptoResult.Success).value
        val key =
            keys[alias]
                ?: return CryptoResult.Failure(CryptoError.StorageKeyUnavailable("Missing alias $alias"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, env.envelope.nonce))
        return unsealWithUnlockedCipher(cipher, expectedContext, envelopeBytes)
    }

    override fun sealWithUnlockedCipher(
        cipher: Cipher,
        keyId: String,
        context: String,
        plaintext: ByteArray,
    ): CryptoResult<ByteArray> {
        val prefix =
            EnvelopeCodec.buildHeaderPrefix(
                suiteId = CryptoSuite.LOCAL_AES256GCM_HKDF.id,
                flags = 0,
                keyIdBytes = keyId.toByteArray(StandardCharsets.UTF_8),
                kemPayload = ByteArray(0),
                kdfParams = ByteArray(0),
            )
        cipher.updateAAD(EnvelopeCodec.buildAad(prefix, context))
        val ct = cipher.doFinal(plaintext)
        return EnvelopeCodec.encode(
            CryptoEnvelope(
                magic = EnvelopeCodec.MAGIC_BYTES.copyOf(),
                version = EnvelopeCodec.VERSION_V2,
                suiteId = CryptoSuite.LOCAL_AES256GCM_HKDF.id,
                flags = 0,
                keyId = keyId,
                kemPayload = ByteArray(0),
                kdfParams = ByteArray(0),
                nonce = cipher.iv,
                ciphertextAndTag = ct,
            ),
        )
    }

    override fun unsealWithUnlockedCipher(
        cipher: Cipher,
        expectedContext: String,
        envelopeBytes: ByteArray,
    ): CryptoResult<ByteArray> {
        val decoded = EnvelopeCodec.decode(envelopeBytes)
        if (decoded is CryptoResult.Failure) return decoded
        val env = (decoded as CryptoResult.Success).value
        return runCatching {
            cipher.updateAAD(EnvelopeCodec.buildAad(env.headerPrefix, expectedContext))
            CryptoResult.Success(cipher.doFinal(env.envelope.ciphertextAndTag))
        }.getOrElse { err ->
            if (err is KeyPermanentlyInvalidatedException) {
                CryptoResult.Failure(CryptoError.KeyInvalidated(KeyStoreScope.IDENTITY, true))
            } else {
                CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
            }
        }
    }

    override fun extractEnvelopeNonce(envelopeBytes: ByteArray): CryptoResult<ByteArray> {
        val decoded = EnvelopeCodec.decode(envelopeBytes)
        if (decoded is CryptoResult.Failure) return decoded
        return CryptoResult.Success((decoded as CryptoResult.Success).value.envelope.nonce.copyOf())
    }

    override fun hasAlias(alias: String): Boolean = keys.containsKey(alias)

    override fun deleteAlias(alias: String): Boolean = keys.remove(alias) != null

    override fun listAliases(): List<String> = keys.keys.toList()

    override fun getProtectionLevel(alias: String): ProtectionLevel =
        if (keys.containsKey(alias)) level else ProtectionLevel.UNKNOWN

    override fun isLegacyRsaAlias(alias: String): Boolean = alias.startsWith("synapse_rsa_", ignoreCase = true)
}

internal class FixedClock(
    private var now: Long,
) : TimeProvider {
    override val clock: Clock
        get() = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)

    override fun nowMs(): Long = now
}

internal class TestDispatcherProvider : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Unconfined
    override val io: CoroutineDispatcher = Dispatchers.Unconfined
    override val default: CoroutineDispatcher = Dispatchers.Unconfined
}
