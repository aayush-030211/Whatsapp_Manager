package com.synapse.wa.styletwin.ui.screen

import android.content.Context
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.ConsentRecordEntity
import com.synapse.wa.styletwin.data.db.DraftLogEntity
import com.synapse.wa.styletwin.data.db.DraftOutcome
import com.synapse.wa.styletwin.data.db.EmojiStatEntity
import com.synapse.wa.styletwin.data.db.ReplyAuditEntity
import com.synapse.wa.styletwin.data.db.SafetyBlockReason
import com.synapse.wa.styletwin.data.db.StyleProfileEntity
import com.synapse.wa.styletwin.data.db.TypingStatEntity
import com.synapse.wa.styletwin.data.prefs.ProviderPreferenceMode
import com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState
import com.synapse.wa.styletwin.data.security.BiometricAuthResult
import com.synapse.wa.styletwin.di.StyleTwinHubDataServices
import com.synapse.wa.styletwin.di.StyleTwinHubEngineServices
import com.synapse.wa.styletwin.domain.consent.ExplicitReplyApprovalOrigin
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
import com.synapse.wa.styletwin.domain.eval.StyleEvalReport
import com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot
import com.synapse.wa.styletwin.domain.ml.DraftGenerationResult
import com.synapse.wa.styletwin.domain.ml.SafModelRole
import com.synapse.wa.styletwin.domain.safety.SafetyRuleDefinition
import com.synapse.wa.styletwin.domain.style.StyleProfileWorkWorker
import com.synapse.wa.styletwin.ingest.ParsedChatExport
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Navigation sub-tabs inside the Style Twin monochrome hub. */
enum class StyleTwinTab(val label: String) {
    ONBOARD("SETUP"),
    SOURCES("IMPORT"),
    DNA("DNA"),
    CONTACTS("AUTONOMY"),
    STUDIO("STUDIO"),
    EVAL("EVAL"),
    SAFETY("SAFETY"),
    MODELS("MODELS"),
    LOG("LOGS"),
}

/** Consolidated immutable state driving all Style Twin views safely without PII leaks. */
data class StyleTwinHubUiState(
    val activeTab: StyleTwinTab = StyleTwinTab.ONBOARD,
    val prefs: StyleTwinPrefsState = StyleTwinPrefsState(),
    val contacts: List<ConsentRecordEntity> = emptyList(),
    val profiles: List<StyleProfileEntity> = emptyList(),
    val emojiStats: List<EmojiStatEntity> = emptyList(),
    val typingStats: List<TypingStatEntity> = emptyList(),
    val recentDrafts: List<DraftLogEntity> = emptyList(),
    val recentAudits: List<ReplyAuditEntity> = emptyList(),
    val totalSamplesCount: Int = 0,
    val dnaUnlocked: Boolean = false,
    val selectedCluster: ClusterTag = ClusterTag.FRIENDS,
    val selectedStudioChatKey: String? = null,
    val parsedExportPreview: ParsedChatExport? = null,
    val selectedSelfName: String = "",
    val isGeneratingDraft: Boolean = false,
    val studioDraftResult: DraftGenerationResult? = null,
    val styleBias: Float = 0f,
    val evalReport: StyleEvalReport? = null,
    val blindChoices: Map<String, Boolean> = emptyMap(),
    val safetyRules: List<SafetyRuleDefinition> = emptyList(),
    val deviceBudget: DeviceBudgetSnapshot =
        DeviceBudgetSnapshot(0L, 0L, 100, false, 0),
    val llmVerified: Boolean = false,
    val embedderVerified: Boolean = false,
    val cloudBuildAvailable: Boolean = false,
    val cloudKeyConfigured: Boolean = false,
    val cloudPreviewPayload: String? = null,
    val statusBanner: String = "STYLE TWIN READY",
)

/** Preference mutations dispatched from Style Twin setup and model tabs. */
sealed interface TwinPreferenceAction {
    data class SetMasterEnabled(val enabled: Boolean) : TwinPreferenceAction

    data class SetGlobalPause(val paused: Boolean) : TwinPreferenceAction

    data class SetDailyAutoCap(val cap: Int) : TwinPreferenceAction

    data class SetRetentionDays(val days: Int) : TwinPreferenceAction

    data class SetDisclosure(val enabled: Boolean, val prefix: String) : TwinPreferenceAction

    data class SetAccessibilityCapture(val enabled: Boolean) : TwinPreferenceAction

    data class SetProviderMode(val mode: ProviderPreferenceMode) : TwinPreferenceAction
}

/** Safety rule mutations dispatched from the Safety Rules tab. */
sealed interface SafetyRuleAction {
    data class Toggle(val ruleId: String, val enabled: Boolean) : SafetyRuleAction

    data class AddCustom(val label: String, val pattern: String, val reason: SafetyBlockReason) : SafetyRuleAction
}

/** Model registry mutations dispatched from the Models tab. */
sealed interface ModelRegistryAction {
    data class Import(val uri: Uri, val role: SafModelRole, val nameHint: String?) : ModelRegistryAction

    data class Remove(val role: SafModelRole) : ModelRegistryAction
}

/** Contact consent ledger mutations dispatched from Contacts & Sources tabs. */
sealed interface ContactLedgerAction {
    data class SetAllowlisted(val chatKey: String, val allowlisted: Boolean) : ContactLedgerAction

    data class UpdateConsent(
        val chatKey: String,
        val level: ConsentLevel,
        val holdOrigin: UiHoldGestureOrigin? = null,
        val captureEnabled: Boolean? = null,
        val cluster: ClusterTag? = null,
    ) : ContactLedgerAction

    data class CreateDemo(val displayTitle: String) : ContactLedgerAction

    data class Forget(val chatKey: String) : ContactLedgerAction
}

@HiltViewModel
class StyleTwinHubViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val dataServices: StyleTwinHubDataServices,
        private val engineServices: StyleTwinHubEngineServices,
    ) : ViewModel() {
        private val activeTab = MutableStateFlow(StyleTwinTab.ONBOARD)
        private val dnaUnlocked = MutableStateFlow(false)
        private val selectedCluster = MutableStateFlow(ClusterTag.FRIENDS)
        private val selectedStudioChat = MutableStateFlow<String?>(null)
        private val exportPreview = MutableStateFlow<ParsedChatExport?>(null)
        private val selectedSelfName = MutableStateFlow("")
        private val generatingDraft = MutableStateFlow(false)
        private val studioDraft = MutableStateFlow<DraftGenerationResult?>(null)
        private val styleBias = MutableStateFlow(0f)
        private val evalReport = MutableStateFlow<StyleEvalReport?>(null)
        private val blindChoices = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        private val safetyRules = MutableStateFlow(engineServices.safetyGate.currentRules())
        private val llmVerified = MutableStateFlow(false)
        private val embedderVerified = MutableStateFlow(false)
        private val cloudConfigured = MutableStateFlow(false)
        private val cloudPreviewPayload = MutableStateFlow<String?>(null)
        private val banner = MutableStateFlow("STYLE TWIN OPT-IN STANDBY")
        private val disabledSafetyIds = mutableSetOf<String>()
        private val customSafetyRules = mutableListOf<SafetyRuleDefinition>()

        private val coreFlows =
            combine(
                dataServices.prefs.prefsFlow,
                dataServices.consentRepository.observeAllConsentRecords(),
                dataServices.daos.profileDao.observeAllProfiles(),
                dataServices.daos.profileDao.observeAllEmojiStats(),
                dataServices.daos.profileDao.observeAllTypingStats(),
            ) { prefState, contacts, profiles, emojis, typing ->
                CoreDataBundle(prefState, contacts, profiles, emojis, typing)
            }

        private val activityFlows =
            combine(
                dataServices.daos.draftAuditDao.observeRecentDrafts(40),
                dataServices.daos.draftAuditDao.observeRecentAudits(40),
                dataServices.daos.sampleDao.observeTotalSampleCount(),
                activeTab,
                dnaUnlocked,
            ) { drafts, audits, sampleCount, tab, unlocked ->
                ActivityDataBundle(drafts, audits, sampleCount, tab, unlocked)
            }

        private val studioFlows =
            combine(
                selectedCluster,
                selectedStudioChat,
                exportPreview,
                selectedSelfName,
                generatingDraft,
            ) { cluster, chatKey, preview, selfName, gen ->
                StudioControlBundle(cluster, chatKey, preview, selfName, gen)
            }

        private val mlFlows =
            combine(
                studioDraft,
                styleBias,
                evalReport,
                blindChoices,
                banner,
            ) { draft, bias, report, choices, msg ->
                MlEvalBundle(draft, bias, report, choices, msg)
            }

        val uiState: StateFlow<StyleTwinHubUiState> =
            combine(coreFlows, activityFlows, studioFlows, mlFlows, safetyRules) { core, act, studio, ml, rules ->
                StyleTwinHubUiState(
                    activeTab = act.tab,
                    prefs = core.prefs,
                    contacts = core.contacts,
                    profiles = core.profiles,
                    emojiStats = core.emojis,
                    typingStats = core.typing,
                    recentDrafts = act.drafts,
                    recentAudits = act.audits,
                    totalSamplesCount = act.sampleCount,
                    dnaUnlocked = act.unlocked,
                    selectedCluster = studio.cluster,
                    selectedStudioChatKey = studio.chatKey ?: core.contacts.firstOrNull()?.chatKey,
                    parsedExportPreview = studio.preview,
                    selectedSelfName = studio.selfName,
                    isGeneratingDraft = studio.generating,
                    studioDraftResult = ml.draft,
                    styleBias = ml.bias,
                    evalReport = ml.report,
                    blindChoices = ml.choices,
                    safetyRules = rules,
                    deviceBudget = engineServices.modelManager.currentDeviceBudget(),
                    llmVerified = llmVerified.value,
                    embedderVerified = embedderVerified.value,
                    cloudBuildAvailable = engineServices.cloudHook.isAvailableInBuild,
                    cloudKeyConfigured = cloudConfigured.value,
                    cloudPreviewPayload = cloudPreviewPayload.value,
                    statusBanner = ml.banner,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = StyleTwinHubUiState(cloudBuildAvailable = engineServices.cloudHook.isAvailableInBuild),
            )

        init {
            refreshModelAndCloudStatus()
            consumeSharedExportIfPresent()
        }

        fun selectTab(tab: StyleTwinTab) {
            activeTab.value = tab
            if (tab == StyleTwinTab.MODELS) refreshModelAndCloudStatus()
            if (tab == StyleTwinTab.SOURCES) consumeSharedExportIfPresent()
        }

        fun updatePreferences(action: TwinPreferenceAction) {
            viewModelScope.launch {
                when (action) {
                    is TwinPreferenceAction.SetMasterEnabled -> {
                        dataServices.prefs.setStyleTwinEnabled(action.enabled)
                        if (action.enabled) {
                            dataServices.consentRepository.ensureGlobalConsentDefaultsForKnownChats()
                            banner.value = "STYLE TWIN ENABLED (PER-CONTACT DEFAULT OFF)"
                        } else {
                            dataServices.consentRepository.setGlobalPause(false)
                            banner.value = "STYLE TWIN DISABLED"
                        }
                    }
                    is TwinPreferenceAction.SetGlobalPause -> {
                        dataServices.consentRepository.setGlobalPause(action.paused)
                        banner.value = if (action.paused) "GLOBAL PAUSE ARMED" else "STYLE TWIN RESUMED"
                    }
                    is TwinPreferenceAction.SetDailyAutoCap -> dataServices.prefs.setDailyAutoCap(action.cap)
                    is TwinPreferenceAction.SetRetentionDays -> dataServices.prefs.setRetentionDays(action.days)
                    is TwinPreferenceAction.SetDisclosure ->
                        dataServices.prefs.setDisclosure(action.enabled, action.prefix)
                    is TwinPreferenceAction.SetAccessibilityCapture ->
                        dataServices.prefs.setAccessibilityCaptureEnabled(action.enabled)
                    is TwinPreferenceAction.SetProviderMode -> dataServices.prefs.setProviderMode(action.mode)
                }
            }
        }

        fun requestBiometricUnlock(activity: FragmentActivity?) {
            if (activity == null) return
            viewModelScope.launch {
                when (val res = dataServices.biometricGate.authenticate(activity)) {
                    BiometricAuthResult.Authenticated -> {
                        dnaUnlocked.value = true
                        banner.value = "STYLE DNA UNLOCKED"
                    }
                    BiometricAuthResult.Unavailable -> {
                        banner.value = "BIOMETRIC / DEVICE CREDENTIAL REQUIRED ON DEVICE"
                    }
                    BiometricAuthResult.Cancelled -> banner.value = "BIOMETRIC UNLOCK CANCELLED"
                    is BiometricAuthResult.Error -> banner.value = "BIOMETRIC ERROR: ${res.errorCode}"
                }
            }
        }

        fun selectCluster(cluster: ClusterTag) {
            selectedCluster.value = cluster
        }

        fun previewExportUri(
            uri: Uri,
            fileName: String,
        ) {
            viewModelScope.launch {
                when (val res = dataServices.exportImporter.previewExportFromUri(uri, fileName)) {
                    is AppResult.Success -> {
                        exportPreview.value = res.value
                        selectedSelfName.value = res.value.participantsSortedByCount.firstOrNull()?.first.orEmpty()
                        banner.value = "PARSED ${res.value.messages.size} LINES; CONFIRM SELF PARTICIPANT"
                    }
                    is AppResult.Failure -> banner.value = "PARSE FAILED: ${res.error.code}"
                }
            }
        }

        fun selectSelfParticipant(name: String) {
            selectedSelfName.value = name
        }

        fun importStagedExportForContact(chatKey: String) {
            val preview = exportPreview.value ?: return
            val selfName = selectedSelfName.value.trim()
            if (selfName.isEmpty()) {
                banner.value = "SELECT WHICH PARTICIPANT IS YOU FIRST"
                return
            }
            viewModelScope.launch {
                val res = dataServices.exportImporter.importParsedChat(preview, chatKey, setOf(selfName))
                when (res) {
                    is AppResult.Success -> {
                        exportPreview.value = null
                        dataServices.profileBuilder.rebuildForChat(chatKey)
                        StyleProfileWorkWorker.enqueueIdleRebuild(context)
                        banner.value =
                            "IMPORTED ${res.value.samplesInserted} SAMPLES (${res.value.pairsIndexed} PAIRS)"
                    }
                    is AppResult.Failure -> banner.value = res.error.message
                }
            }
        }

        fun importManualPasteSamples(
            chatKey: String,
            rawBlock: String,
        ) {
            val lines = rawBlock.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) return
            viewModelScope.launch {
                when (val res = dataServices.exportImporter.ingestManualPaste(chatKey, lines)) {
                    is AppResult.Success -> {
                        dataServices.profileBuilder.rebuildForChat(chatKey)
                        banner.value = "SAVED ${res.value.samplesInserted} CALIBRATION SAMPLES"
                    }
                    is AppResult.Failure -> banner.value = res.error.message
                }
            }
        }

        fun rebuildProfilesNow() {
            viewModelScope.launch {
                val count = dataServices.profileBuilder.rebuildAll()
                banner.value = "REBUILT $count STYLE PROFILES"
            }
        }

        fun handleContactAction(action: ContactLedgerAction) {
            when (action) {
                is ContactLedgerAction.SetAllowlisted ->
                    viewModelScope.launch {
                        dataServices.consentRepository.setAllowlistedAndOptInIfRequested(
                            action.chatKey,
                            action.allowlisted,
                        )
                    }
                is ContactLedgerAction.UpdateConsent ->
                    viewModelScope.launch {
                        when (
                            val res =
                                dataServices.consentRepository.updateConsentLevel(
                                    chatKey = action.chatKey,
                                    requestedLevel = action.level,
                                    holdOrigin = action.holdOrigin,
                                    captureSentEnabled = action.captureEnabled,
                                    clusterTag = action.cluster,
                                )
                        ) {
                            is AppResult.Success -> banner.value = "CONSENT SET: ${res.value.level.name}"
                            is AppResult.Failure -> banner.value = res.error.message
                        }
                    }
                is ContactLedgerAction.CreateDemo -> {
                    val clean = action.displayTitle.trim()
                    if (clean.isEmpty()) return
                    viewModelScope.launch {
                        val chatKey = "com.whatsapp:D:${ReplyConsentGate.sha256Hex(clean).take(20)}"
                        dataServices.consentRepository.ensureChatRecord(chatKey, "com.whatsapp", clean, isGroup = false)
                        selectedStudioChat.value = chatKey
                        banner.value = "ADDED CONTACT TO CONSENT LEDGER"
                    }
                }
                is ContactLedgerAction.Forget ->
                    viewModelScope.launch {
                        dataServices.consentRepository.forgetContact(action.chatKey)
                        banner.value = "FORGOT CONTACT & PURGED ALL SAMPLES"
                    }
            }
        }

        fun deleteAllStyleData(holdOrigin: UiHoldGestureOrigin) {
            if (holdOrigin.holdDurationMs < ReplyConsentGate.MIN_AUTO_HOLD_MS) return
            viewModelScope.launch {
                dataServices.consentRepository.deleteAllStyleData()
                dnaUnlocked.value = false
                studioDraft.value = null
                evalReport.value = null
                banner.value = "ALL STYLE DATA & MODELS WIPED"
            }
        }

        fun selectStudioChat(chatKey: String) {
            selectedStudioChat.value = chatKey
        }

        fun adjustStyleBias(delta: Float) {
            styleBias.value = (styleBias.value + delta).coerceIn(-1f, 1f)
        }

        fun generateStudioDraft(
            chatKey: String,
            inboundPrompt: String,
        ) {
            if (inboundPrompt.isBlank()) return
            viewModelScope.launch {
                generatingDraft.value = true
                val contact = dataServices.consentRepository.getConsentRecord(chatKey)
                val res =
                    engineServices.draftGenerator.generateDraft(
                        chatKey = chatKey,
                        clusterTag = contact?.clusterTag ?: selectedCluster.value,
                        inboundText = inboundPrompt,
                        styleBias = styleBias.value,
                        persistLog = true,
                    )
                studioDraft.value = res
                generatingDraft.value = false
                banner.value =
                    "DRAFT ${res.runtimeUsed.name} // SCORE ${(res.fidelityScore.totalScore * 100).toInt()}%"
            }
        }

        fun saveDraftFeedback(
            draft: DraftGenerationResult,
            inboundContext: String,
            editedText: String,
            acceptedWithoutEdit: Boolean,
        ) {
            viewModelScope.launch {
                val outcome =
                    if (acceptedWithoutEdit && editedText.trim() == draft.combinedText.trim()) {
                        DraftOutcome.ACCEPTED
                    } else {
                        DraftOutcome.EDITED
                    }
                dataServices.exportImporter.recordDraftFeedback(draft.draftId, inboundContext, outcome, editedText)
                dataServices.profileBuilder.rebuildForChat(draft.chatKey)
                banner.value = "FEEDBACK RECORDED (${outcome.name})"
            }
        }

        fun approveAndInsertDraft(
            draftId: String,
            chatKey: String,
            text: String,
        ) {
            viewModelScope.launch {
                val origin = ExplicitReplyApprovalOrigin("STUDIO_INSERT", engineServices.timeProvider.nowMs())
                when (
                    val res =
                        engineServices.deliveryCoordinator.executeApprovedDraft(
                            draftId,
                            chatKey,
                            text,
                            origin,
                        )
                ) {
                    is AppResult.Success -> banner.value = "DISPATCHED VIA ${res.value.name}"
                    is AppResult.Failure -> banner.value = res.error.message
                }
            }
        }

        fun runOfflineEval(chatKey: String) {
            viewModelScope.launch {
                val contact = dataServices.consentRepository.getConsentRecord(chatKey)
                evalReport.value =
                    engineServices.evaluator.evaluateChat(chatKey, contact?.clusterTag ?: ClusterTag.FRIENDS)
                banner.value = "EVALUATION COMPLETE"
            }
        }

        fun answerBlindPair(
            pairId: String,
            pickedOptionA: Boolean,
        ) {
            blindChoices.value = blindChoices.value + (pairId to pickedOptionA)
        }

        fun updateSafetyRule(action: SafetyRuleAction) {
            when (action) {
                is SafetyRuleAction.Toggle ->
                    if (action.enabled) {
                        disabledSafetyIds.remove(
                            action.ruleId,
                        )
                    } else {
                        disabledSafetyIds.add(action.ruleId)
                    }
                is SafetyRuleAction.AddCustom -> {
                    if (action.label.isBlank() || action.pattern.isBlank()) return
                    customSafetyRules +=
                        SafetyRuleDefinition(
                            id = "custom_${customSafetyRules.size + 1}_${System.nanoTime()}",
                            label = action.label.trim(),
                            reason = action.reason,
                            pattern = action.pattern.trim(),
                            isRegex = false,
                            isBuiltIn = false,
                            isEnabled = true,
                        )
                    banner.value = "ADDED SAFETY RULE"
                }
            }
            engineServices.safetyGate.updateRuleOverrides(disabledSafetyIds, customSafetyRules)
            safetyRules.value = engineServices.safetyGate.currentRules()
        }

        fun manageModel(action: ModelRegistryAction) {
            viewModelScope.launch {
                when (action) {
                    is ModelRegistryAction.Import -> {
                        when (
                            val res =
                                engineServices.modelManager.importModelFromUri(
                                    action.uri,
                                    action.role,
                                    action.nameHint,
                                )
                        ) {
                            is AppResult.Success -> {
                                refreshModelAndCloudStatus()
                                banner.value = "VERIFIED ${res.value.fileName} (${res.value.sha256Hex.take(10)})"
                            }
                            is AppResult.Failure -> banner.value = res.error.message
                        }
                    }
                    is ModelRegistryAction.Remove -> {
                        engineServices.modelManager.removeImportedModel(action.role)
                        refreshModelAndCloudStatus()
                        banner.value = "REMOVED MODEL (${action.role})"
                    }
                }
            }
        }

        private fun consumeSharedExportIfPresent() {
            val shared = dataServices.sharedExportHolder.consume() ?: return
            activeTab.value = StyleTwinTab.SOURCES
            previewExportUri(shared.first, shared.second ?: "shared_chat.txt")
        }

        private fun refreshModelAndCloudStatus() {
            viewModelScope.launch {
                llmVerified.value = engineServices.modelManager.verifyImportedModelIntegrity(SafModelRole.LLM_LITERT)
                embedderVerified.value =
                    engineServices.modelManager.verifyImportedModelIntegrity(SafModelRole.TEXT_EMBEDDER)
                cloudConfigured.value = engineServices.cloudHook.isConfigured()
            }
        }

        private data class CoreDataBundle(
            val prefs: StyleTwinPrefsState,
            val contacts: List<ConsentRecordEntity>,
            val profiles: List<StyleProfileEntity>,
            val emojis: List<EmojiStatEntity>,
            val typing: List<TypingStatEntity>,
        )

        private data class ActivityDataBundle(
            val drafts: List<DraftLogEntity>,
            val audits: List<ReplyAuditEntity>,
            val sampleCount: Int,
            val tab: StyleTwinTab,
            val unlocked: Boolean,
        )

        private data class StudioControlBundle(
            val cluster: ClusterTag,
            val chatKey: String?,
            val preview: ParsedChatExport?,
            val selfName: String,
            val generating: Boolean,
        )

        private data class MlEvalBundle(
            val draft: DraftGenerationResult?,
            val bias: Float,
            val report: StyleEvalReport?,
            val choices: Map<String, Boolean>,
            val banner: String,
        )
    }
