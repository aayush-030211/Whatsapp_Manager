package com.synapse.wa.styletwin.ui.screen

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

@Composable
fun StyleTwinOnboardTab(
    state: StyleTwinHubUiState,
    onToggleMaster: (Boolean) -> Unit,
    onTogglePause: (Boolean) -> Unit,
    onSetDailyCap: (Int) -> Unit,
    onSetRetention: (Int) -> Unit,
    onSetDisclosure: (Boolean, String) -> Unit,
    onToggleCapture: (Boolean) -> Unit,
) {
    var prefixInput by remember(state.prefs.disclosurePrefix) {
        mutableStateOf(state.prefs.disclosurePrefix)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StyleTwinSectionCard("01 // MASTER CONSENT & ISOLATION") {
            Text(
                text =
                    "Style Twin starts OFF by default. Zero INTERNET access in offline builds. " +
                        "All style data is encrypted at rest via SQLCipher + Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = SynapseColors.SilverLabel,
            )
            Spacer(modifier = Modifier.height(8.dp))
            ControlSwitchRow(
                title = "ENABLE STYLE TWIN ENGINE",
                subtitle = "Per-contact defaults still remain OFF until explicitly granted",
                checked = state.prefs.styleTwinEnabled,
                onCheckedChange = onToggleMaster,
            )
            ControlSwitchRow(
                title = "GLOBAL PAUSE TWIN (KILL SWITCH)",
                subtitle = "Immediately halts AUTO/APPROVE replies & wipes RemoteInput RAM cache",
                checked = state.prefs.globalPause,
                onCheckedChange = onTogglePause,
            )
            ControlSwitchRow(
                title = "OPT-IN LIVE SENT-TEXT CAPTURE",
                subtitle = "WhatsApp compose box only; skips passwords & unconsented chats",
                checked = state.prefs.accessibilityCaptureEnabled,
                onCheckedChange = onToggleCapture,
            )
        }

        StyleTwinSectionCard("02 // AUTO QUOTA, RETENTION & DISCLOSURE") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "DAILY AUTO CAP: ${state.prefs.dailyAutoCap} / DAY",
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.PureWhite,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DarkGlassButton(
                        text = "-5",
                        onClick = { onSetDailyCap(state.prefs.dailyAutoCap - 5) },
                    )
                    DarkGlassButton(
                        text = "+5",
                        onClick = { onSetDailyCap(state.prefs.dailyAutoCap + 5) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "RETENTION WINDOW: ${state.prefs.retentionDays} DAYS",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.BoneAccent,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(7, 30, 90).forEach { days ->
                    val active = state.prefs.retentionDays == days
                    Box(
                        modifier =
                            Modifier
                                .weight(1f)
                                .background(
                                    if (active) SynapseColors.PureWhite else SynapseColors.Obsidian,
                                    RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                )
                                .border(
                                    1.dp,
                                    if (active) SynapseColors.PureWhite else SynapseColors.AshDivider,
                                    RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                )
                                .clickable { onSetRetention(days) }
                                .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "${days}D",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) SynapseColors.PitchBlack else SynapseColors.BoneAccent,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            ControlSwitchRow(
                title = "APPEND DISCLOSURE PREFIX ON AUTO",
                subtitle = "Prefix automated replies cleanly (${StyleTwinPrefsState.DEFAULT_DISCLOSURE_PREFIX})",
                checked = state.prefs.disclosureEnabled,
                onCheckedChange = { enabled -> onSetDisclosure(enabled, prefixInput) },
            )
            OutlinedTextField(
                value = prefixInput,
                onValueChange = { prefixInput = it },
                label = { Text("DISCLOSURE PREFIX", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
                colors = monochromeFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
fun StyleTwinSourcesTab(
    state: StyleTwinHubUiState,
    onPreviewUri: (android.net.Uri, String) -> Unit,
    onSelectSelfName: (String) -> Unit,
    onImportToContact: (String) -> Unit,
    onManualPaste: (String, String) -> Unit,
    onRebuildProfiles: () -> Unit,
    onAddContact: (String) -> Unit,
) {
    val context = LocalContext.current
    var manualSamplesText by remember { mutableStateOf("") }
    var newContactName by remember { mutableStateOf("") }
    var targetChatKey by remember(state.selectedStudioChatKey, state.contacts) {
        mutableStateOf(state.selectedStudioChatKey ?: state.contacts.firstOrNull()?.chatKey.orEmpty())
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                onPreviewUri(uri, uri.lastPathSegment ?: "export.txt")
            }
        }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ExportImporterSectionCard(
            state = state,
            targetChatKey = targetChatKey,
            newContactName = newContactName,
            onNewContactNameChange = { newContactName = it },
            onSelectTargetChatKey = { targetChatKey = it },
            onPickFile = { picker.launch(arrayOf("text/plain", "application/zip", "*/*")) },
            onAddContact = {
                onAddContact(newContactName)
                newContactName = ""
            },
            onSelectSelfName = onSelectSelfName,
            onImportToContact = onImportToContact,
        )
        ManualCalibrationSectionCard(
            manualSamplesText = manualSamplesText,
            onTextChange = { manualSamplesText = it },
            targetChatKey = targetChatKey,
            onManualPaste = {
                onManualPaste(targetChatKey, manualSamplesText)
                manualSamplesText = ""
            },
            onRebuildProfiles = onRebuildProfiles,
        )
    }
}

@Composable
private fun ExportImporterSectionCard(
    state: StyleTwinHubUiState,
    targetChatKey: String,
    newContactName: String,
    onNewContactNameChange: (String) -> Unit,
    onSelectTargetChatKey: (String) -> Unit,
    onPickFile: () -> Unit,
    onAddContact: () -> Unit,
    onSelectSelfName: (String) -> Unit,
    onImportToContact: (String) -> Unit,
) {
    StyleTwinSectionCard("01 // EXPORT IMPORTER (.TXT / .ZIP)") {
        DotBorderButton(
            text = "SELECT WHATSAPP CHAT EXPORT (.TXT/.ZIP)",
            onClick = onPickFile,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = newContactName,
                onValueChange = onNewContactNameChange,
                label = { Text("ADD CONTACT BY NAME", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
                colors = monochromeFieldColors(),
                modifier = Modifier.weight(1f),
            )
            DarkGlassButton(text = "ADD", onClick = onAddContact)
        }

        if (state.contacts.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "TARGET CONTACT FOR LEARNING:",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.contacts.take(4).forEach { c ->
                    val active = c.chatKey == targetChatKey
                    Box(
                        modifier =
                            Modifier
                                .weight(1f)
                                .background(
                                    if (active) SynapseColors.PureWhite else SynapseColors.Obsidian,
                                    RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                )
                                .border(1.dp, SynapseColors.AshDivider)
                                .clickable { onSelectTargetChatKey(c.chatKey) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = c.contactTitleSnapshot.take(10),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) SynapseColors.PitchBlack else SynapseColors.BoneAccent,
                        )
                    }
                }
            }
        }

        state.parsedExportPreview?.let { preview ->
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "WHICH PARTICIPANT NAME IS YOU? (${preview.messages.size} MSGS)",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.PureWhite,
            )
            preview.participantsSortedByCount.take(5).forEach { (name, count) ->
                val chosen = name == state.selectedSelfName
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .background(if (chosen) SynapseColors.PureWhite else SynapseColors.Obsidian)
                            .border(1.dp, SynapseColors.AshDivider)
                            .clickable { onSelectSelfName(name) }
                            .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (chosen) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                    )
                    Text(
                        text = "$count MSGS",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (chosen) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            SpinningBorderButton(
                text = "IMPORT INTO SELECTED CONTACT",
                onClick = { if (targetChatKey.isNotEmpty()) onImportToContact(targetChatKey) },
                isActive = targetChatKey.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ManualCalibrationSectionCard(
    manualSamplesText: String,
    onTextChange: (String) -> Unit,
    targetChatKey: String,
    onManualPaste: () -> Unit,
    onRebuildProfiles: () -> Unit,
) {
    StyleTwinSectionCard("02 // MANUAL CALIBRATION & PROFILE BUILD") {
        OutlinedTextField(
            value = manualSamplesText,
            onValueChange = onTextChange,
            label = { Text("PASTE TYPICAL REPLIES (ONE PER LINE)", style = MaterialTheme.typography.labelSmall) },
            minLines = 3,
            colors = monochromeFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DarkGlassButton(
                text = "SAVE CALIBRATION",
                onClick = { if (targetChatKey.isNotEmpty()) onManualPaste() },
                enabled = targetChatKey.isNotEmpty() && manualSamplesText.isNotBlank(),
                modifier = Modifier.weight(1f),
            )
            DarkGlassButton(
                text = "REBUILD DNA",
                onClick = onRebuildProfiles,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun StyleTwinSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SynapseColors.CarbonSurface,
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.BoneAccent,
            )
            Spacer(modifier = Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
internal fun ControlSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.PureWhite,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
            )
        }
        LightSwitchToggle(checked = checked, onCheckedChange = onCheckedChange, label = title)
    }
}

@Composable
internal fun monochromeFieldColors() =
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = SynapseColors.PureWhite,
        unfocusedTextColor = SynapseColors.BoneAccent,
        focusedBorderColor = SynapseColors.PureWhite,
        unfocusedBorderColor = SynapseColors.AshDivider,
        focusedLabelColor = SynapseColors.PureWhite,
        unfocusedLabelColor = SynapseColors.SilverLabel,
        cursorColor = SynapseColors.PureWhite,
    )
