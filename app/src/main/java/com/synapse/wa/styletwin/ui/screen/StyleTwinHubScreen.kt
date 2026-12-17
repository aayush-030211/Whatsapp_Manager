package com.synapse.wa.styletwin.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

@Composable
private fun StyleTwinActiveTabContent(
    state: StyleTwinHubUiState,
    viewModel: StyleTwinHubViewModel,
) {
    when (state.activeTab) {
        StyleTwinTab.ONBOARD ->
            StyleTwinOnboardTab(
                state = state,
                onToggleMaster = { viewModel.updatePreferences(TwinPreferenceAction.SetMasterEnabled(it)) },
                onTogglePause = { viewModel.updatePreferences(TwinPreferenceAction.SetGlobalPause(it)) },
                onSetDailyCap = { viewModel.updatePreferences(TwinPreferenceAction.SetDailyAutoCap(it)) },
                onSetRetention = { viewModel.updatePreferences(TwinPreferenceAction.SetRetentionDays(it)) },
                onSetDisclosure = { en, pfx ->
                    viewModel.updatePreferences(TwinPreferenceAction.SetDisclosure(en, pfx))
                },
                onToggleCapture = {
                    viewModel.updatePreferences(TwinPreferenceAction.SetAccessibilityCapture(it))
                },
            )
        StyleTwinTab.SOURCES ->
            StyleTwinSourcesTab(
                state = state,
                onPreviewUri = viewModel::previewExportUri,
                onSelectSelfName = viewModel::selectSelfParticipant,
                onImportToContact = viewModel::importStagedExportForContact,
                onManualPaste = viewModel::importManualPasteSamples,
                onRebuildProfiles = viewModel::rebuildProfilesNow,
                onAddContact = { viewModel.handleContactAction(ContactLedgerAction.CreateDemo(it)) },
            )
        StyleTwinTab.DNA ->
            StyleTwinDnaTab(
                state = state,
                onRequestBiometricUnlock = viewModel::requestBiometricUnlock,
                onSelectCluster = viewModel::selectCluster,
            )
        StyleTwinTab.CONTACTS ->
            StyleTwinContactsTab(
                state = state,
                onSetAllowlisted = { k, al ->
                    viewModel.handleContactAction(ContactLedgerAction.SetAllowlisted(k, al))
                },
                onUpdateConsent = { k, lvl, hold, cap, cl ->
                    viewModel.handleContactAction(
                        ContactLedgerAction.UpdateConsent(k, lvl, hold, cap, cl),
                    )
                },
                onForgetContact = { viewModel.handleContactAction(ContactLedgerAction.Forget(it)) },
            )
        StyleTwinTab.STUDIO ->
            StyleTwinStudioTab(
                state = state,
                onSelectChat = viewModel::selectStudioChat,
                onGenerateDraft = viewModel::generateStudioDraft,
                onAdjustBias = viewModel::adjustStyleBias,
                onSaveFeedback = viewModel::saveDraftFeedback,
                onApproveAndInsert = viewModel::approveAndInsertDraft,
            )
        StyleTwinTab.EVAL ->
            StyleTwinEvalTab(
                state = state,
                onRunEval = viewModel::runOfflineEval,
                onAnswerBlind = viewModel::answerBlindPair,
            )
        StyleTwinTab.SAFETY ->
            StyleTwinSafetyTab(
                state = state,
                onToggleRule = { id, en -> viewModel.updateSafetyRule(SafetyRuleAction.Toggle(id, en)) },
                onAddCustomRule = { lbl, pat, rsn ->
                    viewModel.updateSafetyRule(SafetyRuleAction.AddCustom(lbl, pat, rsn))
                },
            )
        StyleTwinTab.MODELS ->
            StyleTwinModelsTab(
                state = state,
                onImportModel = { uri, role, hint ->
                    viewModel.manageModel(ModelRegistryAction.Import(uri, role, hint))
                },
                onRemoveModel = { viewModel.manageModel(ModelRegistryAction.Remove(it)) },
                onSelectProviderMode = {
                    viewModel.updatePreferences(
                        TwinPreferenceAction.SetProviderMode(it),
                    )
                },
            )
        StyleTwinTab.LOG ->
            StyleTwinLogTab(
                state = state,
                onDeleteAllStyleData = viewModel::deleteAllStyleData,
            )
    }
}

@Composable
fun StyleTwinHubScreen(
    state: StyleTwinHubUiState,
    viewModel: StyleTwinHubViewModel,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .padding(14.dp),
    ) {
        Text(
            text = "SYNAPSE // STYLE TWIN [${if (state.prefs.styleTwinEnabled) "ON" else "OFF"}]",
            style = MaterialTheme.typography.titleMedium,
            color = SynapseColors.PureWhite,
            modifier = Modifier.semantics { testTag = "style_twin_header" },
        )
        Text(
            text = state.statusBanner,
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.BoneAccent,
        )
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StyleTwinTab.entries.forEach { tab ->
                val selected = tab == state.activeTab
                Box(
                    modifier =
                        Modifier
                            .defaultMinSize(minHeight = 44.dp)
                            .background(
                                if (selected) SynapseColors.PureWhite else SynapseColors.Obsidian,
                                RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                            )
                            .border(
                                1.dp,
                                if (selected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
                                RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                            )
                            .clickable { viewModel.selectTab(tab) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
        ) {
            StyleTwinActiveTabContent(state = state, viewModel = viewModel)
            Spacer(modifier = Modifier.height(18.dp))
        }
    }
}
