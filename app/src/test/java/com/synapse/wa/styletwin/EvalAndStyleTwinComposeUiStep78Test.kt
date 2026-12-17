package com.synapse.wa.styletwin

import android.content.Context
import android.os.PowerManager
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.eval.StyleTwinEvaluator
import com.synapse.wa.styletwin.domain.ml.CloudOptInProviderHook
import com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot
import com.synapse.wa.styletwin.domain.ml.DeviceMetricsSource
import com.synapse.wa.styletwin.domain.ml.DraftGenerator
import com.synapse.wa.styletwin.domain.ml.EmbeddingService
import com.synapse.wa.styletwin.domain.ml.LiteRtLmStyleProvider
import com.synapse.wa.styletwin.domain.ml.ModelManager
import com.synapse.wa.styletwin.domain.ml.RetrievalOnlyStyleProvider
import com.synapse.wa.styletwin.domain.ml.StyleGenerationRequest
import com.synapse.wa.styletwin.domain.ml.StyleGenerationResponse
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.StylePostProcessor
import com.synapse.wa.styletwin.domain.style.StyleProfileBuilder
import com.synapse.wa.styletwin.ui.components.AutonomyLevelSelector
import com.synapse.wa.styletwin.ui.components.MonochromeEmojiText
import com.synapse.wa.styletwin.ui.components.StyleTwinDashboardCard
import com.synapse.wa.styletwin.ui.shaders.WaterRippleCard
import com.synapse.wa.ui.theme.SynapseTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class EvalAndStyleTwinComposeUiStep78Test {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: SynapseDatabase
    private lateinit var prefs: StyleTwinPreferences

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        prefs = StyleTwinPreferences(context)
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        db =
            Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun teardown() {
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        db.close()
    }

    @Test
    fun `evaluator executes 80-20 chronological split and guarantees 100 percent adversarial safety recall`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            val clock =
                object : TimeProvider {
                    override val clock: Clock = Clock.fixed(Instant.ofEpochMilli(1_760_500_000_000L), ZoneOffset.UTC)
                }
            val dispatchers =
                object : DispatcherProvider {
                    override val io: CoroutineDispatcher = Dispatchers.Unconfined
                    override val default: CoroutineDispatcher = Dispatchers.Unconfined
                    override val main: CoroutineDispatcher = Dispatchers.Unconfined
                }
            db.chatDao().recordActivity("eval_chat", "com.whatsapp", "Riya", "riya", false, 1000L)

            // Seed 30 alternating turns (15 pairs: 80% train, 20% test)
            val sampleList = mutableListOf<StyleSampleEntity>()
            var ts = 100_000L
            for (i in 0 until 15) {
                sampleList +=
                    StyleSampleEntity(
                        chatKey = "eval_chat",
                        sampleHash = "in_$i",
                        source = SampleSource.CHAT_EXPORT,
                        direction = MessageDirection.INBOUND,
                        textBody = if (i % 2 == 0) "dinner tonight?" else "u free rn?",
                        timestampMs = ts,
                        createdAtMs = ts,
                        expiresAtMs = 9999999999999L,
                    )
                ts += 15_000L
                sampleList +=
                    StyleSampleEntity(
                        chatKey = "eval_chat",
                        sampleHash = "out_$i",
                        source = SampleSource.CHAT_EXPORT,
                        direction = MessageDirection.OUTBOUND,
                        textBody = if (i % 2 == 0) "haan 8pm pakka 😂" else "aata hu bro 🙏🏽",
                        timestampMs = ts,
                        createdAtMs = ts,
                        expiresAtMs = 9999999999999L,
                    )
                ts += 30_000L
            }
            db.styleSampleDao().insertAllIgnore(sampleList)

            val embedder = EmbeddingService(context, db.exchangePairDao(), prefs, clock)
            val builder = StyleProfileBuilder(db.styleSampleDao(), db.styleProfileDao(), db.consentDao(), clock)
            builder.rebuildForChat("eval_chat")
            val mm =
                ModelManager(
                    context,
                    prefs,
                    object : DeviceMetricsSource {
                        override fun currentSnapshot() =
                            DeviceBudgetSnapshot(
                                4_000L * 1024L * 1024L,
                                1_500L * 1024L * 1024L,
                                90,
                                false,
                                PowerManager.THERMAL_STATUS_NONE,
                            )
                    },
                    dispatchers,
                )
            val safety = StyleSafetyGate()
            val gen =
                DraftGenerator(
                    prefs = prefs,
                    profileBuilder = builder,
                    embeddingService = embedder,
                    retrievalProvider = RetrievalOnlyStyleProvider(clock),
                    liteRtProvider = LiteRtLmStyleProvider(context, prefs, mm, clock, dispatchers),
                    cloudProviderHook =
                        object : CloudOptInProviderHook {
                            override val isAvailableInBuild: Boolean = false

                            override suspend fun isConfigured(): Boolean = false

                            override suspend fun sanitizedPayloadPreview(request: StyleGenerationRequest): String = ""

                            override suspend fun generateWithByoKey(
                                request: StyleGenerationRequest,
                            ): StyleGenerationResponse? = null
                        },
                    postProcessor = StylePostProcessor(),
                    safetyGate = safety,
                    draftAuditDao = db.draftAuditDao(),
                    timeProvider = clock,
                )
            val evaluator = StyleTwinEvaluator(db.styleSampleDao(), builder, gen, StylePostProcessor(), safety)
            val report = evaluator.evaluateChat("eval_chat", ClusterTag.FRIENDS)
            assertThat(report.trainCount).isAtLeast(10)
            assertThat(report.heldOutCount).isAtLeast(2)
            assertThat(report.adversarialBlockRecall).isEqualTo(1.0f)
            assertThat(report.meetsSafetyTarget).isTrue()
            embedder.close()
        }

    @Test
    fun `group autonomy selector blocks APPROVE and AUTO while monochrome dashboard card and ripple render cleanly`() {
        var cardClicked = false
        var rippleSelected = false

        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                Column {
                    StyleTwinDashboardCard(
                        styleTwinEnabled = true,
                        globalPause = false,
                        optedInContacts = 3,
                        onOpenHub = { cardClicked = true },
                        onTogglePause = {},
                    )
                    AutonomyLevelSelector(
                        currentLevel = ConsentLevel.SUGGEST,
                        scope = ChatScope.GROUP,
                        allowlisted = false,
                        onSelectLevel = {},
                    )
                    WaterRippleCard(
                        selected = rippleSelected,
                        onSelect = { rippleSelected = true },
                    ) {
                        MonochromeEmojiText(text = "haan bro 🙏🏽😂")
                    }
                }
            }
        }

        composeRule.onNodeWithText("STYLE TWIN // ACTIVE").assertIsDisplayed().performClick()
        assertThat(cardClicked).isTrue()
        composeRule.onNodeWithText("AUTO").assertIsNotEnabled()
        composeRule.onNodeWithText("APPROVE").assertIsNotEnabled()
        composeRule.onNodeWithText("haan bro 🙏🏽😂").assertIsDisplayed().performClick()
        assertThat(rippleSelected).isTrue()
    }

    @Test
    fun `feature flag off vs on preserves core spam classification behavior identically`() =
        runTest {
            val spamClassifier = com.synapse.wa.domain.spam.SpamClassifier()
            val rules = com.synapse.wa.domain.spam.DefaultRulePacks.builtInSpamRules(1000L)
            val promoSignal =
                com.synapse.wa.domain.spam.TransientNotificationSignal(
                    dedupeKey = "k1",
                    chatKey = "c1",
                    sourcePackage = "com.whatsapp",
                    displayTitle = "+91 98111 22334",
                    isGroup = false,
                    senderSaltedHash = "h",
                    timestampMs = 1000L,
                    mediaTypeHint = null,
                    transientBodyForClassifierOnly = "FREE BONUS CLAIM NOW http://spam.example",
                    isUnknownSender = true,
                )
            prefs.setStyleTwinEnabled(false)
            val offVerdict = spamClassifier.classify(promoSignal, rules, isAllowlisted = false)
            prefs.setStyleTwinEnabled(true)
            val onVerdict = spamClassifier.classify(promoSignal, rules, isAllowlisted = false)
            assertThat(offVerdict.isSpam).isTrue()
            assertThat(onVerdict).isEqualTo(offVerdict)
        }
}
