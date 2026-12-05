package io.github.madeye.meow.ui.screens.home

import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.VpnKeyOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.madeye.meow.R
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.BaseService
import io.github.madeye.meow.traffic.TrafficGroup
import io.github.madeye.meow.traffic.TrafficRow
import io.github.madeye.meow.ui.components.GlassCard
import io.github.madeye.meow.ui.components.NavRow
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficDetailsUiState
import io.github.madeye.meow.ui.screens.networks.ModeSegments
import io.github.madeye.meow.ui.screens.networks.WifiHomeContext
import io.github.madeye.meow.ui.theme.meow

/**
 * The Home tab: the VPN switch with the mode it routes in, what it is doing,
 * then the way into the rules it routes by — the first tab of meow-ios — and
 * today's top traffic.
 * Subscriptions are a page of their own, opened from the app bar; proxy
 * groups have a tab.
 *
 * @param onOpenSubscriptions opens the Subscriptions page, also from the
 *   prompt shown while no profile is selected.
 * @param topTraffic today's traffic ledger, grouped as [TopTrafficCard] picks.
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    contentPadding: PaddingValues,
    onToggle: (Boolean) -> Unit,
    onSelectRouteMode: (RouteMode) -> Unit,
    exitIp: ExitIpUiState,
    exitNat: NatUiState,
    onRefreshExitIp: () -> Unit,
    onOpenSubscriptions: () -> Unit,
    onProxyServers: () -> Unit,
    onRules: () -> Unit,
    topTraffic: TrafficDetailsUiState,
    appIcon: suspend (packageName: String) -> Drawable?,
    onTopTrafficGroup: (TrafficGroup) -> Unit,
    onOpenTraffic: (TrafficGroup) -> Unit,
    onOpenTrafficRow: (TrafficGroup, TrafficRow) -> Unit,
    modifier: Modifier = Modifier,
    onNetworks: () -> Unit = {},
    onRememberWifi: () -> Unit = {},
    onDismissWifi: () -> Unit = {},
    onFixWifi: () -> Unit = {},
) {
    val offlineHint = stringResource(R.string.settings_engine_offline)

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            // The e2e harness waits on this tag rather than on localized text.
            .testTag("home_root"),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusCard(state, onToggle, onSelectRouteMode, onNetworks, onRememberWifi, onDismissWifi, onFixWifi)
        }

        // The switch stays disabled until a profile is selected, and the list
        // to pick one from is on the Subscriptions page, so point there.
        if (state.profileLoaded && !state.hasProfile) {
            item { NoProfileCard(onAdd = onOpenSubscriptions) }
        }

        if (exitIp != ExitIpUiState.Hidden) {
            item { ExitIpCard(state = exitIp, nat = exitNat, onRefresh = onRefreshExitIp) }
        }

        // Provider nodes and rules read the engine's controller API, so they
        // are only reachable while the VPN is up.
        item {
            GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                NavRow(
                    title = stringResource(R.string.proxy_servers_title),
                    icon = Icons.Filled.Dns,
                    onClick = onProxyServers,
                    enabled = state.isConnected,
                    subtitle = offlineHint.takeUnless { state.isConnected },
                )
                androidx.compose.material3.HorizontalDivider(color = MaterialTheme.meow.border)
                NavRow(
                    title = stringResource(R.string.rules_title),
                    icon = Icons.AutoMirrored.Filled.List,
                    onClick = onRules,
                    enabled = state.isConnected,
                    subtitle = offlineHint.takeUnless { state.isConnected },
                )
            }
        }

        // The ledger is read from its file, so the card stays while the VPN
        // is down; it waits for the first read rather than flash empty.
        if (topTraffic.report != null || topTraffic.error != null) {
            item {
                TopTrafficCard(
                    state = topTraffic,
                    appIcon = appIcon,
                    onGroupChange = onTopTrafficGroup,
                    onOpen = onOpenTraffic,
                    onOpenRow = onOpenTrafficRow,
                )
            }
        }
    }
}

/**
 * The switch and the mode it routes in, one card: how the tunnel runs is
 * part of turning it on, and the mode is picked before a connect as often
 * as during one.
 */
@Composable
internal fun StatusCard(
    state: HomeUiState,
    onToggle: (Boolean) -> Unit,
    onSelectRouteMode: (RouteMode) -> Unit,
    onNetworks: () -> Unit,
    onRememberWifi: () -> Unit,
    onDismissWifi: () -> Unit,
    onFixWifi: () -> Unit,
) {
    val colors = MaterialTheme.meow
    val label = stringResource(
        when (state.state) {
            BaseService.State.Connected -> R.string.home_connected
            BaseService.State.Connecting -> R.string.home_connecting
            BaseService.State.Stopping -> R.string.home_disconnecting
            BaseService.State.Stopped -> R.string.home_disconnected
            BaseService.State.Idle -> R.string.home_not_connected
        },
    )
    val tint = when (state.state) {
        BaseService.State.Connected -> colors.connected
        BaseService.State.Connecting, BaseService.State.Stopping -> colors.warning
        else -> colors.mutedText
    }

    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(tint.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (state.isConnected) Icons.Filled.VpnKey else Icons.Filled.VpnKeyOff,
                    contentDescription = null,
                    tint = tint,
                )
            }
            Spacer(Modifier.size(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium,
                    color = tint,
                )
                Text(
                    text = state.profileName.ifEmpty { stringResource(R.string.subs_none) },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                )
            }
            if (state.isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                val toggleLabel = stringResource(R.string.home_vpn_toggle)
                Switch(
                    checked = state.isConnected,
                    onCheckedChange = onToggle,
                    enabled = state.hasProfile || state.isConnected,
                    modifier = Modifier
                        .testTag("vpn_switch")
                        .semantics { contentDescription = toggleLabel },
                )
            }
        }
        HorizontalDivider(color = colors.border, modifier = Modifier.padding(vertical = 14.dp))
        RouteModePicker(
            mode = state.routeMode,
            // Usable while disconnected too: the pick applies on the next connect.
            enabled = !state.isBusy,
            remembered = state.wifiMode?.let {
                it.config.enabled && it.remembered != null && it.overrideMode == null && it.modeApplied
            } == true,
            onSelect = onSelectRouteMode,
        )
        state.wifiMode?.let { WifiHomeContext(it, onNetworks, onRememberWifi, onDismissWifi, onFixWifi) }
    }
}

@Composable
private fun NoProfileCard(onAdd: () -> Unit) {
    GlassCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.CloudOff,
                contentDescription = null,
                tint = MaterialTheme.meow.mutedText.copy(alpha = 0.6f),
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.subs_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.meow.mutedText,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onAdd) { Text(stringResource(R.string.subs_add)) }
        }
    }
}

@Composable
private fun RouteModePicker(mode: RouteMode, enabled: Boolean, remembered: Boolean, onSelect: (RouteMode) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Route,
                contentDescription = null,
                tint = MaterialTheme.meow.accent,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = stringResource(R.string.home_route_mode),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Spacer(Modifier.height(10.dp))
        ModeSegments(mode, enabled, remembered, onSelect)
    }
}
