package com.synapse.wa.styletwin.ui.screen

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.ui.components.AutonomyLevelSelector
import com.synapse.wa.styletwin.ui.components.MonochromeEmojiText
import com.synapse.wa.styletwin.ui.shaders.OrbitalDustRadar
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DitheredHoldButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

@Composable
fun StyleTwinDnaTab(
    state: StyleTwinHubUiState,
    onRequestBiometricUnlock: (FragmentActivity?) -> Unit,
    onSelectCluster: (ClusterTag) -> Unit,
) {
    val activity = LocalActivity.current as? FragmentActivity
    if (!state.dnaUnlocked) {
        StyleTwinSectionCard("ENCRYPTED STYLE DNA // BIOMETRIC LOCK") {
            Text(
                text = "Personal style fingerprints, emoji habits, and samples are gated by BiometricPrompt.",
                style = MaterialTheme.typography.bodySmall,
                color = SynapseColors.SilverLabel,
            )
            Spacer(modifier = Modifier.height(10.dp))
            DarkGlassButton(
                text = "UNLOCK WITH BIOMETRICS / PIN",
                onClick = { onRequestBiometricUnlock(activity) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }

    val availableClusters = state.profiles.map { it.clusterTag }.toSet()
    val targetProfile =
        state.profiles.firstOrNull { it.profileKey == "cluster:${state.selectedCluster.name}" }
            ?: state.profiles.firstOrNull { it.clusterTag == state.selectedCluster }
            ?: state.profiles.firstOrNull()
    val targetEmojis =
        targetProfile?.let { p ->
            state.emojiStats.filter { it.profileKey == p.profileKey }.take(8)
        }.orEmpty()
    val typing = state.typingStats.firstOrNull()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OrbitalDustRadar(
            selectedCluster = state.selectedCluster,
            availableClusters = availableClusters,
            onSelectCluster = onSelectCluster,
        )

        if (targetProfile == null) {
            StyleTwinSectionCard("STYLE DNA PROFILE") {
                Text(
                    text = "NO STYLE SAMPLES INDEXED YET (${state.totalSamplesCount} SAMPLES).",
                    style = MaterialTheme.typography.bodySmall,
                    color = SynapseColors.SilverLabel,
                )
            }
        } else {
            StyleTwinSectionCard("METRICS // ${targetProfile.profileKey}") {
                MetricPairRow("SAMPLES INDEXED", "${targetProfile.sampleCount}")
                MetricPairRow("MEDIAN / P75 LENGTH", "${targetProfile.medianLength} / ${targetProfile.p75Length} CHARS")
                MetricPairRow(
                    "LOWERCASE / DROP PERIOD",
                    "${pct(targetProfile.lowercaseRatio)} / ${pct(targetProfile.periodDropRate)}",
                )
                MetricPairRow(
                    "BURST SPLIT RATE",
                    "${pct(targetProfile.splitProbability)} (${"%.1f".format(targetProfile.medianBurstParts)}x)",
                )
                MetricPairRow(
                    "EMOJI RATE / ELONGATION",
                    "${pct(targetProfile.emojiPerMsgRate)} / ${pct(targetProfile.elongationRate)}",
                )
                if (typing != null) {
                    val latLabel =
                        "${typing.p25ReplyLatencyMs / 1000}s / " +
                            "${typing.medianReplyLatencyMs / 1000}s / " +
                            "${typing.p75ReplyLatencyMs / 1000}s"
                    MetricPairRow("REPLY LATENCY P25/MED/P75", latLabel)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "SCRIPTS: ${targetProfile.scriptMixJson}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
                Text(
                    text = "LEXICON: ${targetProfile.topSlangJson} | LAUGHS: ${targetProfile.laughTokensJson}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.BoneAccent,
                )
            }

            if (targetEmojis.isNotEmpty()) {
                StyleTwinSectionCard("MONOCHROME EMOJI PROFILE (SATURATION=0)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        targetEmojis.take(6).forEach { e ->
                            Box(
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .background(
                                            SynapseColors.Obsidian,
                                            RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                        )
                                        .border(1.dp, SynapseColors.GraphiteBorder)
                                        .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    MonochromeEmojiText(
                                        text = e.grapheme,
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        text = "${e.usageCount}x",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SynapseColors.SilverLabel,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StyleTwinContactsTab(
    state: StyleTwinHubUiState,
    onSetAllowlisted: (String, Boolean) -> Unit,
    onUpdateConsent: (String, ConsentLevel, UiHoldGestureOrigin?, Boolean?, ClusterTag?) -> Unit,
    onForgetContact: (String) -> Unit,
) {
    var pendingAutoArmChatKey by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.contacts.isEmpty()) {
            StyleTwinSectionCard("PER-CONTACT AUTONOMY LEDGER") {
                Text(
                    text = "NO CONTACTS RECORDED YET. ADD ONE IN IMPORT TAB OR RECEIVE A WHATSAPP PING.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            return
        }

        state.contacts.forEach { contact ->
            StyleTwinSectionCard("${contact.contactTitleSnapshot} [${contact.scope.name}]") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "LEVEL: ${contact.level.name} • ${contact.clusterTag.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.BoneAccent,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "CAPTURE SENT",
                            style = MaterialTheme.typography.labelSmall,
                            color = SynapseColors.SilverLabel,
                        )
                        LightSwitchToggle(
                            checked = contact.captureSentEnabled,
                            onCheckedChange = { checked ->
                                onUpdateConsent(contact.chatKey, contact.level, null, checked, null)
                            },
                            label = "Enable capture for ${contact.contactTitleSnapshot}",
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                AutonomyLevelSelector(
                    currentLevel = contact.level,
                    scope = contact.scope,
                    allowlisted = contact.level == ConsentLevel.AUTO || contact.scope == ChatScope.ONE_TO_ONE,
                    onSelectLevel = { chosen ->
                        if (chosen == ConsentLevel.AUTO) {
                            pendingAutoArmChatKey = contact.chatKey
                        } else {
                            onUpdateConsent(contact.chatKey, chosen, null, null, null)
                        }
                    },
                )
                if (pendingAutoArmChatKey == contact.chatKey && contact.scope == ChatScope.ONE_TO_ONE) {
                    Spacer(modifier = Modifier.height(8.dp))
                    DitheredHoldButton(
                        label = "HOLD 1.2S TO ARM AUTO FOR ${contact.contactTitleSnapshot}",
                        enabled = true,
                        onHoldComplete = { origin ->
                            onSetAllowlisted(contact.chatKey, true)
                            onUpdateConsent(contact.chatKey, ConsentLevel.AUTO, origin, null, null)
                            pendingAutoArmChatKey = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DarkGlassButton(
                        text = "ALLOWLIST FOR AUTO",
                        onClick = { onSetAllowlisted(contact.chatKey, true) },
                        modifier = Modifier.weight(1f),
                    )
                    DarkGlassButton(
                        text = "FORGET CONTACT",
                        onClick = { onForgetContact(contact.chatKey) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricPairRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = SynapseColors.SilverLabel)
        Text(text = value, style = MaterialTheme.typography.labelSmall, color = SynapseColors.PureWhite)
    }
}

private fun pct(v: Float): String = "${(v * 100f).toInt()}%"
