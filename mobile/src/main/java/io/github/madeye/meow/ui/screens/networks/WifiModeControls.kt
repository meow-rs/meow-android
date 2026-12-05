package io.github.madeye.meow.ui.screens.networks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.madeye.meow.R
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.bg.WifiIdentity
import io.github.madeye.meow.preference.WifiModeState
import io.github.madeye.meow.ui.theme.meow

@Composable
internal fun modeName(mode: RouteMode): String = stringResource(
    when (mode) {
        RouteMode.Rule -> R.string.route_mode_rule
        RouteMode.Global -> R.string.route_mode_global
        RouteMode.Direct -> R.string.route_mode_direct
    },
)

@Composable
internal fun ModeSegments(
    mode: RouteMode,
    enabled: Boolean = true,
    remembered: Boolean = false,
    onSelect: (RouteMode) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        RouteMode.entries.forEachIndexed { index, entry ->
            SegmentedButton(
                selected = mode == entry,
                onClick = { if (mode != entry) onSelect(entry) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, RouteMode.entries.size),
                modifier = Modifier.fillMaxHeight().testTag("route_mode_${entry.wire}"),
                icon = {},
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (remembered && mode == entry) {
                        Icon(Icons.Filled.Wifi, null, Modifier.size(13.dp), tint = MaterialTheme.meow.accent)
                    }
                    Text(
                        modeName(entry), maxLines = 1,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = LocalTextStyle.current.fontSize),
                    )
                }
            }
        }
    }
}

@Composable
internal fun WifiHomeContext(
    state: WifiModeState,
    onNetworks: () -> Unit,
    onRemember: () -> Unit,
    onDismiss: () -> Unit,
    onFix: () -> Unit,
) {
    if (!state.config.enabled || !state.wifi) return
    val colors = MaterialTheme.meow
    val ssid = state.ssid
    val rule = state.remembered
    val override = state.overrideMode
    val suggestion = state.suggestion
    if (ssid != null && suggestion != null && rule == null) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("wifi_suggestion"),
            color = colors.panelRaised,
            shape = MaterialTheme.shapes.medium,
            onClick = onNetworks,
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.wifi_suggestion, modeName(suggestion.mode), ssid),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.wifi_suggestion_elsewhere, modeName(suggestion.previousDefault)),
                    style = MaterialTheme.typography.bodySmall, color = colors.mutedText)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.wifi_not_now)) }
                    Button(onClick = onRemember) { Text(stringResource(R.string.wifi_remember)) }
                }
            }
        }
        return
    }
    val title: String
    val emphasized: String?
    val subtitle: String?
    when {
        ssid == null -> {
            title = wifiUnavailable(state.access)
            emphasized = null
            subtitle = null
        }
        rule == null -> return
        override != null -> {
            emphasized = modeName(override)
            title = stringResource(R.string.wifi_for_now, emphasized, ssid)
            subtitle = stringResource(R.string.wifi_when_rejoin, modeName(rule.routeMode))
        }
        else -> {
            title = stringResource(R.string.wifi_remembered_here, ssid, modeName(rule.routeMode))
            emphasized = ssid
            subtitle = null
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .clickable(onClick = onNetworks).testTag("wifi_home_context"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = when {
                ssid == null -> Icons.Filled.WifiOff
                override != null -> Icons.Filled.Schedule
                else -> Icons.Filled.Wifi
            },
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = when {
                ssid == null -> colors.warning
                override != null -> colors.ginger
                else -> colors.accent
            },
        )
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(buildAnnotatedString {
                append(title)
                val start = emphasized?.let(title::indexOf) ?: -1
                if (start >= 0 && emphasized != null) addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, start + emphasized.length)
            }, style = MaterialTheme.typography.bodyMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.mutedText) }
        }
        when {
            override != null -> FilledTonalButton(onClick = onRemember) { Text(stringResource(R.string.wifi_remember)) }
            ssid == null && state.access != WifiIdentity.Access.Ready ->
                TextButton(onClick = onFix) { Text(stringResource(R.string.wifi_fix)) }
            else -> Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = colors.mutedText)
        }
    }
}

@Composable
internal fun wifiUnavailable(access: WifiIdentity.Access): String = stringResource(
    when (access) {
        WifiIdentity.Access.LocationOff -> R.string.wifi_location_off
        WifiIdentity.Access.ForegroundDenied -> R.string.wifi_location_denied
        WifiIdentity.Access.BackgroundMissing -> R.string.wifi_background_missing
        WifiIdentity.Access.Ready -> R.string.wifi_name_unavailable
    },
)
