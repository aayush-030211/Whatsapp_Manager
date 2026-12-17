package com.synapse.wa.styletwin.ui.screen

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.SafetyBlockReason
import com.synapse.wa.styletwin.data.prefs.ProviderPreferenceMode
import com.synapse.wa.styletwin.domain.ml.SafModelRole
import com.synapse.wa.styletwin.ui.components.AuroraTelemetryStrip
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DitheredHoldButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.components.TerminalBootLog
import com.synapse.wa.ui.theme.SynapseColors

@Composable
fun StyleTwinSafetyTab(
    state: StyleTwinHubUiState,
    onToggleRule: (String, Boolean) -> Unit,
    onAddCustomRule: (String, String, SafetyBlockReason) -> Unit,
) {
    var customLabel by remember { mutableStateOf("") }
    var customPattern by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StyleTwinSectionCard("01 // ADD CUSTOM HARD-BLOCK KEYWORD") {
            OutlinedTextField(
                value = customLabel,
                onValueChange = { customLabel = it },
                label = { Text("RULE LABEL", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
                colors = monochromeFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = customPattern,
                onValueChange = { customPattern = it },
                label = { Text("KEYWORD TO ESCALATE TO SUGGEST", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
                colors = monochromeFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassButton(
                text = "ADD BLOCK RULE",
                onClick = {
                    onAddCustomRule(customLabel, customPattern, SafetyBlockReason.PERSONAL_IDENTIFIER)
                    customLabel = ""
                    customPattern = ""
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        StyleTwinSectionCard("02 // MULTILINGUAL SAFETY GATE RULES (${state.safetyRules.size})") {
            state.safetyRules.forEach { rule ->
                ControlSwitchRow(
                    title = "${rule.label} [${rule.reason.name}]",
                    subtitle = if (rule.isBuiltIn) "Built-in hard gate" else "Custom: ${rule.pattern}",
                    checked = rule.isEnabled,
                    onCheckedChange = { enabled -> onToggleRule(rule.id, enabled) },
                )
            }
        }
    }
}

@Composable
fun StyleTwinModelsTab(
    state: StyleTwinHubUiState,
    onImportModel: (android.net.Uri, SafModelRole, String?) -> Unit,
    onRemoveModel: (SafModelRole) -> Unit,
    onSelectProviderMode: (ProviderPreferenceMode) -> Unit,
) {
    val context = LocalContext.current
    val llmPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                onImportModel(uri, SafModelRole.LLM_LITERT, uri.lastPathSegment ?: "model.litertlm")
            }
        }
    val embPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                onImportModel(uri, SafModelRole.TEXT_EMBEDDER, uri.lastPathSegment ?: "embedder.tflite")
            }
        }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AuroraTelemetryStrip(
            budget = state.deviceBudget,
            autoUsedToday = state.prefs.autoCountUsedToday,
            autoDailyCap = state.prefs.dailyAutoCap,
            globalPause = state.prefs.globalPause,
        )

        StyleTwinSectionCard("01 // OFFLINE SAF MODEL BUNDLES (.LITERTLM / .TFLITE)") {
            val block = state.deviceBudget.blockReason()
            Text(
                text = block ?: "HARDWARE BUDGET READY FOR ON-DEVICE GEMMA RUNTIME",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.BoneAccent,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text =
                    "LLM SHA-256: ${state.prefs.selectedModelSha256?.take(20) ?: "NONE"} " +
                        "(${if (state.llmVerified) "VERIFIED" else "UNLOADED"})",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DotBorderButton(
                    text = "IMPORT .LITERTLM",
                    onClick = { llmPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "REMOVE",
                    onClick = { onRemoveModel(SafModelRole.LLM_LITERT) },
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text =
                    "EMBEDDER SHA-256: ${state.prefs.selectedEmbedderSha256?.take(20) ?: "HASH-256 DEFAULT"} " +
                        "(${if (state.embedderVerified) "TFLITE READY" else "BUILT-IN"})",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DarkGlassButton(
                    text = "IMPORT .TFLITE EMBEDDER",
                    onClick = { embPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "RESET",
                    onClick = { onRemoveModel(SafModelRole.TEXT_EMBEDDER) },
                )
            }
        }

        StyleTwinSectionCard("02 // INFERENCE MODE & PRIVACY ISOLATION") {
            ProviderPreferenceMode.entries
                .filter { it != ProviderPreferenceMode.CLOUD_BYO || state.cloudBuildAvailable }
                .forEach { mode ->
                    val label =
                        when (mode) {
                            ProviderPreferenceMode.AUTO_HYBRID -> "AUTO HYBRID (LITERT-LM -> RETRIEVAL)"
                            ProviderPreferenceMode.RETRIEVAL_ONLY -> "RETRIEVAL ONLY (ZERO ML / <60ms)"
                            ProviderPreferenceMode.CLOUD_BYO -> "CLOUD OPT-IN FLAVOR (BYO KEY)"
                        }
                    DarkGlassButton(
                        text = if (state.prefs.providerMode == mode) "✓ $label" else label,
                        onClick = { onSelectProviderMode(mode) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
        }
    }
}

@Composable
fun StyleTwinLogTab(
    state: StyleTwinHubUiState,
    onDeleteAllStyleData: (UiHoldGestureOrigin) -> Unit,
) {
    val lines =
        buildList {
            state.recentAudits.take(6).forEach { audit ->
                add(
                    "${audit.status.name} | ${audit.consentLevel.name} | " +
                        "${audit.deliveryChannel.name} (${audit.scheduledDelayMs}ms)",
                )
            }
            state.recentDrafts.take(6).forEach { d ->
                val reason = d.safetyBlockedReason?.name ?: "OK"
                add("${d.outcome.name} | ${d.providerUsed.name} | fid=${(d.fidelityScore * 100).toInt()}% | $reason")
            }
            if (isEmpty()) add("NO STYLE TWIN ACTIVITY LOGGED")
        }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TerminalBootLog(lines = lines)

        StyleTwinSectionCard("DANGER ZONE // COMPLETE ERASE") {
            Text(
                text =
                    "Wipes all 8 encrypted Style Twin tables, deletes imported models, " +
                        "and resets feature flag to OFF.",
                style = MaterialTheme.typography.bodySmall,
                color = SynapseColors.SilverLabel,
            )
            Spacer(modifier = Modifier.height(8.dp))
            DitheredHoldButton(
                label = "HOLD 1.2S TO DELETE ALL STYLE DATA",
                enabled = true,
                onHoldComplete = onDeleteAllStyleData,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
