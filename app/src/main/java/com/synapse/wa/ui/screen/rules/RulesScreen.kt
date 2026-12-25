package com.synapse.wa.ui.screen.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.data.db.TtlTargetType
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.MonochromeEmptyState
import com.synapse.wa.ui.components.MonochromeSkeletonList
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme

@Composable
fun RulesScreen(
    state: RulesUiState,
    onEvent: (RulesEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var showAddRuleDialog by remember { mutableStateOf(false) }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TabButton(
                text = "SPAM RULES",
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                modifier = Modifier.weight(1f),
            )
            TabButton(
                text = "TTL & ALLOWLIST",
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                modifier = Modifier.weight(1f),
            )
        }

        state.statusMessage?.let { msg ->
            Surface(
                color = SynapseColors.PureWhite,
                onClick = { onEvent(RulesEvent.ClearMessage) },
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

        if (selectedTab == 0) {
            SpamRulesTabContent(
                state = state,
                onEvent = onEvent,
                onAddRuleClick = { showAddRuleDialog = true },
                modifier = Modifier.weight(1f),
            )
        } else {
            TtlAndAllowlistTabContent(
                state = state,
                onEvent = onEvent,
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (showAddRuleDialog) {
        AddCustomRuleDialog(
            onDismiss = { showAddRuleDialog = false },
            onConfirm = { name, pattern, isRegex ->
                onEvent(RulesEvent.AddCustomSpamRule(name, pattern, isRegex, 0.70f))
                showAddRuleDialog = false
            },
        )
    }
}

@Composable
private fun SpamRulesTabContent(
    state: RulesUiState,
    onEvent: (RulesEvent) -> Unit,
    onAddRuleClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "UNKNOWN LINK WEIGHT: ${"%.2f".format(state.unknownSenderLinkWeight)}",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.SilverLabel,
            )
            DarkGlassButton(
                text = "+ ADD RULE",
                onClick = onAddRuleClick,
            )
        }

        if (state.isLoading) {
            MonochromeSkeletonList(
                itemCount = 4,
                itemMinHeight = 88.dp,
                modifier = Modifier.weight(1f),
            )
        } else if (state.spamRules.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                MonochromeEmptyState(
                    title = "NO SPAM RULES",
                    message = "Create a keyword or regex rule to start flagging junk chats locally.",
                    ctaLabel = "+ ADD RULE",
                    onCtaClick = onAddRuleClick,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.spamRules, key = { it.ruleId }) { rule ->
                    SpamRuleCard(
                        rule = rule,
                        onToggle = { enabled -> onEvent(RulesEvent.ToggleSpamRule(rule.ruleId, enabled)) },
                        onDelete = { onEvent(RulesEvent.DeleteCustomSpamRule(rule.ruleId)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TtlAndAllowlistTabContent(
    state: RulesUiState,
    onEvent: (RulesEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SpinningBorderButton(
            text = stringResource(R.string.action_evaluate_ttl),
            onClick = { onEvent(RulesEvent.EvaluateTtlNow) },
            modifier = Modifier.fillMaxWidth(),
        )

        if (state.isLoading) {
            MonochromeSkeletonList(
                itemCount = 3,
                itemMinHeight = 96.dp,
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.ttlRules, key = { it.ruleId }) { ttl ->
                    TtlRuleCard(
                        rule = ttl,
                        onUpdate = { days, enabled ->
                            onEvent(RulesEvent.UpdateTtlRule(ttl.ruleId, days, enabled))
                        },
                    )
                }
                item(key = "allowlist_header") {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "ALLOWLISTED CHATS (${state.allowlistedChats.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = SynapseColors.BoneAccent,
                    )
                }
                items(state.allowlistedChats, key = { it.chatKey }) { chat ->
                    Surface(
                        color = SynapseColors.CarbonSurface,
                        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = chat.displayTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = SynapseColors.PureWhite,
                                modifier = Modifier.weight(1f),
                            )
                            DarkGlassButton(
                                text = "UNALLOWLIST",
                                onClick = { onEvent(RulesEvent.RemoveAllowlist(chat.chatKey)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabButton(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        color = if (selected) SynapseColors.PureWhite else SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, if (selected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 10.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
        )
    }
}

@Composable
private fun SpamRuleCard(
    rule: SpamRuleEntity,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 88.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = rule.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = SynapseColors.PureWhite,
                    )
                    Text(
                        text =
                            buildString {
                                append("W=${rule.weight} • HITS=${rule.matchCount} • ")
                                append(if (rule.isRegex) "REGEX" else "KEYWORD")
                            },
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                }
                LightSwitchToggle(
                    checked = rule.isEnabled,
                    onCheckedChange = onToggle,
                    label = "Toggle ${rule.name}",
                )
            }
            Text(
                text = rule.pattern,
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.BoneAccent,
            )
            if (!rule.isBuiltIn) {
                DarkGlassButton(text = "DELETE RULE", onClick = onDelete)
            }
        }
    }
}

@Composable
private fun TtlRuleCard(
    rule: TtlRuleEntity,
    onUpdate: (Int, Boolean) -> Unit,
) {
    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 96.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = rule.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = SynapseColors.PureWhite,
                    )
                    Text(
                        text = "${rule.targetType.name} • QUEUE ONLY (SAFE)",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                }
                LightSwitchToggle(
                    checked = rule.isEnabled,
                    onCheckedChange = { onUpdate(rule.retentionDays, it) },
                    label = "Toggle ${rule.name}",
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(7, 14, 30, 60, 90).forEach { days ->
                    val active = rule.retentionDays == days
                    Surface(
                        onClick = { onUpdate(days, rule.isEnabled) },
                        color = if (active) SynapseColors.PureWhite else SynapseColors.Obsidian,
                        border = BorderStroke(1.dp, SynapseColors.AshDivider),
                    ) {
                        Text(
                            text = "${days}D",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddCustomRuleDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String, Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var pattern by remember { mutableStateOf("") }
    var isRegex by remember { mutableStateOf(false) }

    val fieldColors =
        OutlinedTextFieldDefaults.colors(
            focusedTextColor = SynapseColors.PureWhite,
            unfocusedTextColor = SynapseColors.BoneAccent,
            focusedBorderColor = SynapseColors.PureWhite,
            unfocusedBorderColor = SynapseColors.AshDivider,
            cursorColor = SynapseColors.PureWhite,
        )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        title = {
            Text("NEW SPAM RULE", style = MaterialTheme.typography.titleLarge, color = SynapseColors.PureWhite)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Rule Name", color = SynapseColors.SilverLabel) },
                    colors = fieldColors,
                    singleLine = true,
                )
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("Keyword or Regex", color = SynapseColors.SilverLabel) },
                    colors = fieldColors,
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("USE REGEX", style = MaterialTheme.typography.labelMedium, color = SynapseColors.BoneAccent)
                    LightSwitchToggle(checked = isRegex, onCheckedChange = { isRegex = it }, label = "Use regex")
                }
            }
        },
        confirmButton = {
            DarkGlassButton(text = "SAVE RULE", onClick = { onConfirm(name, pattern, isRegex) })
        },
        dismissButton = {
            DarkGlassButton(text = "CANCEL", onClick = onDismiss)
        },
    )
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun RulesScreenPreview() {
    SynapseTheme(forceReducedMotion = true) {
        RulesScreen(
            state =
                RulesUiState(
                    ttlRules =
                        listOf(
                            TtlRuleEntity("1", "Promo > 14d", TtlTargetType.PROMO_FLAGGED, 14, true, updatedAtMs = 0L),
                        ),
                ),
            onEvent = {},
        )
    }
}
