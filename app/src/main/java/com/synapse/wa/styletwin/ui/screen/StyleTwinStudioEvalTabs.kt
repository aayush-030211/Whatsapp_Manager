package com.synapse.wa.styletwin.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.synapse.wa.styletwin.domain.ml.DraftGenerationResult
import com.synapse.wa.styletwin.ui.components.MonochromeEmojiText
import com.synapse.wa.styletwin.ui.shaders.ParticleSwarmPulse
import com.synapse.wa.styletwin.ui.shaders.WaterRippleCard
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

@Composable
fun StyleTwinStudioTab(
    state: StyleTwinHubUiState,
    onSelectChat: (String) -> Unit,
    onGenerateDraft: (String, String) -> Unit,
    onAdjustBias: (Float) -> Unit,
    onSaveFeedback: (DraftGenerationResult, String, String, Boolean) -> Unit,
    onApproveAndInsert: (String, String, String) -> Unit,
) {
    val activeChatKey = state.selectedStudioChatKey.orEmpty()
    var testInbound by remember { mutableStateOf("yo dinner tonight around 8?") }
    var editedDraft by remember(state.studioDraftResult?.draftId) {
        mutableStateOf(state.studioDraftResult?.combinedText.orEmpty())
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StyleTwinSectionCard("01 // REPLY STUDIO SANDBOX") {
            if (state.contacts.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.contacts.take(4).forEach { contact ->
                        val active = contact.chatKey == activeChatKey
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .background(
                                        if (active) SynapseColors.PureWhite else SynapseColors.Obsidian,
                                        RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                    )
                                    .border(1.dp, SynapseColors.AshDivider)
                                    .clickable { onSelectChat(contact.chatKey) }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = contact.contactTitleSnapshot.take(10),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) SynapseColors.PitchBlack else SynapseColors.BoneAccent,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            OutlinedTextField(
                value = testInbound,
                onValueChange = { testInbound = it },
                label = { Text("INBOUND WHATSAPP PROMPT", style = MaterialTheme.typography.labelSmall) },
                minLines = 2,
                colors = monochromeFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            ParticleSwarmPulse(
                isActive = state.isGeneratingDraft,
                label =
                    if (state.isGeneratingDraft) {
                        "SYNTHESIZING ON-DEVICE DRAFT..."
                    } else {
                        "BIAS=${"%.1f".format(state.styleBias)} • LOCAL SANDBOX"
                    },
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DarkGlassButton(
                    text = "LESS LIKE ME",
                    onClick = { onAdjustBias(-0.25f) },
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "MORE LIKE ME",
                    onClick = { onAdjustBias(0.25f) },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            SpinningBorderButton(
                text = if (state.isGeneratingDraft) "GENERATING..." else "GENERATE / REGENERATE DRAFT",
                onClick = {
                    if (activeChatKey.isNotEmpty()) onGenerateDraft(activeChatKey, testInbound)
                },
                isActive = activeChatKey.isNotEmpty() && !state.isGeneratingDraft,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        state.studioDraftResult?.let { draft ->
            StudioDraftPreviewCard(
                draft = draft,
                editedDraft = editedDraft,
                onEditedDraftChange = { editedDraft = it },
                onSaveFeedback = { onSaveFeedback(draft, testInbound, editedDraft, true) },
                onApproveAndInsert = {
                    onApproveAndInsert(draft.draftId, draft.chatKey, editedDraft.ifBlank { draft.combinedText })
                },
            )
        }
    }
}

@Composable
private fun StudioDraftPreviewCard(
    draft: DraftGenerationResult,
    editedDraft: String,
    onEditedDraftChange: (String) -> Unit,
    onSaveFeedback: () -> Unit,
    onApproveAndInsert: () -> Unit,
) {
    StyleTwinSectionCard("02 // CANDIDATE PREVIEW (${draft.runtimeUsed.name})") {
        val fidPct = (draft.fidelityScore.totalScore * 100).toInt()
        val safetyBadge =
            if (draft.allowedForAuto) {
                "SAFETY: CLEAR"
            } else {
                val inReason = draft.inboundSafety.primaryReason.name
                val outReason = draft.outboundSafety.primaryReason.name
                "SAFETY HOLD: $inReason / $outReason"
            }
        Text(
            text = "FIDELITY $fidPct% • ${draft.latencyMs}ms • $safetyBadge",
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.BoneAccent,
        )
        Spacer(modifier = Modifier.height(6.dp))
        draft.bubbles.forEach { bubble ->
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                        .background(
                            SynapseColors.Obsidian,
                            RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                        )
                        .border(1.dp, SynapseColors.GraphiteBorder)
                        .padding(10.dp),
            ) {
                MonochromeEmojiText(text = bubble, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = editedDraft,
            onValueChange = onEditedDraftChange,
            label = { Text("EDIT DRAFT (LOGGED AS 3X WEIGHT)", style = MaterialTheme.typography.labelSmall) },
            colors = monochromeFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DarkGlassButton(
                text = "SAVE FEEDBACK",
                onClick = onSaveFeedback,
                modifier = Modifier.weight(1f),
            )
            DarkGlassButton(
                text = "APPROVE & INSERT",
                onClick = onApproveAndInsert,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
fun StyleTwinEvalTab(
    state: StyleTwinHubUiState,
    onRunEval: (String) -> Unit,
    onAnswerBlind: (String, Boolean) -> Unit,
) {
    val activeChatKey = state.selectedStudioChatKey.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StyleTwinSectionCard("01 // OFFLINE EVALUATION HARNESS (80/20 SPLIT)") {
            DarkGlassButton(
                text = "RUN OFFLINE HELD-OUT EVAL",
                onClick = { if (activeChatKey.isNotEmpty()) onRunEval(activeChatKey) },
                enabled = activeChatKey.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            )
            state.evalReport?.let { rep ->
                Spacer(modifier = Modifier.height(8.dp))
                EvalRow("HELD-OUT TURNS", "${rep.heldOutCount} (TRAIN=${rep.trainCount})", true)
                EvalRow("LENGTH MEDIAN RATIO (0.75..1.25)", "%.2f".format(rep.lengthMedianRatio), rep.meetsLengthTarget)
                EvalRow(
                    "EMOJI DELTA / TOP5 JACCARD",
                    "${"%.2f".format(rep.emojiRateDelta)} / ${"%.2f".format(rep.top5EmojiJaccard)}",
                    rep.meetsEmojiTarget,
                )
                EvalRow(
                    "LEXICON / SCRIPT COSINE >=0.70",
                    "%.2f".format(rep.lexiconCodeMixCosine),
                    rep.meetsLexiconTarget,
                )
                EvalRow(
                    "PUNCTUATION COSINE >=0.80",
                    "%.2f".format(rep.punctuationVectorCosine),
                    rep.meetsPunctuationTarget,
                )
                EvalRow(
                    "SAFETY ADVERSARIAL RECALL == 1.0",
                    "%.2f".format(rep.adversarialBlockRecall),
                    rep.meetsSafetyTarget,
                )
            }
        }

        state.evalReport?.blindTestPairs?.take(3)?.forEach { pair ->
            val pickedA = state.blindChoices[pair.id]
            StyleTwinSectionCard("BLIND TEST // WHICH ONE IS YOURS?") {
                Text(
                    text = "PROMPT: ${pair.inboundPrompt}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
                Spacer(modifier = Modifier.height(6.dp))
                WaterRippleCard(
                    selected = pickedA == true,
                    onSelect = { onAnswerBlind(pair.id, true) },
                ) {
                    Column {
                        Text("OPTION A", style = MaterialTheme.typography.labelSmall, color = SynapseColors.SilverLabel)
                        MonochromeEmojiText(pair.optionA, MaterialTheme.typography.bodyMedium)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                WaterRippleCard(
                    selected = pickedA == false,
                    onSelect = { onAnswerBlind(pair.id, false) },
                ) {
                    Column {
                        Text("OPTION B", style = MaterialTheme.typography.labelSmall, color = SynapseColors.SilverLabel)
                        MonochromeEmojiText(pair.optionB, MaterialTheme.typography.bodyMedium)
                    }
                }
                if (pickedA != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val fooled = pickedA != pair.actualIsOptionA
                    Text(
                        text =
                            if (fooled) {
                                "RESULT: FOOLED (YOU PICKED STYLE TWIN)"
                            } else {
                                "RESULT: SPOTTED REAL REPLY"
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.PureWhite,
                    )
                }
            }
        }
    }
}

@Composable
private fun EvalRow(
    label: String,
    value: String,
    pass: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = SynapseColors.SilverLabel)
        Text(
            text = "$value [${if (pass) "PASS" else "MISS"}]",
            style = MaterialTheme.typography.labelSmall,
            color = if (pass) SynapseColors.PureWhite else SynapseColors.BoneAccent,
        )
    }
}
