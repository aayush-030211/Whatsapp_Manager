package com.synapse.wa.styletwin

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.DraftOutcome
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
import com.synapse.wa.styletwin.domain.ml.DraftGenerator
import com.synapse.wa.styletwin.domain.ml.EmbeddingService
import com.synapse.wa.styletwin.domain.ml.FlavorCloudStyleProvider
import com.synapse.wa.styletwin.domain.ml.LiteRtLmStyleProvider
import com.synapse.wa.styletwin.domain.ml.ModelManager
import com.synapse.wa.styletwin.domain.ml.RetrievalOnlyStyleProvider
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.StylePostProcessor
import com.synapse.wa.styletwin.domain.style.StyleProfileBuilder
import com.synapse.wa.styletwin.ingest.AccessibilityCaptureCoordinator
import com.synapse.wa.styletwin.ingest.CaptureTextEvent
import com.synapse.wa.styletwin.ingest.ChatExportImporter
import com.synapse.wa.styletwin.ingest.ChatExportParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class ChatExportAndCaptureStep2Test {
    private lateinit var context: Context
    private lateinit var db: SynapseDatabase
    private lateinit var prefs: StyleTwinPreferences
    private lateinit var clock: FixedTestClock
    private lateinit var parser: ChatExportParser
    private lateinit var safetyGate: StyleSafetyGate
    private lateinit var consentRepo: ConsentRepository
    private lateinit var embeddingService: EmbeddingService
    private lateinit var importer: ChatExportImporter
    private lateinit var captureCoordinator: AccessibilityCaptureCoordinator

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        prefs = StyleTwinPreferences(context)
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        clock = FixedTestClock(1_760_100_000_000L)
        db =
            Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        val dispatchers =
            object : DispatcherProvider {
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
            }
        parser = ChatExportParser()
        safetyGate = StyleSafetyGate()
        val gate = ReplyConsentGate(clock, prefs)
        consentRepo =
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
        embeddingService = EmbeddingService(context, db.exchangePairDao(), prefs, clock)
        importer =
            ChatExportImporter(
                context = context,
                db = db,
                parser = parser,
                consentRepository = consentRepo,
                daos =
                    com.synapse.wa.styletwin.di.StyleTwinDaoBundle(
                        sampleDao = db.styleSampleDao(),
                        exchangePairDao = db.exchangePairDao(),
                        profileDao = db.styleProfileDao(),
                        draftAuditDao = db.draftAuditDao(),
                    ),
                embeddingService = embeddingService,
                safetyGate = safetyGate,
                prefs = prefs,
                timeProvider = clock,
                dispatchers = dispatchers,
            )
        captureCoordinator =
            AccessibilityCaptureCoordinator(
                prefs = prefs,
                consentDao = db.consentDao(),
                sampleDao = db.styleSampleDao(),
                profileDao = db.styleProfileDao(),
                safetyGate = safetyGate,
                timeProvider = clock,
            )
    }

    @After
    fun teardown() {
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        embeddingService.close()
        db.close()
    }

    @Test
    fun `parser handles android, ios narrow nbsp, multiline wraps, omitted media, and zip safety`() {
        val raw =
            "\uFEFF\u200E12/05/2025, 10:15\u202fpm - System notices skipped\n" +
                "12/05/2025, 10:16\u202fpm - WhatsApp: Messages and calls are end-to-end encrypted.\n" +
                "12/05/2025, 10:17\u202fpm - Kabir: bro lunch at 2?\n" +
                "still thinking tacos\n" +
                "12/05/2025, 10:18\u202fpm - Kabir: <Media omitted>\n" +
                "[12/05/25, 22:19:05] Aarav: haan done bro 😂\n" +
                "[12/05/25, 22:19:10] Aarav: picking up drinks rn\n"

        val parsed = parser.parse(ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)), "chat.txt")
        assertThat(parsed.messages).hasSize(3)
        assertThat(parsed.messages[0].body).isEqualTo("bro lunch at 2?\nstill thinking tacos")
        assertThat(parsed.omittedMediaCount).isEqualTo(1)
        assertThat(parsed.participantsSortedByCount.map { it.first }).containsExactly("Aarav", "Kabir")

        // ZIP roundtrip + traversal entry rejected cleanly
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.txt"))
            zos.write("12/05/2025, 10:17 pm - Evil: hacked".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("_chat.txt"))
            zos.write(raw.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val zipParsed = parser.parse(ByteArrayInputStream(baos.toByteArray()), "WhatsApp Chat.zip")
        assertThat(zipParsed.messages).hasSize(3)
    }

    @Test
    fun `selective export import obeys consent, deduplicates hashes, marks sensitive, and records edit feedback`() =
        runTest {
            val chat = consentRepo.ensureChatRecord("c_kabir", "com.whatsapp", "Kabir", isGroup = false)
            val raw =
                """
                12/05/2025, 10:17 pm - Kabir: coming over?
                12/05/2025, 10:18 pm - Me: haan 10 mins bro
                12/05/2025, 10:20 pm - Kabir: send otp 482910 fast
                12/05/2025, 10:21 pm - Me: never sharing 482910
                """.trimIndent()
            val preview = importer.previewExportText(raw)

            // Fails closed while OFF or feature flag disabled
            assertThat(
                importer.importParsedChat(preview, chat.chatKey, setOf("Me")),
            ).isInstanceOf(AppResult.Failure::class.java)

            prefs.setStyleTwinEnabled(true)
            assertThat(
                importer.importParsedChat(preview, chat.chatKey, setOf("Me")),
            ).isInstanceOf(AppResult.Failure::class.java)

            // Upgrade consent to LEARN_ONLY -> succeeds and dedupes
            consentRepo.updateConsentLevel(chat.chatKey, ConsentLevel.LEARN_ONLY, clusterTag = ClusterTag.FRIENDS)
            val res = importer.importParsedChat(preview, chat.chatKey, setOf("Me")) as AppResult.Success
            assertThat(res.value.samplesInserted).isEqualTo(4)
            assertThat(res.value.sensitiveFlaggedCount).isEqualTo(2)
            // Only the non-sensitive exchange pair gets indexed
            assertThat(res.value.pairsIndexed).isEqualTo(1)

            // Re-import duplicate -> 0 new inserts
            val dupRes = importer.importParsedChat(preview, chat.chatKey, setOf("Me")) as AppResult.Success
            assertThat(dupRes.value.samplesInserted).isEqualTo(0)

            // Feedback weight boost on EDITED draft
            val profileBuilder = StyleProfileBuilder(db.styleSampleDao(), db.styleProfileDao(), db.consentDao(), clock)
            val testDispatchers =
                object : DispatcherProvider {
                    override val io: CoroutineDispatcher = Dispatchers.Unconfined
                    override val default: CoroutineDispatcher = Dispatchers.Unconfined
                    override val main: CoroutineDispatcher = Dispatchers.Unconfined
                }
            val mm =
                ModelManager(
                    context = context,
                    prefs = prefs,
                    deviceMetrics =
                        object : com.synapse.wa.styletwin.domain.ml.DeviceMetricsSource {
                            override fun currentSnapshot() =
                                com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot(
                                    4_000L * 1024L * 1024L,
                                    1_500L * 1024L * 1024L,
                                    90,
                                    false,
                                    android.os.PowerManager.THERMAL_STATUS_NONE,
                                )
                        },
                    dispatchers = testDispatchers,
                )
            val draftGen =
                DraftGenerator(
                    prefs = prefs,
                    profileBuilder = profileBuilder,
                    embeddingService = embeddingService,
                    retrievalProvider = RetrievalOnlyStyleProvider(clock),
                    liteRtProvider = LiteRtLmStyleProvider(context, prefs, mm, clock, testDispatchers),
                    cloudProviderHook = FlavorCloudStyleProvider(),
                    postProcessor = StylePostProcessor(),
                    safetyGate = safetyGate,
                    draftAuditDao = db.draftAuditDao(),
                    timeProvider = clock,
                )
            val generated = draftGen.generateDraft(chat.chatKey, ClusterTag.FRIENDS, "coming over?")
            val fbRes =
                importer.recordDraftFeedback(
                    draftId = generated.draftId,
                    inboundContext = "coming over?",
                    outcome = DraftOutcome.EDITED,
                    finalEditedText = "omw bro 🚗",
                )
            assertThat(fbRes).isInstanceOf(AppResult.Success::class.java)
            val updatedPairs = db.exchangePairDao().getForChat(chat.chatKey)
            assertThat(updatedPairs.any { it.feedbackWeight == ChatExportImporter.WEIGHT_EDITED }).isTrue()
        }

    @Test
    fun `accessibility capture drops passwords, non-whatsapp packages, and unconsented contacts`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            prefs.setAccessibilityCaptureEnabled(true)
            consentRepo.ensureChatRecord("c_friend", "com.whatsapp", "Friend One", isGroup = false)
            consentRepo.updateConsentLevel(
                chatKey = "c_friend",
                requestedLevel = ConsentLevel.LEARN_ONLY,
                captureSentEnabled = true,
            )
            consentRepo.ensureChatRecord("c_other", "com.whatsapp", "NoCapture", isGroup = false)
            consentRepo.updateConsentLevel(
                chatKey = "c_other",
                requestedLevel = ConsentLevel.SUGGEST,
                captureSentEnabled = false,
            )

            // 1) Password field skipped completely
            assertThat(
                captureCoordinator.onEvent(
                    CaptureTextEvent(
                        "com.whatsapp",
                        "com.whatsapp:id/entry",
                        "EditText",
                        true,
                        "Friend One",
                        "secret123",
                        false,
                    ),
                ),
            ).isFalse()

            // 2) Non-WhatsApp package ignored
            assertThat(
                captureCoordinator.onEvent(
                    CaptureTextEvent("com.bank.app", "pin", "EditText", false, "Friend One", "transfer", true),
                ),
            ).isFalse()

            // 3) Chat without captureSentEnabled ignored
            captureCoordinator.onEvent(
                CaptureTextEvent(
                    "com.whatsapp",
                    "com.whatsapp:id/entry",
                    "EditText",
                    false,
                    "NoCapture",
                    "hello",
                    false,
                ),
            )
            assertThat(
                captureCoordinator.onEvent(
                    CaptureTextEvent(
                        "com.whatsapp",
                        "com.whatsapp:id/send",
                        "ImageButton",
                        false,
                        "NoCapture",
                        "",
                        true,
                    ),
                ),
            ).isFalse()

            // 4) Opted-in chat saves ONLY final sent message upon send click
            captureCoordinator.onEvent(
                CaptureTextEvent(
                    "com.whatsapp",
                    "com.whatsapp:id/entry",
                    "EditText",
                    false,
                    "Friend One",
                    "yo brooo",
                    false,
                ),
            )
            // Typing keystrokes are never persisted before send!
            assertThat(db.styleSampleDao().countForChat("c_friend")).isEqualTo(0)

            clock.advanceByMs(3_000L)
            assertThat(
                captureCoordinator.onEvent(
                    CaptureTextEvent(
                        "com.whatsapp",
                        "com.whatsapp:id/send",
                        "ImageButton",
                        false,
                        "Friend One",
                        "",
                        true,
                    ),
                ),
            ).isTrue()
            assertThat(db.styleSampleDao().countForChat("c_friend")).isEqualTo(1)
            assertThat(db.styleProfileDao().getTypingStat("c_friend")?.observationCount).isEqualTo(1)
        }

    private class FixedTestClock(
        private var ms: Long,
    ) : TimeProvider {
        override val clock: Clock
            get() = Clock.fixed(Instant.ofEpochMilli(ms), ZoneOffset.UTC)

        override fun nowMs(): Long = ms

        fun advanceByMs(delta: Long) {
            ms += delta
        }
    }
}
