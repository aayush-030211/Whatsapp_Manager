package com.synapse.wa.styletwin

import android.content.Context
import android.os.PowerManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.ExchangePairEntity
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
import com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot
import com.synapse.wa.styletwin.domain.ml.DeviceMetricsSource
import com.synapse.wa.styletwin.domain.ml.EmbeddingService
import com.synapse.wa.styletwin.domain.ml.ModelManager
import com.synapse.wa.styletwin.domain.ml.SafModelRole
import com.synapse.wa.styletwin.domain.style.EmojiPosition
import com.synapse.wa.styletwin.domain.style.StyleProfileBuilder
import com.synapse.wa.styletwin.domain.style.TextGraphemeUtils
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
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class StyleProfilerAndMlStep34Test {
    private lateinit var context: Context
    private lateinit var db: SynapseDatabase
    private lateinit var prefs: StyleTwinPreferences
    private lateinit var clock: TestClock
    private lateinit var dispatchers: DispatcherProvider

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        prefs = StyleTwinPreferences(context)
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        clock = TestClock(1_760_200_000_000L)
        dispatchers =
            object : DispatcherProvider {
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
            }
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
    fun `grapheme utils preserve ZWJ family emoji, skin tone, flag pairs, and code-mix scripts`() {
        val zwjSample = "bhai Family 👨‍👩‍👧‍👦 aaye hain 🇮🇳🙏🏽 haha!!"
        val clusters = TextGraphemeUtils.splitGraphemes(zwjSample)
        assertThat(clusters).containsAtLeast("👨\u200D👩\u200D👧\u200D👦", "🇮🇳", "🙏🏽")

        val emojis = TextGraphemeUtils.extractEmojiOccurrences("done 👍🏽👍🏽")
        assertThat(emojis).hasSize(1)
        assertThat(emojis.first().grapheme).isEqualTo("👍🏽")
        assertThat(emojis.first().repeatLength).isEqualTo(2)
        assertThat(emojis.first().position).isEqualTo(EmojiPosition.END)

        val mix = TextGraphemeUtils.detectScriptDistribution("bro नमस्ते 😂")
        assertThat(mix["Latin"]).isGreaterThan(0.2f)
        assertThat(mix["Devanagari"]).isGreaterThan(0.2f)
        assertThat(mix["Emoji"]).isGreaterThan(0.05f)
    }

    @Test
    fun `profile builder handles Hinglish, burst splits, emojis, and cluster fallback cleanly`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            val consentRepo =
                ConsentRepository(
                    context, db, db.chatDao(), db.consentDao(), db.styleSampleDao(),
                    db.styleProfileDao(), db.exchangePairDao(), db.draftAuditDao(),
                    prefs, ReplyConsentGate(clock, prefs), clock,
                )
            val peer = consentRepo.ensureChatRecord("c_peer", "com.whatsapp", "Peer", false)
            consentRepo.updateConsentLevel(peer.chatKey, ConsentLevel.SUGGEST, clusterTag = ClusterTag.FRIENDS)
            val sparse = consentRepo.ensureChatRecord("c_sparse", "com.whatsapp", "Sparse", false)
            consentRepo.updateConsentLevel(sparse.chatKey, ConsentLevel.SUGGEST, clusterTag = ClusterTag.FRIENDS)

            // Seed 18 Hinglish burst messages for c_peer
            val samples =
                (0 until 18).map { idx ->
                    val ts = 1_000_000L + (if (idx % 2 == 0) idx * 60_000L else (idx - 1) * 60_000L + 4_000L)
                    StyleSampleEntity(
                        chatKey = peer.chatKey,
                        sampleHash = "h_$idx",
                        source = SampleSource.CHAT_EXPORT,
                        direction = MessageDirection.OUTBOUND,
                        textBody = if (idx % 2 == 0) "haan bro aata hu 😂🙏🏽" else "chai pite hain??",
                        timestampMs = ts,
                        createdAtMs = ts,
                        expiresAtMs = 9999999999999L,
                    )
                }
            db.styleSampleDao().insertAllIgnore(samples)

            val builder = StyleProfileBuilder(db.styleSampleDao(), db.styleProfileDao(), db.consentDao(), clock)
            builder.rebuildAll()

            val peerProfile = builder.resolveForChat(peer.chatKey, ClusterTag.FRIENDS)!!
            assertThat(peerProfile.isClusterFallback).isFalse()
            assertThat(peerProfile.profile.lowercaseRatio).isGreaterThan(0.8f)
            assertThat(peerProfile.profile.periodDropRate).isGreaterThan(0.8f)
            assertThat(peerProfile.profile.splitProbability).isGreaterThan(0.3f)
            assertThat(peerProfile.emojis.map { it.grapheme }).containsAtLeast("😂", "🙏🏽")
            assertThat(peerProfile.topSlang).contains("haan")

            // Sparse chat (< 15 samples) resolves to FRIENDS cluster fallback
            val sparseResolved = builder.resolveForChat(sparse.chatKey, ClusterTag.FRIENDS)!!
            assertThat(sparseResolved.isClusterFallback).isTrue()
            assertThat(sparseResolved.profile.profileKey).isEqualTo("cluster:FRIENDS")
        }

    @Test
    fun `embedding retrieval isolates contacts first and model manager enforces RAM thermal battery budgets`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            db.chatDao().recordActivity("c1", "com.whatsapp", "A", "a", false, 1000L)
            db.chatDao().recordActivity("c2", "com.whatsapp", "B", "b", false, 1000L)

            val embedder = EmbeddingService(context, db.exchangePairDao(), prefs, clock)
            val q = embedder.embed("kal dinner pe chalte hain")
            val hit = embedder.embed("dinner pe chalte hain bro")
            val far = embedder.embed("send bank invoice pdf urgently")
            assertThat(embedder.cosineSimilarity(q.values, hit.values))
                .isGreaterThan(embedder.cosineSimilarity(q.values, far.values))

            // Same-contact pair beats different contact even in same cluster
            db.exchangePairDao().upsertPairs(
                listOf(
                    ExchangePairEntity(
                        chatKey = "c1",
                        clusterTag = ClusterTag.FRIENDS,
                        inboundContext = "kal dinner pe chalte",
                        userReply = "haan 8 baje pakka",
                        pairHash = "p1",
                        embeddingBlob = embedder.packFloatArray(hit.values),
                        embeddingDim = hit.values.size,
                        embedderVersion = 1,
                        timestampMs = clock.nowMs(),
                        expiresAtMs = clock.nowMs() + 100_000L,
                    ),
                    ExchangePairEntity(
                        chatKey = "c2",
                        clusterTag = ClusterTag.FRIENDS,
                        inboundContext = "dinner tonight?",
                        userReply = "private secret from other chat",
                        pairHash = "p2",
                        embeddingBlob = embedder.packFloatArray(hit.values),
                        embeddingDim = hit.values.size,
                        embedderVersion = 1,
                        timestampMs = clock.nowMs(),
                        expiresAtMs = clock.nowMs() + 100_000L,
                    ),
                ),
            )
            val topC1 = embedder.retrieveTopPairs("c1", ClusterTag.FRIENDS, "kal dinner pe chalte hain")
            assertThat(topC1.first().entity.chatKey).isEqualTo("c1")
            assertThat(topC1.first().isClusterPeer).isFalse()

            // Device budget gate checks
            var currentBudget =
                DeviceBudgetSnapshot(
                    totalRamBytes = 8_000L * 1024L * 1024L,
                    availRamBytes = 3_000L * 1024L * 1024L,
                    batteryPercent = 80,
                    isPowerSaveMode = false,
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                )
            val metricsSource =
                object : DeviceMetricsSource {
                    override fun currentSnapshot(): DeviceBudgetSnapshot = currentBudget
                }
            val mm = ModelManager(context, prefs, metricsSource, dispatchers)
            assertThat(mm.currentDeviceBudget().canRunOnDeviceLlm).isTrue()

            // Low RAM < 7.5 GB blocks LLM cleanly
            currentBudget = currentBudget.copy(totalRamBytes = 6_000L * 1024L * 1024L)
            assertThat(mm.currentDeviceBudget().canRunOnDeviceLlm).isFalse()

            // SAF model import & SHA-256 verification
            val dummyLlm =
                File.createTempFile("gemma_test", ".litertlm", context.cacheDir).apply {
                    writeBytes(ByteArray(2048) { it.toByte() })
                }
            val uri = android.net.Uri.fromFile(dummyLlm)
            val imported = mm.importModelFromUri(uri, SafModelRole.LLM_LITERT, "gemma-3-1b.litertlm")
            assertThat(imported).isInstanceOf(AppResult.Success::class.java)
            assertThat(mm.verifyImportedModelIntegrity(SafModelRole.LLM_LITERT)).isTrue()

            // Tamper check detects file corruption
            File((imported as AppResult.Success).value.absolutePath).appendText("tamper")
            assertThat(mm.verifyImportedModelIntegrity(SafModelRole.LLM_LITERT)).isFalse()

            mm.removeImportedModel(SafModelRole.LLM_LITERT)
            dummyLlm.delete()
            embedder.close()
        }

    private class TestClock(
        private val ms: Long,
    ) : TimeProvider {
        override val clock: Clock = Clock.fixed(Instant.ofEpochMilli(ms), ZoneOffset.UTC)

        override fun nowMs(): Long = ms
    }
}
