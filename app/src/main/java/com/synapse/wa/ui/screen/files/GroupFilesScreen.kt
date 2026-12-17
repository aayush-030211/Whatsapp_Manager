package com.synapse.wa.ui.screen.files

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.data.db.AttributionStatus
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.GroupFolderSummary
import com.synapse.wa.data.db.SortedFileEntity
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.screen.dashboard.formatBytes
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme
import java.io.File

@Composable
fun GroupFilesScreen(
    state: GroupFilesUiState,
    onEvent: (GroupFilesEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    var reassignTargetFile by remember { mutableStateOf<SortedFileEntity?>(null) }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MoveModeBanner(
            moveModeEnabled = state.moveModeEnabled,
            onToggleMoveMode = { onEvent(GroupFilesEvent.RequestMoveModeChange(it)) },
        )

        state.statusMessage?.let { msg ->
            Surface(
                color = SynapseColors.PureWhite,
                onClick = { onEvent(GroupFilesEvent.ClearStatus) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = msg,
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.PitchBlack,
                )
            }
        }

        if (state.selectedFolder != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "FOLDER // ${state.selectedFolder}",
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "<- FOLDERS",
                    onClick = { onEvent(GroupFilesEvent.OpenFolder(null)) },
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.folderFiles, key = { it.id }) { file ->
                    SortedFileRow(
                        file = file,
                        canReassign = state.knownGroups.isNotEmpty(),
                        onReassignClick = { reassignTargetFile = file },
                    )
                }
            }
        } else {
            SpinningBorderButton(
                text = stringResource(R.string.action_run_reconcile),
                onClick = { onEvent(GroupFilesEvent.ReconcileNow) },
                modifier = Modifier.fillMaxWidth(),
            )

            if (state.folders.isEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(SynapseColors.Obsidian),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.empty_sorted_files),
                        style = MaterialTheme.typography.bodyMedium,
                        color = SynapseColors.SilverLabel,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(state.folders, key = { it.sanitizedFolderName }) { folder ->
                        FolderCell(
                            folder = folder,
                            onClick = { onEvent(GroupFilesEvent.OpenFolder(folder.sanitizedFolderName)) },
                        )
                    }
                }
            }
        }
    }

    if (state.showMoveWarningDialog) {
        MoveModeWarningDialog(
            onConfirmEnable = { onEvent(GroupFilesEvent.ConfirmEnableMoveMode) },
            onDismiss = { onEvent(GroupFilesEvent.DismissMoveModeDialog) },
        )
    }

    reassignTargetFile?.let { file ->
        ReassignGroupDialog(
            groups = state.knownGroups,
            onDismiss = { reassignTargetFile = null },
            onSelectGroup = { group ->
                onEvent(GroupFilesEvent.ReassignFile(file.id, group))
                reassignTargetFile = null
            },
        )
    }
}

@Composable
private fun MoveModeWarningDialog(
    onConfirmEnable: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        title = {
            Text(
                text = stringResource(R.string.warning_move_mode_title),
                style = MaterialTheme.typography.titleLarge,
                color = SynapseColors.PureWhite,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.warning_move_mode_body),
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.BoneAccent,
            )
        },
        confirmButton = {
            DarkGlassButton(text = "ENABLE MOVE", onClick = onConfirmEnable)
        },
        dismissButton = {
            DarkGlassButton(text = "KEEP COPY MODE", onClick = onDismiss)
        },
    )
}

@Composable
private fun MoveModeBanner(
    moveModeEnabled: Boolean,
    onToggleMoveMode: (Boolean) -> Unit,
) {
    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (moveModeEnabled) "TRANSFER: MOVE (OPT-IN)" else "TRANSFER: COPY-VERIFY",
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                )
                Text(
                    text =
                        if (moveModeEnabled) {
                            "DELETES WHATSAPP SOURCE AFTER SHA-256"
                        } else {
                            "PRESERVES WHATSAPP ORIGINALS"
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            LightSwitchToggle(
                checked = moveModeEnabled,
                onCheckedChange = onToggleMoveMode,
                label = "Opt-in move mode",
            )
        }
    }
}

@Composable
private fun FolderCell(
    folder: GroupFolderSummary,
    onClick: () -> Unit,
) {
    val isUnsorted = folder.sanitizedFolderName == "Unsorted"
    Surface(
        onClick = onClick,
        color = if (isUnsorted) SynapseColors.PureWhite else SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, if (isUnsorted) SynapseColors.PureWhite else SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = folder.assignedGroupTitle,
                style = MaterialTheme.typography.titleMedium,
                color = if (isUnsorted) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${folder.fileCount} FILES • ${formatBytes(folder.totalBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = if (isUnsorted) SynapseColors.SlateMuted else SynapseColors.SilverLabel,
            )
        }
    }
}

@Composable
private fun SortedFileRow(
    file: SortedFileEntity,
    canReassign: Boolean,
    onReassignClick: () -> Unit,
) {
    val name = File(file.sourcePath).name
    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                color = SynapseColors.PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text =
                    buildString {
                        append("${file.mediaType.name} • ${formatBytes(file.sizeBytes)}")
                        append(" • SHA256:${file.sha256.take(8)}")
                        append(" • CONF=${(file.attributionConfidence * 100).toInt()}%")
                    },
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
            )
            Text(
                text =
                    "${file.attributionStatus.name} (${file.attributionReason})" +
                        if (file.isDuplicateSkipped) " [DEDUPED]" else "",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.BoneAccent,
            )
            if (canReassign && file.attributionStatus == AttributionStatus.UNSORTED) {
                DarkGlassButton(
                    text = stringResource(R.string.action_reassign_group),
                    onClick = onReassignClick,
                )
            }
        }
    }
}

@Composable
private fun ReassignGroupDialog(
    groups: List<ChatEntity>,
    onDismiss: () -> Unit,
    onSelectGroup: (ChatEntity) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        title = {
            Text("ASSIGN TO GROUP", style = MaterialTheme.typography.titleLarge, color = SynapseColors.PureWhite)
        },
        text = {
            LazyColumn(
                modifier = Modifier.height(260.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(groups, key = { it.chatKey }) { group ->
                    Surface(
                        onClick = { onSelectGroup(group) },
                        color = SynapseColors.Obsidian,
                        border = BorderStroke(1.dp, SynapseColors.AshDivider),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = group.displayTitle,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = SynapseColors.PureWhite,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            DarkGlassButton(text = "CANCEL", onClick = onDismiss)
        },
    )
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun GroupFilesPreview() {
    SynapseTheme(forceReducedMotion = true) {
        GroupFilesScreen(
            state =
                GroupFilesUiState(
                    folders =
                        listOf(
                            GroupFolderSummary("Unsorted", "Unsorted", null, 3, 12_000_000L, 3),
                            GroupFolderSummary("Dev_Ops", "Dev Ops", "k1", 19, 88_000_000L, 0),
                        ),
                ),
            onEvent = {},
        )
    }
}
