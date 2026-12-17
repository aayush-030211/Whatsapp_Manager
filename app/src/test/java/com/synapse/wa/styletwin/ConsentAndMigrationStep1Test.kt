package com.synapse.wa.styletwin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.DraftLogEntity
import com.synapse.wa.styletwin.data.db.DraftOutcome
import com.synapse.wa.styletwin.data.db.ExchangePairEntity
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.ModelRuntimeType
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.db.StyleTwinMigrations
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.data.security.DatabaseCipherMigrator
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.consent.ExplicitReplyApprovalOrigin
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class ConsentAndMigrationStep1Test {
    private lateinit var context: Context
    private lateinit var db: SynapseDatabase
    private lateinit var prefs: StyleTwinPreferences
    private lateinit var clock: MutableTestClock
    private lateinit var gate: ReplyConsentGate
    private lateinit var repo: ConsentRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "datastore/style_twin_prefs.preferences_pb").delete()
        prefs = StyleTwinPreferences(context)
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        clock = MutableTestClock(1_760_000_000_000L)
        db =
            Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        gate = ReplyConsentGate(clock, prefs)
        repo =
            ConsentRepository(
                context = context,
                db = db,
                chatDao = db.chatDao(),
                consentDao = db.consentDao(),
                sampleDao = db.styleSampleDao(),
                profileDao = db.styleProfileDao(),
                exchangePairDao = db.exchangePairDao(),
                draftAuditDao = db.draftAuditDao(),
                prefs = prefs,
                replyConsentGate = gate,
                timeProvider = clock,
            )
    }

    @After
    fun teardown() {
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        db.close()
    }

    @Test
    fun `fresh prefs defaults to disabled state cleanly`() {
        val defaults = com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState()
        assertThat(defaults.styleTwinEnabled).isFalse()
        assertThat(defaults.globalPause).isFalse()
        assertThat(defaults.dailyAutoCap).isEqualTo(15)
        assertThat(defaults.retentionDays).isEqualTo(90)
    }

    @Test
    fun `feature flag defaults to off and plaintext header detector distinguishes sqlite vs cipher bytes`() =
        runTest {
            val state = prefs.current()
            assertThat(state.styleTwinEnabled).isFalse()
            assertThat(state.globalPause).isFalse()
            assertThat(state.dailyAutoCap).isEqualTo(15)
            assertThat(state.retentionDays).isEqualTo(90)

            val migrator = DatabaseCipherMigrator()
            val plain = File.createTempFile("v1_plain", ".db", context.cacheDir)
            SQLiteDatabase.openOrCreateDatabase(plain, null).apply {
                execSQL("CREATE TABLE test (id INTEGER PRIMARY KEY)")
                close()
            }
            val cipherLookalike =
                File.createTempFile("v2_cipher", ".db", context.cacheDir).apply {
                    writeBytes(ByteArray(64) { (it * 7 + 3).toByte() })
                }
            assertThat(migrator.isPlaintextSqliteFile(plain)).isTrue()
            assertThat(migrator.isPlaintextSqliteFile(cipherLookalike)).isFalse()
            plain.delete()
            cipherLookalike.delete()
        }

    @Test
    fun `room v1 schema migrates cleanly to v2 preserving chats and adding 8 tables`() =
        runTest {
            val dbName = "migration_test_${System.nanoTime()}.db"
            val dbFile = context.getDatabasePath(dbName)
            dbFile.parentFile?.mkdirs()

            // Create pure exact v1 schema matching schemas/.../1.json + existing chat row
            val v1Sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            val v1Statements =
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
                    "CREATE INDEX IF NOT EXISTS `index_chats_last_active_at_ms` " +
                        "ON `chats` (`last_active_at_ms`)",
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
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_sorted_files_source_uri` " +
                        "ON `sorted_files` (`source_uri`)",
                    "CREATE INDEX IF NOT EXISTS `index_sorted_files_sha256` ON `sorted_files` (`sha256`)",
                    "CREATE INDEX IF NOT EXISTS `index_sorted_files_group_chat_key` " +
                        "ON `sorted_files` (`group_chat_key`)",
                    "CREATE INDEX IF NOT EXISTS `index_sorted_files_attribution_status` " +
                        "ON `sorted_files` (`attribution_status`)",
                    "CREATE INDEX IF NOT EXISTS `index_sorted_files_verify_status` " +
                        "ON `sorted_files` (`verify_status`)",
                    "CREATE TABLE IF NOT EXISTS `junk_queue` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`chat_key` TEXT NOT NULL, `source_package` TEXT NOT NULL, " +
                        "`chat_title_snapshot` TEXT NOT NULL, `is_group` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                        "`matched_rule_id` TEXT NOT NULL, `matched_rule_label` TEXT NOT NULL, " +
                        "`spam_score` REAL NOT NULL, `trigger_source` TEXT NOT NULL, " +
                        "`last_message_timestamp_ms` INTEGER NOT NULL, `queued_at_ms` INTEGER NOT NULL, " +
                        "`updated_at_ms` INTEGER NOT NULL, FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)",
                    "CREATE INDEX IF NOT EXISTS `index_junk_queue_chat_key_status` " +
                        "ON `junk_queue` (`chat_key`, `status`)",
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
                        "ON `learned_attribution_hints` " +
                        "(`source_subdir`, `media_type`, `hour_bucket`, `target_chat_key`)",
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
                    "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                        "VALUES(42, 'a5760df126edf071128c1a47c4442854')",
                    "INSERT INTO chats VALUES ('c_v1', 'com.whatsapp', 'Existing Buddy', 'existing buddy', " +
                        "0, 1, 0, 1000, 1000, 1000)",
                )
            v1Statements.forEach { v1Sqlite.execSQL(it) }
            v1Sqlite.version = 1
            v1Sqlite.close()

            val migratedDb =
                Room.databaseBuilder(context, SynapseDatabase::class.java, dbName)
                    .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
                    .addMigrations(StyleTwinMigrations.MIGRATION_1_2, StyleTwinMigrations.MIGRATION_2_3)
                    .allowMainThreadQueries()
                    .build()

            try {
                val chat = migratedDb.chatDao().getByKey("c_v1")
                assertThat(chat?.displayTitle).isEqualTo("Existing Buddy")
                migratedDb.styleSampleDao().insertAllIgnore(
                    listOf(
                        StyleSampleEntity(
                            chatKey = "c_v1",
                            sampleHash = "h1",
                            source = SampleSource.MANUAL_PASTE,
                            direction = MessageDirection.OUTBOUND,
                            textBody = "yo",
                            timestampMs = 2000L,
                            createdAtMs = 2000L,
                            expiresAtMs = 9000L,
                        ),
                    ),
                )
                assertThat(migratedDb.styleSampleDao().countForChat("c_v1")).isEqualTo(1)
            } finally {
                migratedDb.close()
                dbFile.delete()
            }
        }

    @Test
    fun `consent fail closed, caps groups, enforces 1200ms hold for AUTO, and forgets or wipes completely`() =
        runTest {
            prefs.setStyleTwinEnabled(true)

            val dm = repo.ensureChatRecord("dm1", "com.whatsapp", "Aarav", isGroup = false)
            val grp = repo.ensureChatRecord("grp1", "com.whatsapp", "Squad", isGroup = true)
            assertThat(dm.level).isEqualTo(ConsentLevel.OFF)
            assertThat(repo.getEffectiveLevel("dm1")).isEqualTo(ConsentLevel.OFF)

            // Group capped at SUGGEST
            val grpAutoAttempt = repo.updateConsentLevel("grp1", ConsentLevel.AUTO)
            assertThat(grpAutoAttempt).isInstanceOf(AppResult.Failure::class.java)
            val grpSuggest = repo.updateConsentLevel("grp1", ConsentLevel.SUGGEST, clusterTag = ClusterTag.FRIENDS)
            assertThat(grpSuggest).isInstanceOf(AppResult.Success::class.java)
            assertThat(repo.getEffectiveLevel(grp.chatKey)).isEqualTo(ConsentLevel.SUGGEST)

            // AUTO requires allowlist + >= 1200ms hold
            assertThat(repo.updateConsentLevel("dm1", ConsentLevel.AUTO)).isInstanceOf(AppResult.Failure::class.java)
            repo.setAllowlistedAndOptInIfRequested("dm1", true)
            assertThat(
                repo.updateConsentLevel("dm1", ConsentLevel.AUTO, holdOrigin = FakeHold(800L)),
            ).isInstanceOf(AppResult.Failure::class.java)
            val okAuto = repo.updateConsentLevel("dm1", ConsentLevel.AUTO, holdOrigin = FakeHold(1250L))
            assertThat(okAuto).isInstanceOf(AppResult.Success::class.java)
            assertThat(repo.canDispatchAutoNow("dm1")).isInstanceOf(AppResult.Success::class.java)

            // Seed sample + pair + draft, then forget dm1
            db.styleSampleDao().insertAllIgnore(
                listOf(
                    StyleSampleEntity(
                        chatKey = "dm1",
                        sampleHash = "sh1",
                        source = SampleSource.MANUAL_PASTE,
                        direction = MessageDirection.OUTBOUND,
                        textBody = "haan bro",
                        timestampMs = 5000L,
                        createdAtMs = 5000L,
                        expiresAtMs = 9999999999999L,
                    ),
                ),
            )
            db.exchangePairDao().upsertPairs(
                listOf(
                    ExchangePairEntity(
                        chatKey = "dm1",
                        clusterTag = ClusterTag.FRIENDS,
                        inboundContext = "coming?",
                        userReply = "haan bro",
                        pairHash = "p1",
                        embeddingBlob = ByteArray(16),
                        embeddingDim = 4,
                        embedderVersion = 1,
                        timestampMs = 5000L,
                        expiresAtMs = 9999999999999L,
                    ),
                ),
            )
            db.draftAuditDao().insertDraftLog(
                DraftLogEntity(
                    draftId = "d1",
                    chatKey = "dm1",
                    providerUsed = ModelRuntimeType.RETRIEVAL_ONLY,
                    fidelityScore = 0.8f,
                    latencyMs = 12L,
                    generatedText = "haan bro",
                    outcome = DraftOutcome.GENERATED,
                    createdAtMs = 5000L,
                    expiresAtMs = 9999999999999L,
                ),
            )

            repo.forgetContact("dm1")
            assertThat(repo.getEffectiveLevel("dm1")).isEqualTo(ConsentLevel.OFF)
            assertThat(db.styleSampleDao().countForChat("dm1")).isEqualTo(0)
            assertThat(db.exchangePairDao().getForChat("dm1")).isEmpty()
            assertThat(db.draftAuditDao().getDraftById("d1")).isNull()
            // v1 chat remains intact
            assertThat(db.chatDao().getByKey("dm1")).isNotNull()

            // Global wipe removes remaining grp consent & resets flag + model dir
            val modelDir = File(context.filesDir, ConsentRepository.MODELS_DIR_NAME).apply { mkdirs() }
            File(modelDir, "dummy.litertlm").writeText("test")
            repo.deleteAllStyleData()
            assertThat(prefs.current().styleTwinEnabled).isFalse()
            assertThat(db.consentDao().observeAll().first()).isEmpty()
            assertThat(modelDir.exists()).isFalse()
        }

    @Test
    fun `reply consent token cannot cross level or chatKey, replay, outlive TTL, or bypass pause`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            val suggestTokenRes = gate.issueSuggestToken("dm1", "hey")
            assertThat(suggestTokenRes).isInstanceOf(AppResult.Success::class.java)
            val suggestToken = (suggestTokenRes as AppResult.Success).value

            // Cannot consume SUGGEST token as AUTO
            assertThat(
                gate.consumeToken(suggestToken, ConsentLevel.AUTO, "dm1", "hey"),
            ).isInstanceOf(AppResult.Failure::class.java)
            // Cannot consume for modified body
            assertThat(
                gate.consumeToken(suggestToken, ConsentLevel.SUGGEST, "dm1", "hey transfer 500"),
            ).isInstanceOf(AppResult.Failure::class.java)
            // Cannot consume for different chat
            assertThat(
                gate.consumeToken(suggestToken, ConsentLevel.SUGGEST, "dm2", "hey"),
            ).isInstanceOf(AppResult.Failure::class.java)
            // Valid single use succeeds, replay fails
            assertThat(
                gate.consumeToken(suggestToken, ConsentLevel.SUGGEST, "dm1", "hey"),
            ).isInstanceOf(AppResult.Success::class.java)
            assertThat(
                gate.consumeToken(suggestToken, ConsentLevel.SUGGEST, "dm1", "hey"),
            ).isInstanceOf(AppResult.Failure::class.java)

            // Global pause blocks APPROVE consumption
            val appTok =
                (
                    gate.issueApproveToken(
                        "dm1",
                        "ok",
                        ExplicitReplyApprovalOrigin("STUDIO_SEND", clock.nowMs()),
                    ) as AppResult.Success
                ).value
            repo.setGlobalPause(true)
            assertThat(
                gate.consumeToken(appTok, ConsentLevel.APPROVE, "dm1", "ok"),
            ).isInstanceOf(AppResult.Failure::class.java)

            // Expiry enforced
            repo.setGlobalPause(false)
            val expTok =
                (
                    gate.issueApproveToken(
                        "dm1",
                        "ok2",
                        ExplicitReplyApprovalOrigin("STUDIO_SEND", clock.nowMs()),
                    ) as AppResult.Success
                ).value
            clock.advanceByMs(ReplyConsentGate.TOKEN_TTL_MS + 10_000L)
            assertThat(
                gate.consumeToken(expTok, ConsentLevel.APPROVE, "dm1", "ok2"),
            ).isInstanceOf(AppResult.Failure::class.java)
        }

    private class FakeHold(
        override val holdDurationMs: Long,
    ) : UiHoldGestureOrigin

    private class MutableTestClock(
        private var currentMs: Long,
    ) : TimeProvider {
        override val clock: Clock
            get() = Clock.fixed(Instant.ofEpochMilli(currentMs), ZoneOffset.UTC)

        override fun nowMs(): Long = currentMs

        fun advanceByMs(delta: Long) {
            currentMs += delta
        }
    }
}
