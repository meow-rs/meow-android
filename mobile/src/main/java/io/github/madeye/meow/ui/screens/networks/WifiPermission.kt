package io.github.madeye.meow.ui.screens.networks

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.madeye.meow.R
import io.github.madeye.meow.bg.WifiIdentity
import io.github.madeye.meow.ui.theme.meow

internal enum class WifiPermissionStep { Foreground, Background, AppSettings, LocationSettings, Ready }

internal fun wifiPermissionStep(
    access: WifiIdentity.Access,
    api: Int,
    previouslyRequested: Boolean,
    canExplain: Boolean,
): WifiPermissionStep = when (access) {
    WifiIdentity.Access.LocationOff -> WifiPermissionStep.LocationSettings
    WifiIdentity.Access.ForegroundDenied, WifiIdentity.Access.BackgroundMissing -> when {
        access == WifiIdentity.Access.BackgroundMissing && api >= 30 -> WifiPermissionStep.AppSettings
        previouslyRequested && !canExplain -> WifiPermissionStep.AppSettings
        access == WifiIdentity.Access.BackgroundMissing -> WifiPermissionStep.Background
        else -> WifiPermissionStep.Foreground
    }
    WifiIdentity.Access.Ready -> WifiPermissionStep.Ready
}

internal data class WifiPermissionActions(val remember: (() -> Unit) -> Unit, val fix: () -> Unit)

@Composable
internal fun rememberWifiPermission(refresh: () -> Unit): WifiPermissionActions {
    val activity = LocalActivity.current
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("wifi_access", 0) }
    var disclosure by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    fun openSettings(action: String) {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) intent.data = "package:${context.packageName}".toUri()
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            refresh()
        }
    }

    fun requestBackground() {
        if (Build.VERSION.SDK_INT == 29) {
            preferences.edit().putBoolean(Manifest.permission.ACCESS_BACKGROUND_LOCATION, true).apply()
            background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else if (Build.VERSION.SDK_INT >= 30) {
            openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        }
    }

    val foreground = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        refresh()
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true &&
            WifiIdentity.access(context) == WifiIdentity.Access.BackgroundMissing) requestBackground()
    }

    fun proceed(ready: () -> Unit) {
        val access = WifiIdentity.access(context)
        val permission = if (access == WifiIdentity.Access.BackgroundMissing && Build.VERSION.SDK_INT >= 29)
            Manifest.permission.ACCESS_BACKGROUND_LOCATION else Manifest.permission.ACCESS_FINE_LOCATION
        val step = wifiPermissionStep(
            access, Build.VERSION.SDK_INT, preferences.getBoolean(permission, false),
            activity?.shouldShowRequestPermissionRationale(permission) == true,
        )
        when (step) {
            WifiPermissionStep.Foreground -> {
                preferences.edit().putBoolean(permission, true).apply()
                foreground.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            WifiPermissionStep.Background -> requestBackground()
            WifiPermissionStep.AppSettings -> openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            WifiPermissionStep.LocationSettings -> openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            WifiPermissionStep.Ready -> ready()
        }
    }

    fun disclose(ready: () -> Unit) {
        preferences.edit().putBoolean("disclosure_seen", true).apply()
        pending = ready
        disclosure = true
    }

    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose {}
    }

    if (disclosure) WifiPermissionSheet(
        onContinue = {
            val ready = pending
            pending = null
            disclosure = false
            proceed { ready?.invoke() }
        },
        onDismiss = {
            pending = null
            disclosure = false
        },
    )
    return WifiPermissionActions(
        remember = { ready ->
            if (preferences.getBoolean("disclosure_seen", false)) proceed(ready) else disclose(ready)
        },
        fix = {
            if (WifiIdentity.access(context) == WifiIdentity.Access.LocationOff ||
                preferences.getBoolean("disclosure_seen", false)) proceed(refresh)
            else disclose(refresh)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WifiPermissionSheet(onContinue: () -> Unit, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.meow.panel,
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                modifier = Modifier.size(56.dp),
                shape = MaterialTheme.shapes.large,
                color = scheme.primaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Wifi, contentDescription = null, tint = scheme.primary)
                }
            }
            Text(stringResource(R.string.wifi_permission_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.wifi_permission_body))
            for (line in listOf(R.string.wifi_no_coordinates, R.string.wifi_no_scanning, R.string.wifi_local_only)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.meow.accent)
                    Text(stringResource(line))
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = scheme.primaryContainer,
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PermissionStep("1", stringResource(R.string.wifi_permission_step_one))
                    if (Build.VERSION.SDK_INT >= 29) {
                        PermissionStep("2", stringResource(R.string.wifi_permission_step_two))
                    }
                }
            }
            Column {
                Button(onClick = onContinue, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.wifi_continue))
                }
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.wifi_not_now))
                }
            }
        }
    }
}

@Composable
private fun PermissionStep(number: String, title: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            modifier = Modifier.size(24.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = Color.White,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(number, style = MaterialTheme.typography.labelMedium)
            }
        }
        Text(title, style = MaterialTheme.typography.bodyMedium)
    }
}
