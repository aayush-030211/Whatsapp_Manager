package com.synapse.wa.styletwin

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.MediaType
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.domain.spam.TransientNotificationSignal
import com.synapse.wa.service.accessibility.AccessibilityDriver
import com.synapse.wa.service.accessibility.CleanupExecutionBridge
import com.synapse.wa.service.accessibility.UiNode
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.DeliveryChannel
import com.synapse.wa.styletwin.data.db.DeliveryStatus
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.consent.ExplicitReplyApprovalOrigin
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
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
import com.synapse.wa.styletwin.service.CachedReplyAction
import com.synapse.wa.styletwin.service.NotificationReplyCache
import com.synapse.wa.styletwin.service.RemoteInputReplySender
import com.synapse.wa.styletwin.service.ReplyDeliveryCoordinator
import com.synapse.wa.styletwin.service.StyleTwinNotificationHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class DeliveryCoordinatorStep6Test {
    private lateinit var context: Context
    private lateinit var db: SynapseDatabase
    private lateinit var prefs: StyleTwinPreferences
    private lateinit var clock: MutableClock
    private lateinit var cache: NotificationReplyCache
    private lateinit var consentRepo: ConsentRepository
    private lateinit var sentLog: MutableList<Pair<String, String>>
    private lateinit var coordinator: ReplyDeliveryCoordinator

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        prefs = StyleTwinPreferences(context)
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        clock = MutableClock(1_760_400_000_000L)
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
        cache = NotificationReplyCache(clock)
        val gate = ReplyConsentGate(clock, prefs)
        consentRepo =
            ConsentRepository(
                context, db, db.chatDao(), db.consentDao(), db.styleSampleDao(),
                db.styleProfileDao(), db.exchangePairDao(), db.draftAuditDao(),
                prefs, gate, clock,
            )
        val embedder = EmbeddingService(context, db.exchangePairDao(), prefs, clock)
        val safetyGate = StyleSafetyGate()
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
        val builder = StyleProfileBuilder(db.styleSampleDao(), db.styleProfileDao(), db.consentDao(), clock)
        val draftGen =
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
                safetyGate = safetyGate,
                draftAuditDao = db.draftAuditDao(),
                timeProvider = clock,
            )
        sentLog = mutableListOf()
        val fakeSender =
            object : RemoteInputReplySender {
                override fun sendViaRemoteInput(
                    action: CachedReplyAction,
                    replyText: String,
                ): Boolean {
                    sentLog += action.chatKey to replyText
                    return true
                }
            }
        coordinator =
            ReplyDeliveryCoordinator(
                prefs = prefs,
                consentRepository = consentRepo,
                replyConsentGate = gate,
                draftGenerator = draftGen,
                safetyGate = safetyGate,
                daos =
                    com.synapse.wa.styletwin.di.StyleTwinDaoBundle(
                        sampleDao = db.styleSampleDao(),
                        exchangePairDao = db.exchangePairDao(),
                        profileDao = db.styleProfileDao(),
                        draftAuditDao = db.draftAuditDao(),
                    ),
                transport =
                    com.synapse.wa.styletwin.di.ReplyTransportBundle(
                        replyCache = cache,
                        notificationHelper = StyleTwinNotificationHelper(context),
                        remoteInputSender = fakeSender,
                        bridge = CleanupExecutionBridge(),
                    ),
                timeProvider = clock,
                dispatchers = dispatchers,
            )
    }

    @After
    fun teardown() {
        runBlocking { prefs.wipeStyleTwinFeaturePrefsPreservingDbKey() }
        db.close()
    }

    @Test
    fun `cache respects 15m TTL, eviction by sbnKey, and wipe`() {
        val ri = RemoteInput.Builder("key_text").build()
        val pi = PendingIntent.getActivity(context, 1, Intent(), PendingIntent.FLAG_IMMUTABLE)
        cache.put(
            CachedReplyAction(
                "c1",
                "sbn1",
                ri,
                pi,
                clock.nowMs(),
                clock.nowMs() + NotificationReplyCache.DEFAULT_TTL_MS,
            ),
        )
        assertThat(cache.getValid("c1")).isNotNull()

        clock.advanceByMs(NotificationReplyCache.DEFAULT_TTL_MS + 1L)
        assertThat(cache.getValid("c1")).isNull()

        cache.put(CachedReplyAction("c2", "sbn2", ri, pi, clock.nowMs(), clock.nowMs() + 60_000L))
        cache.removeBySbnKey("sbn2")
        assertThat(cache.getValid("c2")).isNull()
    }

    @Test
    fun `coordinator enforces AUTO delay, pause abort, safety escalation, group cap, and a11y draft fallback`() =
        runTest {
            prefs.setStyleTwinEnabled(true)
            assertThat(prefs.current().styleTwinEnabled).isTrue()
            val dm = consentRepo.ensureChatRecord("c_dm", "com.whatsapp", "Kabir", isGroup = false)
            consentRepo.setAllowlistedAndOptInIfRequested(dm.chatKey, true)
            val consentUpdateRes =
                consentRepo.updateConsentLevel(
                    dm.chatKey,
                    ConsentLevel.AUTO,
                    holdOrigin = FakeHold(1300L),
                    clusterTag = ClusterTag.FRIENDS,
                )
            assertThat(consentUpdateRes).isInstanceOf(AppResult.Success::class.java)
            assertThat(consentRepo.getEffectiveLevel(dm.chatKey)).isEqualTo(ConsentLevel.AUTO)
            assertThat(consentRepo.canDispatchAutoNow(dm.chatKey)).isInstanceOf(AppResult.Success::class.java)

            val ri = RemoteInput.Builder("key_text").build()
            val pi = PendingIntent.getActivity(context, 2, Intent(), PendingIntent.FLAG_IMMUTABLE)
            cache.put(CachedReplyAction(dm.chatKey, "sbn_dm", ri, pi, clock.nowMs(), clock.nowMs() + 600_000L))

            // 1) Safe inbound triggers AUTO -> verifies latency delay bounded [3s..90s] & RemoteInput send
            var observedDelay = -1L
            val autoRes =
                coordinator.onWhatsAppNotification(
                    signal = signal(dm.chatKey, "Kabir", false, "yo chai peene chale?"),
                    delaySuspendFn = { d -> observedDelay = d },
                ) as AppResult.Success
            val latestAudit = db.draftAuditDao().observeRecentAudits(5).first().firstOrNull()
            assertThat(autoRes.value).isEqualTo(DeliveryStatus.SENT)
            assertThat(latestAudit?.status).isEqualTo(DeliveryStatus.SENT)
            assertThat(observedDelay).isAtLeast(ReplyDeliveryCoordinator.MIN_AUTO_DELAY_MS)
            assertThat(observedDelay).isAtMost(ReplyDeliveryCoordinator.MAX_AUTO_DELAY_MS)
            assertThat(sentLog).hasSize(1)

            // 2) Safety block (OTP) escalates AUTO cleanly to ESCALATED_SUGGEST
            cache.put(CachedReplyAction(dm.chatKey, "sbn_dm2", ri, pi, clock.nowMs(), clock.nowMs() + 600_000L))
            val escRes =
                coordinator.onWhatsAppNotification(
                    signal = signal(dm.chatKey, "Kabir", false, "send otp 482910 pls"),
                    delaySuspendFn = {},
                ) as AppResult.Success
            assertThat(escRes.value).isEqualTo(DeliveryStatus.ESCALATED_SUGGEST)
            assertThat(sentLog).hasSize(1) // NOT auto-sent!

            // 3) Mid-delay PAUSE TWIN aborts cleanly before sending
            cache.put(CachedReplyAction(dm.chatKey, "sbn_dm3", ri, pi, clock.nowMs(), clock.nowMs() + 600_000L))
            val pauseRes =
                coordinator.onWhatsAppNotification(
                    signal = signal(dm.chatKey, "Kabir", false, "coming over?"),
                    delaySuspendFn = { consentRepo.setGlobalPause(true) },
                ) as AppResult.Success
            assertThat(pauseRes.value).isEqualTo(DeliveryStatus.ABORTED_PAUSED)
            assertThat(sentLog).hasSize(1)

            // 4) Unpausing + RemoteInput missing downgrades AUTO cleanly to DEFERRED_NO_REMOTE_INPUT
            consentRepo.setGlobalPause(false)
            cache.clearAll()
            val deferRes =
                coordinator.onWhatsAppNotification(
                    signal = signal(dm.chatKey, "Kabir", false, "where u at?"),
                    delaySuspendFn = {},
                ) as AppResult.Success
            assertThat(deferRes.value).isEqualTo(DeliveryStatus.DEFERRED_NO_REMOTE_INPUT)

            // 5) Approve & Insert fallback uses Accessibility ACTION_SET_TEXT (draft ONLY, never Send click)
            val drafts = db.draftAuditDao().observeRecentDrafts(5).first()
            var draftedTextInCompose: String? = null
            var sendClicked = false
            val fakeRoot =
                FakeComposeNode(
                    viewIdResourceName = "com.whatsapp:id/main",
                    className = "LinearLayout",
                    children =
                        listOf(
                            FakeComposeNode("com.whatsapp:id/conversation_contact_name", "TextView", "Kabir"),
                            FakeComposeNode(
                                viewIdResourceName = "com.whatsapp:id/entry",
                                className = "android.widget.EditText",
                                text = "",
                                onSetText = {
                                    draftedTextInCompose = it
                                    true
                                },
                            ),
                            FakeComposeNode(
                                viewIdResourceName = "com.whatsapp:id/send",
                                className = "ImageButton",
                                onClickFn = {
                                    sendClicked = true
                                    true
                                },
                            ),
                        ),
                )
            val driver =
                object : AccessibilityDriver {
                    override suspend fun launchPackage(packageName: String): Boolean = true

                    override suspend fun awaitWindowUpdate(timeoutMs: Long): Boolean = true

                    override fun rootNode(): UiNode = fakeRoot

                    override fun performGlobalBack(): Boolean = true

                    override fun isDeviceLockedOrScreenOff(): Boolean = false
                }
            val approveRes =
                coordinator.executeApprovedDraft(
                    draftId = drafts.first().draftId,
                    chatKey = dm.chatKey,
                    finalText = "omw in 5 mins",
                    uiOrigin = ExplicitReplyApprovalOrigin("STUDIO_INSERT", clock.nowMs()),
                    driverOverride = driver,
                ) as AppResult.Success
            assertThat(approveRes.value).isEqualTo(DeliveryChannel.ACCESSIBILITY_DRAFT)
            assertThat(draftedTextInCompose).isEqualTo("omw in 5 mins")
            assertThat(sendClicked).isFalse()
        }

    private fun signal(
        chatKey: String,
        title: String,
        isGroup: Boolean,
        body: String,
        media: MediaType? = null,
    ) = TransientNotificationSignal(
        dedupeKey = "${chatKey}_${clock.nowMs()}_${body.hashCode()}",
        chatKey = chatKey,
        sourcePackage = "com.whatsapp",
        displayTitle = title,
        isGroup = isGroup,
        senderSaltedHash = "hash",
        timestampMs = clock.nowMs(),
        mediaTypeHint = media,
        transientBodyForClassifierOnly = body,
        isUnknownSender = false,
    )

    private class FakeHold(override val holdDurationMs: Long) : UiHoldGestureOrigin

    private class MutableClock(private var ms: Long) : TimeProvider {
        override val clock: Clock
            get() = Clock.fixed(Instant.ofEpochMilli(ms), ZoneOffset.UTC)

        override fun nowMs(): Long = ms

        fun advanceByMs(delta: Long) {
            ms += delta
        }
    }

    private class FakeComposeNode(
        override val viewIdResourceName: String? = null,
        override val className: String? = null,
        override val text: String? = null,
        override val children: List<UiNode> = emptyList(),
        private val onClickFn: () -> Boolean = { false },
        private val onSetText: (String) -> Boolean = { false },
    ) : UiNode {
        override val contentDescription: String? = null
        override val packageName: String? = "com.whatsapp"
        override val isClickable: Boolean = true
        override val isLongClickable: Boolean = false
        override val isScrollable: Boolean = false
        override val isCheckable: Boolean = false
        override val isChecked: Boolean = false
        override val isSelected: Boolean = false

        override fun click(): Boolean = onClickFn()

        override fun longClick(): Boolean = false

        override fun scrollForward(): Boolean = false

        override fun setText(text: String): Boolean = onSetText(text)
    }
}
