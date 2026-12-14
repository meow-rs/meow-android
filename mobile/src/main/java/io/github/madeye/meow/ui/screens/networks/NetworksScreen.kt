package io.github.madeye.meow.ui.screens.networks

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.madeye.meow.R
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.WifiIdentity
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeCommand.Result
import io.github.madeye.meow.preference.WifiModeRule
import io.github.madeye.meow.preference.WifiModeState
import io.github.madeye.meow.ui.components.GlassCard
import io.github.madeye.meow.ui.components.SectionHeader
import io.github.madeye.meow.ui.theme.meow
import kotlinx.coroutines.launch

@Composable
internal fun NetworksScreen(
    state: WifiModeState,
    padding: PaddingValues,
    onRemember: () -> Unit,
    onCommand: suspend (WifiModeCommand) -> Result,
) {
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var updateError by remember { mutableStateOf(false) }
    val currentRule = state.remembered.takeIf { state.wifi }
    val rememberedRules = state.config.rules.filterNot { it.ssid == currentRule?.ssid }
    fun send(command: WifiModeCommand) {
        scope.launch { updateError = onCommand(command) == Result.Failed }
    }

    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = padding.calculateTopPadding() + 8.dp,
            bottom = padding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.testTag("wifi_networks"),
    ) {
        item {
            val supported = WifiIdentity.supported(Build.VERSION.SDK_INT)
            GlassCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.wifi_switch_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(if (supported) R.string.wifi_switch_subtitle else R.string.wifi_unsupported),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.meow.mutedText,
                        )
                    }
                    val switchLabel = stringResource(R.string.wifi_switch_title)
                    Switch(
                        checked = supported && state.config.enabled,
                        enabled = supported,
                        onCheckedChange = { send(WifiModeCommand.Configure(enabled = it)) },
                        modifier = Modifier.testTag("wifi_switch").semantics { contentDescription = switchLabel },
                    )
                }
            }
        }
        if (updateError) item { Text(stringResource(R.string.wifi_action_failed), color = MaterialTheme.meow.danger) }
        if (state.wifi) {
            item { SectionHeader(stringResource(R.string.wifi_connected_now)) }
            item {
                val colors = MaterialTheme.meow
                val title = state.ssid ?: if (state.config.enabled) wifiUnavailable(state.access)
                    else stringResource(R.string.wifi_connected_unnamed)
                val edit = if (currentRule != null) {
                    Modifier.clip(MaterialTheme.shapes.small)
                        .clickable(role = Role.Button) { editing = currentRule.ssid }
                } else Modifier
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("wifi_current"),
                    shape = MaterialTheme.shapes.large,
                    color = colors.panel,
                    border = BorderStroke(1.dp, colors.accent),
                ) {
                    NetworkLine(title, Modifier.padding(horizontal = 12.dp, vertical = 8.dp).then(edit), colors.accent) {
                        if (currentRule != null) {
                            ModePill(state.mode)
                        } else if (state.config.enabled) {
                            FilledTonalButton(
                                onClick = onRemember,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Text(stringResource(R.string.wifi_remember))
                            }
                        }
                    }
                }
            }
        }
        item { SectionHeader(stringResource(R.string.wifi_remembered)) }
        item {
            if (rememberedRules.isEmpty()) {
                val emptyMessage = if (currentRule == null) R.string.wifi_empty else R.string.wifi_no_other_remembered
                Text(stringResource(emptyMessage), color = MaterialTheme.meow.mutedText)
            } else {
                GlassCard(
                    modifier = Modifier.fillMaxWidth().testTag("wifi_remembered"),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Column(Modifier.clip(MaterialTheme.shapes.large)) {
                        rememberedRules.forEachIndexed { index, rule ->
                            key(rule.ssid) {
                                if (index > 0) HorizontalDivider(color = MaterialTheme.meow.border)
                                RememberedNetworkRow(rule, onEdit = { editing = rule.ssid }) {
                                    val result = onCommand(WifiModeCommand.SetRule(rule.ssid, null))
                                    updateError = result == Result.Failed
                                    result == Result.Applied
                                }
                            }
                        }
                    }
                }
            }
        }
        item { SectionHeader(stringResource(R.string.wifi_everywhere_else)) }
        item {
            GlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NetworkLine(stringResource(R.string.wifi_everywhere_detail)) { ModePill(state.defaultMode) }
                    val follow = stringResource(R.string.wifi_follow_profile)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(follow, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = state.followsProfile,
                            onCheckedChange = { followProfile ->
                                send(WifiModeCommand.Configure(if (followProfile) null else state.defaultMode))
                            },
                            modifier = Modifier.testTag("wifi_follow_profile").semantics { contentDescription = follow },
                        )
                    }
                    if (!state.followsProfile) {
                        ModeSegments(state.defaultMode) { send(WifiModeCommand.Configure(it)) }
                    }
                }
            }
        }
        item {
            val accent = MaterialTheme.meow.accent
            OutlinedButton(
                onClick = { adding = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = accent),
                border = BorderStroke(1.dp, accent),
            ) {
                Text(stringResource(R.string.wifi_add))
            }
        }
    }

    val rule = state.config.find(editing)
    if (adding || rule != null) {
        NetworkEditSheet(
            rule = rule,
            defaultMode = state.defaultMode,
            connected = rule != null && rule.ssid == currentRule?.ssid,
            names = state.config.rules.map { it.ssid }.toSet(),
            dismiss = { adding = false; editing = null },
            onCommand = onCommand,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RememberedNetworkRow(rule: WifiModeRule, onEdit: () -> Unit, onForget: suspend () -> Boolean) {
    val swipe = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.meow
    SwipeToDismissBox(
        state = swipe,
        enableDismissFromStartToEnd = false,
        onDismiss = {
            if (it == SwipeToDismissBoxValue.EndToStart) {
                scope.launch { if (!onForget()) swipe.reset() }
            }
        },
        backgroundContent = {
            Box(
                Modifier.fillMaxSize().background(colors.danger.copy(alpha = 0.12f)).padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(Icons.Filled.DeleteOutline, contentDescription = null, tint = colors.danger)
            }
        },
    ) {
        NetworkLine(
            title = rule.ssid,
            modifier = Modifier.heightIn(min = 56.dp).background(colors.panel)
                .clickable(role = Role.Button, onClick = onEdit).padding(horizontal = 16.dp),
            wifiTint = colors.mutedText,
        ) {
            ModePill(rule.routeMode)
        }
    }
}

@Composable
private fun NetworkLine(
    title: String,
    modifier: Modifier = Modifier,
    wifiTint: Color? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        wifiTint?.let { Icon(Icons.Filled.Wifi, contentDescription = null, tint = it) }
        Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        trailing()
    }
}

@Composable
private fun ModePill(mode: RouteMode) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.meow.panelRaised) {
        Text(modeName(mode), Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NetworkEditSheet(
    rule: WifiModeRule?,
    defaultMode: RouteMode,
    connected: Boolean,
    names: Set<String>,
    dismiss: () -> Unit,
    onCommand: suspend (WifiModeCommand) -> Result,
) {
    var name by remember(rule?.ssid) { mutableStateOf(rule?.ssid.orEmpty()) }
    var mode by remember(rule?.ssid) { mutableStateOf(rule?.routeMode ?: defaultMode) }
    var error by remember(rule?.ssid) { mutableStateOf<Result?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun submit(command: WifiModeCommand) {
        busy = true
        scope.launch {
            val result = onCommand(command)
            busy = false
            if (result == Result.Applied) dismiss() else error = result
        }
    }

    ModalBottomSheet(onDismissRequest = { if (!busy) dismiss() }, containerColor = MaterialTheme.meow.panel) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
                .testTag("wifi_edit_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(rule?.ssid ?: stringResource(R.string.wifi_add), style = MaterialTheme.typography.headlineSmall)
            if (connected) {
                val statusColor = MaterialTheme.meow.connected
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(6.dp).background(statusColor, CircleShape))
                    Text(stringResource(R.string.wifi_connected_now), color = statusColor,
                        style = MaterialTheme.typography.labelMedium)
                }
            }
            if (rule == null) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it; error = null },
                    label = { Text(stringResource(R.string.wifi_name)) },
                    singleLine = true, isError = error == Result.InvalidName || error == Result.Duplicate,
                    modifier = Modifier.fillMaxWidth().testTag("wifi_name"),
                )
            }
            Text(stringResource(R.string.wifi_mode_label), style = MaterialTheme.typography.titleSmall)
            ModeSegments(mode, enabled = !busy, onSelect = { mode = it })
            // Per-network options belong here, before the sheet actions.
            if (error != null) {
                Text(
                    stringResource(when (error) {
                        Result.InvalidName -> R.string.wifi_name_invalid
                        Result.Duplicate -> R.string.wifi_name_duplicate
                        else -> R.string.wifi_action_failed
                    }),
                    color = MaterialTheme.meow.danger,
                )
            }
            if (rule != null) {
                TextButton(onClick = { submit(WifiModeCommand.SetRule(rule.ssid, null)) }, enabled = !busy) {
                    Text(stringResource(R.string.wifi_forget), color = MaterialTheme.meow.danger)
                }
            }
            Button(
                onClick = {
                    error = when {
                        !WifiModeRule.validName(name) -> Result.InvalidName
                        rule == null && name in names -> Result.Duplicate
                        else -> null
                    }
                    if (error == null) {
                        submit(WifiModeCommand.SetRule(name, mode, create = rule == null))
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.wifi_done)) }
        }
    }
}
