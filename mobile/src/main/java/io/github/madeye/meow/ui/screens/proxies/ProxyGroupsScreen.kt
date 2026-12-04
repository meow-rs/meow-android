package io.github.madeye.meow.ui.screens.proxies

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.madeye.meow.R
import io.github.madeye.meow.bg.BaseService
import io.github.madeye.meow.ui.components.DelayBadge
import io.github.madeye.meow.ui.components.GlassCard
import io.github.madeye.meow.ui.theme.meow

/**
 * The Proxy Groups tab, after meow-ios's: one expandable card per group. A
 * tap on a node selects it; a long press opens its detail page
 * ([onOpenNode], with the group's test URL).
 */
@Composable
fun ProxyGroupsScreen(
    state: ProxyGroupsUiState,
    contentPadding: PaddingValues,
    onToggleExpanded: (String) -> Unit,
    onSelectNode: (String, String) -> Unit,
    onTestGroup: (String) -> Unit,
    onRetry: () -> Unit,
    onOpenNode: (node: String, testUrl: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .testTag("proxy_groups_root"),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.refreshFailed) {
            item {
                GlassCard {
                    Text(
                        text = stringResource(
                            if (state.groups.isEmpty()) R.string.proxy_groups_refresh_failed
                            else R.string.proxy_groups_refresh_stale,
                        ),
                        color = MaterialTheme.meow.mutedText,
                    )
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.common_retry)) }
                }
            }
        }
        if (state.groups.isEmpty() && !state.refreshFailed) {
            item { Placeholder(state) }
        } else {
            items(state.groups, key = { it.name }) { group ->
                ProxyGroupCard(
                    group = group,
                    expanded = state.expandedGroup == group.name,
                    onToggleExpanded = { onToggleExpanded(group.name) },
                    onSelectNode = { node -> onSelectNode(group.name, node) },
                    onOpenNode = { node -> onOpenNode(node, group.testUrl) },
                    onTest = { onTestGroup(group.name) },
                )
            }
        }
    }
}

/**
 * The tab's info button: a long press is not something anyone finds by
 * looking, so this says what a node row answers to and what its detail page
 * offers (the page's own row titles, so the two never drift).
 */
@Composable
fun ProxyGroupsTipsDialog(onDismiss: () -> Unit) {
    val details = listOf(R.string.proxy_detail_type, R.string.proxy_detail_udp) + ProxyProbe.entries.map { it.title }
    val body = MaterialTheme.typography.bodyMedium
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.proxy_groups_tips)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag("proxy_groups_tips_dialog"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.proxy_groups_tips_tap), style = body)
                Spacer(Modifier.size(4.dp))
                Text(stringResource(R.string.proxy_groups_tips_long_press), style = body)
                details.forEach { label ->
                    Text("•  ${stringResource(label)}", style = body, modifier = Modifier.padding(start = 8.dp))
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    text = stringResource(R.string.proxy_groups_tips_connect),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.meow.mutedText,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        },
    )
}

/** Why there are no groups to show; the VPN switch itself lives on Home. */
@Composable
private fun Placeholder(state: ProxyGroupsUiState) {
    val message = when {
        !state.hasProfile -> R.string.proxy_no_subscription_hint
        state.state == BaseService.State.Connected -> R.string.proxy_no_groups
        state.state == BaseService.State.Connecting -> R.string.proxy_groups_connecting
        else -> R.string.proxy_groups_disconnected
    }
    GlassCard {
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.meow.mutedText,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        )
    }
}

@Composable
private fun ProxyGroupCard(
    group: ProxyGroupUi,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelectNode: (String) -> Unit,
    onOpenNode: (String) -> Unit,
    onTest: () -> Unit,
) {
    val colors = MaterialTheme.meow
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "chevron",
    )

    GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = group.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "${group.type} · ${group.now}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                )
            }
            val testProgress = group.testProgress
            if (testProgress != null) {
                // Fills as members report in; eased so a burst of results
                // doesn't make it jump.
                val shown by animateFloatAsState(targetValue = testProgress, label = "testProgress")
                val testingLabel = stringResource(R.string.proxy_testing)
                // The button's footprint, so the chevron doesn't shift.
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        progress = { shown },
                        modifier = Modifier
                            .size(18.dp)
                            .semantics { contentDescription = testingLabel },
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                IconButton(onClick = onTest) {
                    Icon(
                        Icons.Filled.Bolt,
                        contentDescription = stringResource(R.string.proxy_url_test_all),
                        tint = colors.accent,
                    )
                }
            }
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = colors.mutedText,
                modifier = Modifier.rotate(chevronRotation),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column {
                HorizontalDivider(color = colors.border)
                group.nodes.forEach { node ->
                    ProxyNodeRow(
                        node = node,
                        onClick = { onSelectNode(node.name) },
                        onLongClick = { onOpenNode(node.name) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProxyNodeRow(node: ProxyNodeUi, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = MaterialTheme.meow
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClickLabel = stringResource(R.string.proxy_node_details),
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
            )
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (node.selected) {
                Icons.Filled.CheckCircle
            } else {
                Icons.Filled.RadioButtonUnchecked
            },
            contentDescription = null,
            tint = if (node.selected) colors.accent else colors.mutedText.copy(alpha = 0.5f),
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.size(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = node.name, style = MaterialTheme.typography.bodyMedium)
            val dialer = node.dialer?.let { stringResource(R.string.proxy_node_dialer, it) }
            if (node.type.isNotEmpty() || dialer != null) {
                Text(
                    text = buildAnnotatedString {
                        if (node.type.isNotEmpty()) {
                            withStyle(SpanStyle(color = colors.mutedText)) { append(node.type) }
                        }
                        if (dialer != null) {
                            if (node.type.isNotEmpty()) {
                                withStyle(SpanStyle(color = colors.mutedText)) { append(" · ") }
                            }
                            withStyle(SpanStyle(color = colors.accent)) { append(dialer) }
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DelayBadge(
            delayMs = (node.delay as? NodeDelay.Measured)?.ms,
            loading = node.delay == NodeDelay.Testing,
            timedOut = node.delay == NodeDelay.TimedOut,
        )
    }
}
