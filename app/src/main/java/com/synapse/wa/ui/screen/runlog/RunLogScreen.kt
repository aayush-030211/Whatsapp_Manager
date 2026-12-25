package com.synapse.wa.ui.screen.runlog

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.data.db.CleanupItemEntity
import com.synapse.wa.data.db.CleanupItemOutcome
import com.synapse.wa.data.db.CleanupRunEntity
import com.synapse.wa.data.db.CleanupRunStatus
import com.synapse.wa.data.db.CleanupRunWithItems
import com.synapse.wa.data.db.SelectorTier
import com.synapse.wa.ui.components.MonochromeEmptyState
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun RunLogScreen(
    runs: List<CleanupRunWithItems>,
    modifier: Modifier = Modifier,
    onNavigateCleanup: (() -> Unit)? = null,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "AUDIT TELEMETRY // RUN LOG",
            style = MaterialTheme.typography.headlineMedium,
            color = SynapseColors.PureWhite,
        )

        if (runs.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                MonochromeEmptyState(
                    title = "NO RUNS RECORDED",
                    message = stringResource(R.string.empty_run_log),
                    ctaLabel = if (onNavigateCleanup != null) "OPEN CLEANUP DOCK" else null,
                    onCtaClick = onNavigateCleanup,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(runs, key = { it.run.runId }) { entry ->
                    RunAuditCard(entry)
                }
            }
        }
    }
}

@Composable
private fun RunAuditCard(entry: CleanupRunWithItems) {
    val run = entry.run
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    val timestamp = fmt.format(Date(run.startedAtMs))

    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$timestamp • ${if (run.isDryRun) "DRY RUN" else "LIVE"}",
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                )
                val statusBg =
                    if (run.status == CleanupRunStatus.COMPLETED) {
                        SynapseColors.PureWhite
                    } else {
                        SynapseColors.Obsidian
                    }
                val statusFg =
                    if (run.status == CleanupRunStatus.COMPLETED) {
                        SynapseColors.PitchBlack
                    } else {
                        SynapseColors.PureWhite
                    }
                Surface(
                    color = statusBg,
                    border = BorderStroke(1.dp, SynapseColors.AshDivider),
                ) {
                    Text(
                        text = run.status.name,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusFg,
                    )
                }
            }

            // Halvorsen Proof inset metric row
            Surface(
                color = SynapseColors.Obsidian,
                border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text =
                        "REQ=${run.requestedCount}  OK=${run.deletedCount}  " +
                            "FAIL=${run.failedCount}  TOKEN=${run.confirmTokenDigest.take(8)}",
                    modifier = Modifier.padding(10.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.BoneAccent,
                )
            }

            run.abortReason?.let { reason ->
                Text(
                    text = "ABORT_REASON: $reason",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.PureWhite,
                )
            }

            entry.items.forEach { item ->
                Text(
                    text =
                        "• ${item.chatTitleSnapshot} -> ${item.outcome.name} [${item.selectorTierUsed.name}]" +
                            (item.failureReason?.let { " ($it)" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun RunLogPreview() {
    SynapseTheme(forceReducedMotion = true) {
        RunLogScreen(
            runs =
                listOf(
                    CleanupRunWithItems(
                        run =
                            CleanupRunEntity(
                                runId = "run-1",
                                startedAtMs = 1700000000000L,
                                finishedAtMs = 1700000005000L,
                                isDryRun = true,
                                confirmTokenDigest = "abcdef123456",
                                requestedCount = 1,
                                deletedCount = 1,
                                status = CleanupRunStatus.COMPLETED,
                            ),
                        items =
                            listOf(
                                CleanupItemEntity(
                                    id = 1L,
                                    runId = "run-1",
                                    queueItemId = 1L,
                                    chatKey = "k1",
                                    chatTitleSnapshot = "Promo Blast",
                                    sourcePackage = "com.whatsapp",
                                    outcome = CleanupItemOutcome.DRY_RUN_VERIFIED,
                                    selectorTierUsed = SelectorTier.VIEW_ID,
                                    attemptedAtMs = 1700000002000L,
                                    durationMs = 850L,
                                ),
                            ),
                    ),
                ),
        )
    }
}
