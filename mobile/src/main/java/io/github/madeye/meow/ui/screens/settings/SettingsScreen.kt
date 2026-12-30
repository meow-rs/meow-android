package io.github.madeye.meow.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.madeye.meow.BuildConfig
import io.github.madeye.meow.R
import io.github.madeye.meow.preference.BUILTIN_CAPTIVE_PORTAL_DOMAINS
import io.github.madeye.meow.preference.ThemeMode
import io.github.madeye.meow.preference.UpdateChannel
import io.github.madeye.meow.ui.components.GlassCard
import io.github.madeye.meow.ui.components.NavRow
import io.github.madeye.meow.ui.components.SectionHeader
import io.github.madeye.meow.ui.theme.MeowTextStyles
import io.github.madeye.meow.ui.theme.meow

@Composable
fun SettingsScreen(
    state: SettingsUiState,
    contentPadding: PaddingValues,
    onPerAppProxy: () -> Unit,
    onCaptivePortal: () -> Unit,
    onShowExitIpChange: (Boolean) -> Unit,
    onBuiltinDnsChange: (Boolean) -> Unit,
    onIpv6Change: (Boolean) -> Unit,
    onStartOnBootChange: (Boolean) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onUpdateChannelChange: (UpdateChannel) -> Unit,
    onCheckForUpdates: () -> Unit,
    onPrivacyPolicy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unavailable = stringResource(R.string.settings_version_unavailable)
    var themeDialog by remember { mutableStateOf(false) }
    var updateChannelDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(
                top = contentPadding.calculateTopPadding(),
                bottom = contentPadding.calculateBottomPadding() + 16.dp,
            )
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionHeader(stringResource(R.string.settings_general))
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            InfoRow(
                icon = Icons.Filled.Info,
                title = stringResource(R.string.settings_version),
                value = state.appVersion.ifEmpty { unavailable },
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            InfoRow(
                icon = Icons.Filled.Memory,
                title = stringResource(R.string.settings_engine),
                value = state.engineVersion.ifEmpty { unavailable },
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            // The subtitle names where a tap goes: the GitHub check sends the
            // user's address to GitHub.
            NavRow(
                title = stringResource(R.string.settings_check_updates),
                icon = Icons.Filled.SystemUpdate,
                onClick = onCheckForUpdates,
                subtitle = stringResource(
                    when {
                        BuildConfig.PLAY_STORE -> R.string.settings_updates_play
                        state.updateChannel == UpdateChannel.ALPHA -> R.string.settings_updates_github_alpha
                        else -> R.string.settings_updates_github
                    },
                ),
                trailing = if (state.checkingForUpdate) {
                    { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }
                } else {
                    null
                },
            )
            if (!BuildConfig.PLAY_STORE) {
                HorizontalDivider(color = MaterialTheme.meow.border)
                NavRow(
                    title = stringResource(R.string.settings_update_channel),
                    icon = Icons.Filled.NewReleases,
                    onClick = { updateChannelDialog = true },
                    subtitle = stringResource(state.updateChannel.labelRes),
                    modifier = Modifier.testTag("settings_update_channel"),
                )
            }
            HorizontalDivider(color = MaterialTheme.meow.border)
            NavRow(
                title = stringResource(R.string.settings_theme),
                icon = Icons.Filled.DarkMode,
                onClick = { themeDialog = true },
                subtitle = stringResource(state.themeMode.labelRes),
            )
        }

        Spacer(Modifier.height(8.dp))
        SectionHeader(stringResource(R.string.settings_network))
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            // The subtitle names the catch: phones whose system keeps apps
            // from starting at boot need meow allowed there too.
            SwitchRow(
                icon = Icons.Filled.PowerSettingsNew,
                title = stringResource(R.string.settings_start_on_boot),
                subtitle = stringResource(R.string.settings_start_on_boot_desc),
                checked = state.startOnBoot,
                onCheckedChange = onStartOnBootChange,
                modifier = Modifier.testTag("settings_start_on_boot"),
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            NavRow(
                title = stringResource(R.string.perapp_title),
                icon = Icons.Filled.Apps,
                onClick = onPerAppProxy,
                subtitle = stringResource(R.string.perapp_desc),
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            // Off runs on the profile's `dns:` nameservers; on is the way out
            // when those load but do not answer on this network.
            SwitchRow(
                icon = Icons.Filled.Dns,
                title = stringResource(R.string.settings_builtin_dns),
                subtitle = stringResource(R.string.settings_builtin_dns_desc),
                checked = state.builtinDns,
                onCheckedChange = onBuiltinDnsChange,
                modifier = Modifier.testTag("settings_builtin_dns"),
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            NavRow(
                title = stringResource(R.string.settings_captive_portal),
                icon = Icons.Filled.Wifi,
                onClick = onCaptivePortal,
                subtitle = when {
                    !state.captivePortalBypass ->
                        stringResource(R.string.settings_captive_portal_summary_off)
                    state.captivePortalRules.isEmpty() ->
                        stringResource(
                            R.string.settings_captive_portal_summary_on_builtin,
                            BUILTIN_CAPTIVE_PORTAL_DOMAINS.size,
                        )
                    else ->
                        stringResource(
                            R.string.settings_captive_portal_summary_on_custom,
                            BUILTIN_CAPTIVE_PORTAL_DOMAINS.size,
                            state.captivePortalRules.size,
                        )
                },
                modifier = Modifier.testTag("settings_captive_portal"),
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            // Off (the default) keeps IPv6 off the TUN even when the profile
            // asks for it. The addresses are fixed at connect, so a flip
            // waits for the next one.
            SwitchRow(
                icon = Icons.Filled.Language,
                title = stringResource(R.string.settings_ipv6),
                subtitle = stringResource(R.string.settings_ipv6_desc),
                checked = state.ipv6,
                onCheckedChange = onIpv6Change,
                modifier = Modifier.testTag("settings_ipv6"),
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            // The subtitle names the services: every check sends them the
            // user's address.
            SwitchRow(
                icon = Icons.Filled.Public,
                title = stringResource(R.string.settings_show_exit_ip),
                subtitle = stringResource(R.string.settings_show_exit_ip_desc),
                checked = state.showExitIp,
                onCheckedChange = onShowExitIpChange,
                modifier = Modifier.testTag("settings_show_exit_ip"),
            )
        }

        Spacer(Modifier.height(8.dp))
        SectionHeader(stringResource(R.string.settings_about))
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            NavRow(
                title = stringResource(R.string.settings_privacy_policy),
                icon = Icons.Filled.Info,
                onClick = onPrivacyPolicy,
            )
            HorizontalDivider(color = MaterialTheme.meow.border)
            InfoRow(
                icon = Icons.Filled.Code,
                title = stringResource(R.string.settings_source_code),
                value = stringResource(R.string.settings_source_url),
            )
        }
    }

    if (themeDialog) {
        AlertDialog(
            onDismissRequest = { themeDialog = false },
            title = { Text(stringResource(R.string.settings_theme)) },
            // Picking a row applies and closes; no confirm button.
            confirmButton = {},
            text = {
                Column(Modifier.selectableGroup()) {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = mode == state.themeMode,
                                    role = Role.RadioButton,
                                ) {
                                    onThemeModeChange(mode)
                                    themeDialog = false
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Null: the row's selectable owns the click.
                            RadioButton(selected = mode == state.themeMode, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(mode.labelRes),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            },
        )
    }

    if (!BuildConfig.PLAY_STORE && updateChannelDialog) {
        AlertDialog(
            onDismissRequest = { updateChannelDialog = false },
            title = { Text(stringResource(R.string.settings_update_channel)) },
            // Picking a row applies and closes; no confirm button.
            confirmButton = {},
            text = {
                Column(Modifier.selectableGroup()) {
                    UpdateChannel.entries.forEach { channel ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = channel == state.updateChannel,
                                    role = Role.RadioButton,
                                ) {
                                    onUpdateChannelChange(channel)
                                    updateChannelDialog = false
                                }
                                .padding(vertical = 10.dp)
                                .testTag("update_channel_${channel.toWire()}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Null: the row's selectable owns the click.
                            RadioButton(selected = channel == state.updateChannel, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(channel.labelRes),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = stringResource(channel.descRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.meow.mutedText,
                                )
                            }
                        }
                    }
                }
            },
        )
    }
}

/** The string naming the mode in Settings' row and picker. */
private val ThemeMode.labelRes: Int
    get() = when (this) {
        ThemeMode.SYSTEM -> R.string.theme_mode_system
        ThemeMode.LIGHT -> R.string.theme_mode_light
        ThemeMode.DARK -> R.string.theme_mode_dark
    }

private val UpdateChannel.labelRes: Int
    get() = when (this) {
        UpdateChannel.STABLE -> R.string.update_channel_stable
        UpdateChannel.ALPHA -> R.string.update_channel_alpha
    }

private val UpdateChannel.descRes: Int
    get() = when (this) {
        UpdateChannel.STABLE -> R.string.update_channel_stable_desc
        UpdateChannel.ALPHA -> R.string.update_channel_alpha_desc
    }

/** [NavRow]'s rhythm with a switch in place of the chevron; the whole row toggles. */
@Composable
private fun SwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.meow
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .background(colors.accent.copy(alpha = 0.10f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(17.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = colors.mutedText)
        }
        // Null: the row's toggleable owns the click and the semantics.
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** Non-interactive counterpart to [NavRow]: same rhythm, no chevron, no dimming. */
@Composable
private fun InfoRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
) {
    val colors = MaterialTheme.meow
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .background(colors.accent.copy(alpha = 0.10f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(17.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.merge(MeowTextStyles.monoDigits),
            color = colors.mutedText,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
