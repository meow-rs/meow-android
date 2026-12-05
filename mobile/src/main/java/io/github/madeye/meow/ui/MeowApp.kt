package io.github.madeye.meow.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.madeye.meow.AppGraph
import io.github.madeye.meow.BuildConfig
import androidx.compose.material3.SnackbarResult
import io.github.madeye.meow.R
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.ui.screens.networks.NetworksScreen
import io.github.madeye.meow.ui.screens.networks.modeName
import io.github.madeye.meow.ui.screens.networks.rememberWifiPermission
import io.github.madeye.meow.bg.BaseService
import io.github.madeye.meow.traffic.TrafficGroup
import io.github.madeye.meow.traffic.TrafficRow
import io.github.madeye.meow.ui.components.MeowScaffold
import io.github.madeye.meow.ui.nav.Dest
import io.github.madeye.meow.ui.nav.TABS
import io.github.madeye.meow.ui.screens.connections.ConnectionDetailScreen
import io.github.madeye.meow.ui.screens.connections.ConnectionDetailViewModel
import io.github.madeye.meow.ui.screens.connections.ConnectionsActions
import io.github.madeye.meow.ui.screens.connections.ConnectionsScreen
import io.github.madeye.meow.ui.screens.connections.ConnectionsViewModel
import io.github.madeye.meow.ui.screens.dns.DnsScreen
import io.github.madeye.meow.ui.screens.dns.DnsViewModel
import io.github.madeye.meow.ui.screens.home.ExitIpViewModel
import io.github.madeye.meow.ui.screens.home.HomeScreen
import io.github.madeye.meow.ui.screens.home.HomeViewModel
import io.github.madeye.meow.ui.screens.home.TOP_TRAFFIC_GROUPS
import io.github.madeye.meow.ui.screens.logbook.LogbookActions
import io.github.madeye.meow.ui.screens.logbook.LogbookScreen
import io.github.madeye.meow.ui.screens.logbook.LogbookViewModel
import io.github.madeye.meow.ui.screens.logs.LogsActions
import io.github.madeye.meow.ui.screens.logs.LogsScreen
import io.github.madeye.meow.ui.screens.logs.LogsViewModel
import io.github.madeye.meow.ui.screens.perapp.PerAppProxyScreen
import io.github.madeye.meow.ui.screens.perapp.PerAppProxyViewModel
import io.github.madeye.meow.ui.screens.proxies.ProxyDetailScreen
import io.github.madeye.meow.ui.screens.proxies.ProxyDetailViewModel
import io.github.madeye.meow.ui.screens.proxies.ProxyGroupsScreen
import io.github.madeye.meow.ui.screens.proxies.ProxyGroupsTipsDialog
import io.github.madeye.meow.ui.screens.proxies.ProxyGroupsViewModel
import io.github.madeye.meow.ui.screens.providers.ProxyServersScreen
import io.github.madeye.meow.ui.screens.providers.ProxyServersViewModel
import io.github.madeye.meow.ui.screens.providers.ProxyEditScreen
import io.github.madeye.meow.ui.screens.providers.ProxyEditViewModel
import io.github.madeye.meow.ui.screens.rules.RulesScreen
import io.github.madeye.meow.ui.screens.rules.RulesViewModel
import io.github.madeye.meow.ui.screens.settings.SettingsEvent
import io.github.madeye.meow.ui.screens.settings.SettingsScreen
import io.github.madeye.meow.ui.screens.settings.SettingsViewModel
import io.github.madeye.meow.ui.screens.settings.UpdateDialog
import io.github.madeye.meow.ui.screens.statistics.StatisticsScreen
import io.github.madeye.meow.ui.screens.statistics.StatisticsViewModel
import io.github.madeye.meow.ui.screens.subscribe.InstallConfigDialog
import io.github.madeye.meow.ui.screens.subscribe.InstallConfigLink
import io.github.madeye.meow.ui.screens.subscribe.ProfileUi
import io.github.madeye.meow.ui.screens.subscribe.SubscribeEvent
import io.github.madeye.meow.ui.screens.subscribe.SubscribeViewModel
import io.github.madeye.meow.ui.screens.subscribe.SubscriptionBusyOverlay
import io.github.madeye.meow.ui.screens.subscribe.SubscriptionDialog
import io.github.madeye.meow.ui.screens.subscribe.SubscriptionQrDialog
import io.github.madeye.meow.ui.screens.subscribe.SubscriptionScanActivity
import io.github.madeye.meow.ui.screens.subscribe.SubscriptionsScreen
import io.github.madeye.meow.ui.screens.subscribe.copyName
import io.github.madeye.meow.ui.screens.subscribe.messageRes
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficDetailsActions
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficDetailsScreen
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficFilter
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficPeriod
import io.github.madeye.meow.ui.screens.trafficdetails.trafficRowName
import io.github.madeye.meow.ui.screens.utility.UtilityScreen
import io.github.madeye.meow.ui.screens.yaml.YamlEditorActions
import io.github.madeye.meow.ui.screens.yaml.YamlEditorScreen
import io.github.madeye.meow.ui.screens.yaml.YamlEditorViewModel
import io.github.madeye.meow.ui.screens.yaml.rememberSoraEditorHandle
import io.github.madeye.meow.ui.theme.meow
import io.github.madeye.meow.ui.util.openPlayListing
import io.github.madeye.meow.ui.util.openUrl
import io.github.madeye.meow.ui.util.readText
import io.github.madeye.meow.ui.util.rememberClipboardText
import io.github.madeye.meow.ui.util.rememberNotificationPermissionRequest
import io.github.madeye.meow.ui.util.writeText
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Root of the Compose UI: four tabs plus the pushed detail screens.
 *
 * @param autoConnect set by the e2e harness via `--ez auto_connect true`.
 * @param installLink an install-config link the app was opened with, until the
 *   user has answered it; [onInstallLinkHandled] clears it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun MeowApp(
    autoConnect: Boolean = false,
    installLink: InstallConfigLink? = null,
    onInstallLinkHandled: () -> Unit = {},
) {
    val navController = rememberNavController()
    val snackbarHost = remember { SnackbarHostState() }
    ProfileReloadNotice(snackbarHost)

    Box(
        // Exposes every Modifier.testTag as a resource-id in uiautomator dumps,
        // so e2e can wait on a stable id instead of localized text.
        modifier = Modifier
            .fillMaxSize()
            .semantics { testTagsAsResourceId = true },
    ) {
        MeowNavHost(
            navController = navController,
            snackbarHost = snackbarHost,
            autoConnect = autoConnect,
            installLink = installLink,
            onInstallLinkHandled = onInstallLinkHandled,
        )
    }
}

/**
 * Says so when a profile change restarts the connected VPN, or when an update
 * fails the engine's check and the VPN keeps its current config. Profiles
 * change on several screens (and in the background), so this sits at the
 * root; the restart itself is `ConfigReloader`'s. Collected only while
 * started, and the flows do not replay, so nothing is announced late.
 */
@Composable
private fun ProfileReloadNotice(snackbarHost: SnackbarHostState) {
    val reconnecting = stringResource(R.string.home_reconnecting_profile)
    val rejected = stringResource(R.string.home_profile_rejected)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, reconnecting, rejected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val reloader = AppGraph.configReloader
            merge(
                reloader.reloads.map { reconnecting },
                // The engine's error goes to the log only; it runs too long
                // for a snackbar.
                reloader.rejected.map { rejected },
            ).collect { message ->
                // Both only matter while the VPN is up: the broadcast is a
                // no-op otherwise, and a rejected update kept nothing from it.
                if (AppGraph.vpn.state.value == BaseService.State.Connected) {
                    snackbarHost.showSnackbar(message)
                }
            }
        }
    }
}

@Composable
private fun MeowNavHost(
    navController: NavHostController,
    snackbarHost: SnackbarHostState,
    autoConnect: Boolean,
    installLink: InstallConfigLink?,
    onInstallLinkHandled: () -> Unit,
) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val onTab = TABS.any { tab ->
        backStackEntry?.destination?.hierarchy?.any { it.hasRoute(tab.dest::class) } == true
    }
    val scope = rememberCoroutineScope()

    NavHost(navController = navController, startDestination = Dest.Home) {
        composable<Dest.Home> {
            HomeRoute(
                snackbarHost = snackbarHost,
                autoConnect = autoConnect,
                onOpenSubscriptions = {
                    navController.navigate(Dest.Subscriptions) { launchSingleTop = true }
                },
                onProxyServers = { navController.navigate(Dest.ProxyServers) },
                onRules = { navController.navigate(Dest.Rules()) },
                onNetworks = { navController.navigate(Dest.Networks) },
                onOpenTraffic = { route -> navController.navigate(route) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        composable<Dest.ProxyGroups> {
            ProxyGroupsRoute(
                onOpenNode = { node, testUrl -> navController.navigate(Dest.ProxyDetail(node, testUrl)) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        composable<Dest.Utility> {
            UtilityRoute(
                onTraffic = { navController.navigate(Dest.Traffic()) },
                onConnections = { navController.navigate(Dest.Connections) },
                onLogs = { navController.navigate(Dest.Logs) },
                onDns = { navController.navigate(Dest.Dns) },
                onStatistics = { navController.navigate(Dest.Statistics) },
                onLogbook = { navController.navigate(Dest.Logbook) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }
        composable<Dest.Settings> {
            SettingsRoute(
                snackbarHost = snackbarHost,
                onPerAppProxy = { navController.navigate(Dest.PerAppProxy) },
                onNetworks = { navController.navigate(Dest.Networks) },
                bottomBar = { BottomBar(navController, onTab) },
            )
        }

        composable<Dest.Networks> { NetworksRoute(onBack = navController::popBackStack) }

        composable<Dest.Subscriptions> { entry ->
            // Home's entry is always on the stack under this page, so the
            // ViewModel lives there: an add or refresh still running when the
            // user goes back has to finish, not be cancelled with the page.
            val home = remember(entry) { navController.getBackStackEntry<Dest.Home>() }
            SubscriptionsRoute(
                viewModelOwner = home,
                snackbarHost = snackbarHost,
                installLink = installLink,
                onInstallLinkHandled = onInstallLinkHandled,
                onEditYaml = { navController.navigate(Dest.YamlEditor(it)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.ProxyServers> {
            ProxyServersRoute(
                onBack = navController::popBackStack,
                onEditProfile = { profileId, name -> navController.navigate(Dest.ProxyEdit(profileId, name)) },
            )
        }
        composable<Dest.ProxyEdit> { ProxyEditRoute(onBack = navController::popBackStack) }
        composable<Dest.PerAppProxy> {
            PerAppProxyRoute(snackbarHost = snackbarHost, onBack = navController::popBackStack)
        }
        composable<Dest.YamlEditor> { entry ->
            YamlEditorRoute(
                snackbarHost = snackbarHost,
                onOpenCopy = { copyId, notice ->
                    // The copy's editor takes the viewer's place, so Back
                    // from it returns to the Subscriptions page. The notice
                    // runs in this scope: the viewer's ends as it leaves and
                    // would dismiss the snackbar with it.
                    navController.navigate(Dest.YamlEditor(copyId)) {
                        popUpTo(entry.destination.id) { inclusive = true }
                    }
                    scope.launch { snackbarHost.showSnackbar(notice) }
                },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Traffic> { entry ->
            TrafficRoute(
                route = entry.toRoute<Dest.Traffic>(),
                onOpen = { route -> navController.navigate(route) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.TrafficDetails> { entry ->
            TrafficDetailsRoute(
                route = entry.toRoute<Dest.TrafficDetails>(),
                onOpen = { route -> navController.navigate(route) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Connections> {
            ConnectionsRoute(
                onOpen = { id -> navController.navigate(Dest.ConnectionDetail(id)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.ConnectionDetail> {
            ConnectionDetailRoute(
                onOpenRule = { index -> navController.navigate(Dest.Rules(focus = index)) },
                onBack = navController::popBackStack,
            )
        }
        composable<Dest.Rules> { RulesRoute(onBack = navController::popBackStack) }
        composable<Dest.Logs> { LogsRoute(onBack = navController::popBackStack) }
        composable<Dest.Dns> { DnsRoute(onBack = navController::popBackStack) }
        composable<Dest.Statistics> { StatisticsRoute(onBack = navController::popBackStack) }
        composable<Dest.Logbook> { LogbookRoute(onBack = navController::popBackStack) }
        composable<Dest.ProxyDetail> { ProxyDetailRoute(onBack = navController::popBackStack) }
    }

    // A link is answered on the Subscriptions page, where the new subscription
    // then shows up; the page is pushed over Home, as Home's button does. If
    // the page is already open it is left alone, even under the YAML editor
    // (only reachable from it): reopening the page would pop the editor and
    // drop unsaved edits, so the prompt waits until the user is back on it.
    LaunchedEffect(installLink) {
        if (installLink == null) return@LaunchedEffect
        val current = navController.currentDestination
        val onPage = current?.hasRoute(Dest.Subscriptions::class) == true ||
            current?.hasRoute(Dest.YamlEditor::class) == true
        if (!onPage) {
            navController.navigateToTab(Dest.Home)
            navController.navigate(Dest.Subscriptions) { launchSingleTop = true }
        }
    }
}

@Composable
private fun BottomBar(navController: NavHostController, visible: Boolean) {
    if (!visible) return
    val backStackEntry by navController.currentBackStackEntryAsState()
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        TABS.forEach { tab ->
            val selected = backStackEntry?.destination?.hierarchy
                ?.any { it.hasRoute(tab.dest::class) } == true
            NavigationBarItem(
                selected = selected,
                onClick = { navController.navigateToTab(tab.dest) },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { Text(stringResource(tab.label)) },
                modifier = Modifier.testTag(tab.testTag),
                // M3 defaults the selected pill to secondaryContainer, which is
                // the ginger brand accent here — selection has to read as the
                // blue accent, same as the iOS tab bar.
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = MaterialTheme.meow.mutedText,
                    unselectedTextColor = MaterialTheme.meow.mutedText,
                ),
            )
        }
    }
}

private fun NavHostController.navigateToTab(dest: Dest) {
    navigate(dest) {
        // Restores each tab's saved scroll/search state, the equivalent of
        // Flutter's IndexedStack.
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

// -----------------------------------------------------------------------------
// Routes
// -----------------------------------------------------------------------------

@Composable
private fun HomeRoute(
    snackbarHost: SnackbarHostState,
    autoConnect: Boolean,
    onOpenSubscriptions: () -> Unit,
    onProxyServers: () -> Unit,
    onRules: () -> Unit,
    onNetworks: () -> Unit,
    onOpenTraffic: (Dest) -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: HomeViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Today's ledger for the top traffic card, apps first. Home is shown
    // the most, and the engine writes about once a minute, so it reads half
    // as often as the Traffic page.
    val topTraffic = viewModel(key = "home_top_traffic") {
        AppGraph.trafficDetails(
            Dest.TrafficDetails(by = TOP_TRAFFIC_GROUPS.first().name),
            pollIntervalMs = TOP_TRAFFIC_POLL_MS,
        )
    }
    val topTrafficState by topTraffic.uiState.collectAsStateWithLifecycle()
    val exitIp: ExitIpViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val exitIpState by exitIp.uiState.collectAsStateWithLifecycle()
    val exitNatState by exitIp.natState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val askForNotifications = rememberNotificationPermissionRequest()
    val scope = rememberCoroutineScope()
    val startRefused = stringResource(R.string.home_start_refused)
    val wifi = state.wifiMode
    val actionFailed = stringResource(R.string.wifi_action_failed)
    var pendingOverride by remember { mutableStateOf<Pair<String, RouteMode>?>(null) }
    val permission = rememberWifiPermission {
        scope.launch { sendWifiCommand(WifiModeCommand(WifiModeCommand.Action.Refresh)) }
    }

    fun wifiAction(action: WifiModeCommand.Action) {
        val visit = wifi?.visit ?: return
        scope.launch {
            if (sendWifiCommand(WifiModeCommand(action, visit = visit)) == WifiModeCommand.Result.Failed) {
                snackbarHost.showSnackbar(actionFailed)
            }
        }
    }

    val temporaryMode = wifi?.overrideMode
    val wifiName = wifi?.ssid
    val undoMessage = if (temporaryMode != null && wifiName != null) {
        stringResource(R.string.wifi_until_leave, modeName(temporaryMode), wifiName)
    } else null
    val undo = stringResource(R.string.wifi_undo)
    LaunchedEffect(wifi?.visit, wifi?.undoId) {
        if (wifi != null && undoMessage != null && pendingOverride == (wifi.visit to temporaryMode)) {
            pendingOverride = null
            if (snackbarHost.showSnackbar(undoMessage, undo) == SnackbarResult.ActionPerformed) {
                sendWifiCommand(WifiModeCommand(WifiModeCommand.Action.Undo, visit = wifi.visit, undoId = wifi.undoId))
            }
        } else if (pendingOverride?.first != wifi?.visit) {
            pendingOverride = null
        }
    }

    fun startVpn() {
        if (!startVpnService(context)) {
            scope.launch { snackbarHost.showSnackbar(startRefused) }
            return
        }
        // After the start, never before: the VPN must not wait on this answer.
        askForNotifications()
    }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) startVpn()
    }

    fun connect() {
        viewModel.onConnectRequested()
        val intent = android.net.VpnService.prepare(context)
        if (intent == null) startVpn() else vpnPermission.launch(intent)
    }

    // The :vpn process can be killed while backgrounded, leaving stale state.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResume() }

    // Preserves the harness contract: launch with auto_connect and the VPN
    // starts once the service reports it has settled.
    var autoConnectHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoConnect, state.state) {
        if (autoConnect && !autoConnectHandled && state.state == BaseService.State.Stopped) {
            autoConnectHandled = true
            connect()
        }
    }

    MeowScaffold(
        title = stringResource(R.string.app_name),
        bottomBar = bottomBar,
        snackbarHost = { SnackbarHost(snackbarHost) },
        actions = {
            IconButton(
                onClick = onOpenSubscriptions,
                modifier = Modifier.testTag("home_subscriptions"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ViewList,
                    contentDescription = stringResource(R.string.subs_title),
                )
            }
        },
    ) { padding ->
        HomeScreen(
            state = state,
            contentPadding = padding,
            onToggle = { checked ->
                if (checked) connect() else viewModel.onDisconnect(context)
            },
            onSelectRouteMode = { mode ->
                if (wifi != null && wifi.config.enabled && wifi.remembered != null) {
                    pendingOverride = wifi.visit to mode
                }
                scope.launch {
                    when (viewModel.selectRouteMode(mode, wifi?.visit)) {
                        WifiModeCommand.Result.Failed -> snackbarHost.showSnackbar(actionFailed)
                        else -> Unit
                    }
                }
            },
            onNetworks = onNetworks,
            onRememberWifi = {
                permission.remember {
                    wifiAction(
                        if (wifi?.suggestion != null) WifiModeCommand.Action.RememberSuggestion
                        else WifiModeCommand.Action.Remember,
                    )
                }
            },
            onDismissWifi = { wifiAction(WifiModeCommand.Action.Dismiss) },
            onFixWifi = permission.fix,
            exitIp = exitIpState,
            exitNat = exitNatState,
            onRefreshExitIp = exitIp::refresh,
            onOpenSubscriptions = onOpenSubscriptions,
            onProxyServers = onProxyServers,
            onRules = onRules,
            topTraffic = topTrafficState,
            appIcon = AppGraph.installedApps::icon,
            onTopTrafficGroup = topTraffic::onGroupChange,
            onOpenTraffic = { group -> onOpenTraffic(Dest.Traffic(by = group.name)) },
            onOpenTrafficRow = { group, row ->
                narrowed(topTraffic.filter, topTrafficState.period, group, row)?.let(onOpenTraffic)
            },
        )
    }
}

/** How often Home's top traffic card reads the ledger again while shown. */
private const val TOP_TRAFFIC_POLL_MS = 30_000L

/** False when the system refused the start; the switch stays off by itself. */
private fun startVpnService(context: android.content.Context): Boolean =
    // startForegroundService under the hood: the service answers its watchdog
    // with startForeground() on every onStartCommand path.
    try {
        io.github.madeye.meow.bg.VpnService.start(context)
    } catch (e: IllegalStateException) {
        // Switch state follows the service's own stateChanged callback.
        Timber.w(e, "startVpnService refused")
        false
    }

/**
 * The Subscriptions page, with everything its rows need around it: the file
 * and QR launchers, the export flow, the dialogs. Install-config links are
 * answered here too; [MeowNavHost] brings them to this page.
 */
@Composable
private fun SubscriptionsRoute(
    viewModelOwner: ViewModelStoreOwner,
    snackbarHost: SnackbarHostState,
    installLink: InstallConfigLink?,
    onInstallLinkHandled: () -> Unit,
    onEditYaml: (Long) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel: SubscribeViewModel =
        viewModel(viewModelStoreOwner = viewModelOwner, factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = rememberClipboardText()

    var dialogFor by remember { mutableStateOf<ProfileUi?>(null) }
    var dialogOpen by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<ProfileUi?>(null) }
    var qrFor by remember { mutableStateOf<ProfileUi?>(null) }
    // The raw text, so it survives recreation; parsed again below.
    var scanned by rememberSaveable { mutableStateOf<String?>(null) }
    val scannedLink = remember(scanned) {
        scanned?.let(InstallConfigLink::parseScanned) as? InstallConfigLink.Valid
    }

    // Hoisted out of the callbacks: resolving resources through LocalContext
    // inside a lambda skips Compose's configuration tracking.
    val clipboardEmpty = stringResource(R.string.subs_clipboard_empty)
    val exportSaved = stringResource(R.string.subs_export_saved)
    val exportFailedFmt = stringResource(R.string.subs_export_failed)
    val importedFmt = stringResource(R.string.subs_imported)
    val importFailedFmt = stringResource(R.string.subs_import_failed)
    val updatedFmt = stringResource(R.string.subs_updated)
    val duplicatedFmt = stringResource(R.string.subs_duplicated)
    val refreshFailedFmt = stringResource(R.string.subs_refresh_failed)
    // Plurals need the count, so they are resolved when an event lands.
    val resources = LocalResources.current
    val linkRejected = (installLink as? InstallConfigLink.Invalid)
        ?.let { stringResource(it.reason.messageRes()) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = context.readText(uri)
            if (content != null) {
                viewModel.import(uri.lastPathSegment?.substringAfterLast('/') ?: "config", content)
            }
        }
    }

    // The scanner only returns codes parseScanned accepts.
    val scanLauncher = rememberLauncherForActivityResult(
        SubscriptionScanActivity.Contract(),
    ) { text -> if (text != null) scanned = text }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-yaml"),
    ) { uri ->
        val profile = pendingExport ?: return@rememberLauncherForActivityResult
        pendingExport = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val yaml = viewModel.yamlOf(profile.id)
            if (context.writeText(uri, yaml)) {
                viewModel.onExported()
                snackbarHost.showSnackbar(exportSaved)
            } else {
                snackbarHost.showSnackbar(String.format(exportFailedFmt, profile.name))
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is SubscribeEvent.Imported -> String.format(importedFmt, event.name)
                is SubscribeEvent.Updated -> String.format(updatedFmt, event.name)
                is SubscribeEvent.Duplicated -> String.format(duplicatedFmt, event.name)
                is SubscribeEvent.ImportFailed -> String.format(importFailedFmt, event.reason)
                is SubscribeEvent.RefreshFailed -> String.format(refreshFailedFmt, event.reason)
                is SubscribeEvent.Failure -> event.reason
                is SubscribeEvent.RuleSetsUpdated ->
                    resources.getQuantityString(R.plurals.subs_rule_sets_updated, event.count, event.count)
                is SubscribeEvent.RuleSetsUpdateFailed ->
                    resources.getQuantityString(R.plurals.subs_rule_sets_update_failed, event.count, event.count)
            }
            snackbarHost.showSnackbar(message)
        }
    }

    // A rejected link has nothing to confirm: say why and drop it. The snackbar
    // runs in [scope] because clearing the link restarts this effect, which
    // would cancel it mid-display.
    LaunchedEffect(linkRejected) {
        if (linkRejected == null) return@LaunchedEffect
        onInstallLinkHandled()
        scope.launch { snackbarHost.showSnackbar(linkRejected) }
    }

    MeowScaffold(
        title = stringResource(R.string.subs_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            SubscriptionsScreen(
                state = state,
                contentPadding = padding,
                onSelect = viewModel::select,
                onEdit = { dialogFor = it; dialogOpen = true },
                onEditYaml = onEditYaml,
                onDuplicate = viewModel::duplicate,
                onRefresh = viewModel::refresh,
                onUpdateRuleSets = viewModel::updateRuleSets,
                onExport = { profile ->
                    pendingExport = profile
                    exportLauncher.launch("${profile.name}.yaml")
                },
                onShareQr = { qrFor = it },
                onDelete = viewModel::delete,
                onAddFromUrl = { dialogFor = null; dialogOpen = true },
                onScanQr = { scanLauncher.launch(Unit) },
                onImportFromFile = { importLauncher.launch(arrayOf("*/*")) },
            )
            if (state.busy) SubscriptionBusyOverlay()
        }
    }

    if (dialogOpen) {
        val editing = dialogFor
        SubscriptionDialog(
            initial = editing,
            onDismiss = { dialogOpen = false },
            onConfirm = { name, url, autoUpdate, intervalHours ->
                dialogOpen = false
                if (editing == null) {
                    viewModel.add(name, url, autoUpdate, intervalHours)
                } else {
                    viewModel.update(editing.id, name, url, autoUpdate, intervalHours)
                }
            },
            clipboardText = clipboard,
            onClipboardEmpty = { scope.launch { snackbarHost.showSnackbar(clipboardEmpty) } },
        )
    }
    if (installLink is InstallConfigLink.Valid) {
        // Same path as "Add from URL", so the busy overlay and failure
        // snackbar behave identically.
        InstallConfigDialog(
            link = installLink,
            onDismiss = onInstallLinkHandled,
            onConfirm = {
                onInstallLinkHandled()
                viewModel.add(installLink.name, installLink.url)
            },
        )
    }
    scannedLink?.let { link ->
        InstallConfigDialog(
            link = link,
            title = stringResource(R.string.subs_scan_confirm_title),
            onDismiss = { scanned = null },
            onConfirm = {
                scanned = null
                viewModel.add(link.name, link.url)
            },
        )
    }
    qrFor?.let { profile ->
        SubscriptionQrDialog(profile = profile, onDismiss = { qrFor = null })
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ProxyGroupsRoute(
    onOpenNode: (node: String, testUrl: String?) -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: ProxyGroupsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // On every visit too, not only app resume: see ProxyGroupsViewModel.onResume.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResume() }
    var showTips by rememberSaveable { mutableStateOf(false) }

    MeowScaffold(
        title = stringResource(R.string.proxy_groups_title),
        bottomBar = bottomBar,
        actions = {
            IconButton(onClick = { showTips = true }, modifier = Modifier.testTag("proxy_groups_tips")) {
                Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.proxy_groups_tips))
            }
        },
    ) { padding ->
        ProxyGroupsScreen(
            state = state,
            contentPadding = padding,
            onToggleExpanded = viewModel::onToggleExpanded,
            onSelectNode = viewModel::onSelectNode,
            onTestGroup = viewModel::onTestGroup,
            onOpenNode = onOpenNode,
        )
    }
    if (showTips) ProxyGroupsTipsDialog(onDismiss = { showTips = false })
}

@Composable
private fun ProxyDetailRoute(onBack: () -> Unit) {
    val viewModel: ProxyDetailViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(title = state.name, navigationIcon = { BackButton(onBack) }) { padding ->
        ProxyDetailScreen(state = state, contentPadding = padding, onTest = viewModel::test)
    }
}

@Composable
private fun UtilityRoute(
    onTraffic: () -> Unit,
    onConnections: () -> Unit,
    onLogs: () -> Unit,
    onDns: () -> Unit,
    onStatistics: () -> Unit,
    onLogbook: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val vpnState by AppGraph.vpn.state.collectAsStateWithLifecycle()

    MeowScaffold(title = stringResource(R.string.utility_title), bottomBar = bottomBar) { padding ->
        UtilityScreen(
            engineOnline = vpnState == BaseService.State.Connected,
            contentPadding = padding,
            onConnections = onConnections,
            onDns = onDns,
            onTraffic = onTraffic,
            onStatistics = onStatistics,
            onLogs = onLogs,
            onLogbook = onLogbook,
        )
    }
}

/**
 * Data usage, then the traffic ledger. The ledger is cleared from here
 * only: it is one store, and a narrowed page offering it would read as
 * clearing just that row.
 */
@Composable
private fun TrafficRoute(route: Dest.Traffic, onOpen: (Dest.TrafficDetails) -> Unit, onBack: () -> Unit) {
    val viewModel: io.github.madeye.meow.ui.screens.traffic.TrafficViewModel =
        viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val details = viewModel { AppGraph.trafficDetails(Dest.TrafficDetails(by = route.by ?: TrafficGroup.Host.name)) }
    val detailsState by details.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.traffic_title),
        navigationIcon = { BackButton(onBack) },
        actions = { TrafficDetailsActions(onClear = details::clear) },
    ) { padding ->
        io.github.madeye.meow.ui.screens.traffic.TrafficScreen(
            state = state,
            details = detailsState,
            appIcon = AppGraph.installedApps::icon,
            contentPadding = padding,
            onPeriodChange = details::onPeriodChange,
            onGroupChange = details::onGroupChange,
            onOpen = { group, row -> narrowed(details.filter, detailsState.period, group, row)?.let(onOpen) },
        )
    }
}

/** The traffic ledger narrowed to the rows picked on the pages before, named after the last. */
@Composable
private fun TrafficDetailsRoute(
    route: Dest.TrafficDetails,
    onOpen: (Dest.TrafficDetails) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel = viewModel { AppGraph.trafficDetails(route) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val filter = viewModel.filter
    val opened = TrafficGroup.entries.firstOrNull { it.name == route.opened }
    val title = opened
        ?.let { group -> filter.valueOf(group)?.let { name -> trafficRowName(group, name, state.appLabels) } }
        ?: stringResource(R.string.traffic_details_title)

    MeowScaffold(title = title, navigationIcon = { BackButton(onBack) }) { padding ->
        TrafficDetailsScreen(
            state = state,
            appIcon = AppGraph.installedApps::icon,
            contentPadding = padding,
            onPeriodChange = viewModel::onPeriodChange,
            onGroupChange = viewModel::onGroupChange,
            onOpen = { group, row -> narrowed(filter, state.period, group, row)?.let(onOpen) },
            filter = filter,
            opened = opened,
        )
    }
}

/**
 * The page a ledger [row] of [group] opens: [filter] narrowed to it, in
 * the same [period], grouped by the first grouping left; null when none
 * is left.
 */
private fun narrowed(
    filter: TrafficFilter,
    period: TrafficPeriod,
    group: TrafficGroup,
    row: TrafficRow,
): Dest.TrafficDetails? {
    val narrowed = filter.with(group, row.name)
    val next = narrowed.groups.firstOrNull() ?: return null
    return Dest.TrafficDetails(
        period = period.name,
        by = next.name,
        host = narrowed.host,
        app = narrowed.app,
        policy = narrowed.policy,
        network = narrowed.network,
        opened = group.name,
    )
}

private suspend fun sendWifiCommand(command: WifiModeCommand): WifiModeCommand.Result =
    withContext(Dispatchers.IO) { AppGraph.vpn.wifiModeCommand(command) }

@Composable
private fun NetworksRoute(onBack: () -> Unit) {
    val state by AppGraph.vpn.wifiModes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHost = remember { SnackbarHostState() }
    val actionFailed = stringResource(R.string.wifi_action_failed)
    val permission = rememberWifiPermission {
        scope.launch { sendWifiCommand(WifiModeCommand(WifiModeCommand.Action.Refresh)) }
    }
    MeowScaffold(title = stringResource(R.string.wifi_networks), navigationIcon = { BackButton(onBack) }) { padding ->
        state?.let { snapshot ->
            NetworksScreen(
                state = snapshot,
                padding = padding,
                onRemember = {
                    permission.remember {
                        if (snapshot.ssid != null) {
                            scope.launch {
                                val result = sendWifiCommand(
                                    WifiModeCommand(WifiModeCommand.Action.Remember, visit = snapshot.visit),
                                )
                                if (result == WifiModeCommand.Result.Failed) snackbarHost.showSnackbar(actionFailed)
                            }
                        }
                    }
                },
                onCommand = ::sendWifiCommand,
            )
        }
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun SettingsRoute(
    snackbarHost: SnackbarHostState,
    onPerAppProxy: () -> Unit,
    onNetworks: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val viewModel: SettingsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val upToDateFmt = stringResource(R.string.settings_update_latest)
    val checkFailedFmt = stringResource(R.string.settings_update_failed)
    val dnsFailedFmt = stringResource(R.string.settings_builtin_dns_failed)
    val noApp = stringResource(R.string.settings_update_no_app)

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is SettingsEvent.UpToDate -> String.format(upToDateFmt, event.version)
                is SettingsEvent.UpdateCheckFailed -> String.format(checkFailedFmt, event.reason)
                is SettingsEvent.BuiltinDnsFailed -> String.format(dnsFailedFmt, event.reason)
            }
            snackbarHost.showSnackbar(message)
        }
    }

    MeowScaffold(title = stringResource(R.string.settings_title), bottomBar = bottomBar) { padding ->
        SettingsScreen(
            state = state,
            contentPadding = padding,
            onPerAppProxy = onPerAppProxy,
            onNetworks = onNetworks,
            onShowExitIpChange = viewModel::onShowExitIpChange,
            onBuiltinDnsChange = viewModel::onBuiltinDnsChange,
            onStartOnBootChange = viewModel::onStartOnBootChange,
            onThemeModeChange = viewModel::onThemeModeChange,
            onPrivacyPolicy = {
                if (!context.openUrl("https://meow-rs.github.io/meow-android/privacy-policy.html")) {
                    scope.launch { snackbarHost.showSnackbar(noApp) }
                }
            },
            onCheckForUpdates = {
                // Play policy lets a Play build update only through Play, so
                // it just opens the listing. The flag is a constant, so R8
                // drops the GitHub path from that build altogether.
                if (BuildConfig.PLAY_STORE) {
                    if (!context.openPlayListing()) scope.launch { snackbarHost.showSnackbar(noApp) }
                } else {
                    viewModel.checkForUpdates()
                }
            },
        )
    }
    // Never set in the Play build, but behind the flag too, so R8 drops the
    // dialog and its APK download link from that build as well.
    val release = state.update
    if (!BuildConfig.PLAY_STORE && release != null) {
        UpdateDialog(
            release = release,
            onDismiss = viewModel::onUpdateDialogClosed,
            onOpen = { url ->
                viewModel.onUpdateDialogClosed()
                if (!context.openUrl(url)) scope.launch { snackbarHost.showSnackbar(noApp) }
            },
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun PerAppProxyRoute(snackbarHost: SnackbarHostState, onBack: () -> Unit) {
    val viewModel: PerAppProxyViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var menuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clipboardText = rememberClipboardText()

    val saveFailed = stringResource(R.string.perapp_save_failed)
    val importedFmt = stringResource(R.string.perapp_imported)
    val importInvalid = stringResource(R.string.perapp_import_invalid)
    LaunchedEffect(viewModel, saveFailed, importedFmt, importInvalid) {
        viewModel.events.collect { event ->
            val message = when (event) {
                is PerAppProxyViewModel.PerAppEvent.SaveFailed -> saveFailed
                is PerAppProxyViewModel.PerAppEvent.Imported ->
                    String.format(importedFmt, event.applied, event.skipped)
                is PerAppProxyViewModel.PerAppEvent.ImportInvalid -> importInvalid
            }
            snackbarHost.showSnackbar(message)
        }
    }

    MeowScaffold(
        title = stringResource(R.string.perapp_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            Box {
                // Gated like the ✓ button: during the initial load Export
                // would emit the default empty config and Import would race
                // the init-time load.
                IconButton(onClick = { menuOpen = true }, enabled = !state.loading) {
                    Icon(
                        Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.common_more_options),
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    // The action acts on the filtered list, so during a search
                    // it means "all of these". One item serves both directions
                    // — partial selection counts as "not all" so tapping
                    // completes the set. Select skips system apps (its job is
                    // "all third-party apps"), so the predicate and the gate
                    // track the selectable subset; deselect still clears
                    // visible system picks.
                    val visible = state.visibleApps
                    val selectable = visible.filter { !it.isSystem }
                    val allSelectableSelected = selectable.isNotEmpty() &&
                        selectable.all { it.packageName in state.selected }
                    // Edge case: a filter showing only manually-selected
                    // system apps — nothing selectable, but deselect still
                    // has real work to do.
                    val deselectOnlySystem = selectable.isEmpty() &&
                        visible.isNotEmpty() &&
                        visible.all { it.packageName in state.selected }
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (allSelectableSelected || deselectOnlySystem) {
                                        R.string.perapp_deselect_all
                                    } else {
                                        R.string.perapp_select_all
                                    },
                                ),
                            )
                        },
                        // No-op without a gate during loading / empty search /
                        // a filter that shows only unselected system apps.
                        enabled = selectable.isNotEmpty() || deselectOnlySystem,
                        onClick = {
                            menuOpen = false
                            if (allSelectableSelected || deselectOnlySystem) {
                                viewModel.onDeselectAllVisible(visible)
                            } else {
                                viewModel.onSelectAllVisible(visible)
                            }
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (state.showSystemApps) {
                                        R.string.perapp_hide_system
                                    } else {
                                        R.string.perapp_show_system
                                    },
                                ),
                            )
                        },
                        // Toggle stays open so the flipped label is visible.
                        onClick = viewModel::onToggleSystemApps,
                    )
                    // The store wire format verbatim; the share sheet hands
                    // out copy-to-clipboard and save for free.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.perapp_export)) },
                        onClick = {
                            menuOpen = false
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, viewModel.exportText())
                            }
                            context.startActivity(Intent.createChooser(send, null))
                        },
                    )
                    // Stages into the working selection only — the ✓ button
                    // stays the commit point.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.perapp_import)) },
                        onClick = {
                            menuOpen = false
                            viewModel.importText(clipboardText())
                        },
                    )
                }
            }
            IconButton(
                onClick = { viewModel.save(onBack) },
                enabled = !state.loading,
            ) {
                Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.common_save))
            }
        },
    ) { padding ->
        PerAppProxyScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onModeChange = viewModel::onModeChange,
            onToggleApp = viewModel::onToggleApp,
            iconLoader = viewModel::icon,
        )
    }
    SnackbarHost(snackbarHost)
}

/**
 * The YAML editor, or a viewer for a subscription's read-only config. From
 * the viewer, "Create a copy" hands the copy's id and a snackbar message to
 * [onOpenCopy], which opens the copy for editing in its place.
 */
@Composable
private fun YamlEditorRoute(
    snackbarHost: SnackbarHostState,
    onOpenCopy: (copyId: Long, notice: String) -> Unit,
    onBack: () -> Unit,
) {
    val viewModel: YamlEditorViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val initialText by viewModel.initialText.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val dirty by viewModel.dirty.collectAsStateWithLifecycle()
    val canRevert by viewModel.canRevert.collectAsStateWithLifecycle()
    val readOnly by viewModel.readOnly.collectAsStateWithLifecycle()
    val name by viewModel.profileName.collectAsStateWithLifecycle()
    val handle = rememberSoraEditorHandle()
    val scope = rememberCoroutineScope()
    val revertedMessage = stringResource(R.string.yaml_reverted)
    val savedMessage = stringResource(R.string.yaml_saved)
    val nameOfCopy = copyName(stringResource(R.string.subs_copy_name, name))
    val duplicatedFmt = stringResource(R.string.subs_duplicated)
    var confirmRevert by remember { mutableStateOf(false) }

    MeowScaffold(
        title = name,
        navigationIcon = { BackButton(onBack) },
        actions = {
            YamlEditorActions(
                dirty = dirty,
                valid = error == null,
                canRevert = canRevert,
                readOnly = readOnly,
                onRevert = { confirmRevert = true },
                onSave = {
                    viewModel.save(handle.text()) {
                        scope.launch { snackbarHost.showSnackbar(savedMessage) }
                    }
                },
            )
        },
    ) { padding ->
        YamlEditorScreen(
            initialText = initialText,
            error = error,
            dirty = dirty,
            canRevert = canRevert,
            readOnly = readOnly,
            contentPadding = padding,
            onEdit = viewModel::onEdit,
            onRequestSave = { viewModel.save(it) {} },
            onRequestRevert = {
                viewModel.revert { reverted ->
                    handle.setText(reverted)
                    scope.launch { snackbarHost.showSnackbar(revertedMessage) }
                }
            },
            onDuplicate = {
                viewModel.duplicate(nameOfCopy) { copyId ->
                    onOpenCopy(copyId, String.format(duplicatedFmt, nameOfCopy))
                }
            },
            confirmRevert = confirmRevert,
            onDismissRevert = { confirmRevert = false },
            onNavigateBack = onBack,
            handle = handle,
        )
    }
    SnackbarHost(snackbarHost)
}

@Composable
private fun ConnectionsRoute(onOpen: (id: String) -> Unit, onBack: () -> Unit) {
    val viewModel: ConnectionsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.connections_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            ConnectionsActions(
                hasActive = state.hasActive,
                hasClosed = state.hasClosed,
                onCloseAll = viewModel::closeAll,
                onClearClosed = viewModel::clearClosed,
            )
        },
    ) { padding ->
        ConnectionsScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onOpen = onOpen,
        )
    }
}

@Composable
private fun ConnectionDetailRoute(onOpenRule: (index: Int) -> Unit, onBack: () -> Unit) {
    val viewModel: ConnectionDetailViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.connection_detail_title),
        navigationIcon = { BackButton(onBack) },
        actions = {
            // Closing a connection lives here, not on its row in the list.
            if (state.active) {
                var menuOpen by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("connection_detail_menu")) {
                        Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.common_more_options))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.connection_detail_close),
                                    color = MaterialTheme.meow.danger,
                                )
                            },
                            onClick = {
                                menuOpen = false
                                viewModel.close()
                            },
                            modifier = Modifier.testTag("connection_detail_close"),
                        )
                    }
                }
            }
        },
    ) { padding ->
        ConnectionDetailScreen(state = state, contentPadding = padding, onOpenRule = onOpenRule)
    }
}

@Composable
private fun RulesRoute(onBack: () -> Unit) {
    val viewModel: RulesViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = if (state.rules.isEmpty()) {
            stringResource(R.string.rules_title)
        } else {
            pluralStringResource(R.plurals.rules_count, state.rules.size, state.rules.size)
        },
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        RulesScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onRetry = viewModel::load,
        )
    }
}

@Composable
private fun ProxyServersRoute(onBack: () -> Unit, onEditProfile: (Long, String) -> Unit) {
    val viewModel: ProxyServersViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.proxy_servers_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        ProxyServersScreen(
            state = state,
            contentPadding = padding,
            onRetry = viewModel::load,
            onQueryChange = viewModel::setQuery,
            onHealthCheck = viewModel::healthCheck,
            onTestNode = viewModel::testNode,
            onEditProfile = onEditProfile,
        )
    }
}

@Composable
private fun ProxyEditRoute(onBack: () -> Unit) {
    val viewModel: ProxyEditViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var confirmDiscard by remember { mutableStateOf(false) }

    fun requestBack() {
        if (state.dirty) confirmDiscard = true else onBack()
    }

    BackHandler(enabled = state.dirty) { confirmDiscard = true }

    MeowScaffold(
        title = state.name,
        navigationIcon = { BackButton(::requestBack) },
        actions = {
            IconButton(
                onClick = { viewModel.save(onBack) },
                enabled = state.dirty && !state.saving,
                modifier = Modifier.testTag("proxy_edit_save"),
            ) {
                Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.common_save))
            }
        },
    ) { padding ->
        ProxyEditScreen(
            state = state,
            contentPadding = padding,
            onChange = viewModel::update,
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.proxy_edit_discard_changes)) },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; onBack() }) {
                    Text(stringResource(R.string.common_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun LogsRoute(onBack: () -> Unit) {
    val viewModel: LogsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    var autoScroll by rememberSaveable { mutableStateOf(true) }

    MeowScaffold(
        title = stringResource(R.string.logs_title),
        navigationIcon = { BackButton(onBack) },
        actions = { LogsActions(autoScroll) { autoScroll = !autoScroll } },
    ) { padding ->
        LogsScreen(logs = logs, autoScroll = autoScroll, contentPadding = padding)
    }
}

@Composable
private fun DnsRoute(onBack: () -> Unit) {
    val viewModel: DnsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = if (state.results.isEmpty()) {
            stringResource(R.string.dns_title)
        } else {
            stringResource(R.string.dns_title_count, state.results.size)
        },
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        DnsScreen(state = state, contentPadding = padding, onQueryChange = viewModel::onQueryChange)
    }
}

@Composable
private fun LogbookRoute(onBack: () -> Unit) {
    val viewModel: LogbookViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.logbook_title),
        navigationIcon = { BackButton(onBack) },
        actions = { LogbookActions(kind = state.kind, onKindChange = viewModel::onKindChange) },
    ) { padding ->
        LogbookScreen(
            state = state,
            contentPadding = padding,
            onQueryChange = viewModel::onQueryChange,
            onLoadMore = viewModel::loadMore,
        )
    }
}

@Composable
private fun StatisticsRoute(onBack: () -> Unit) {
    val viewModel: StatisticsViewModel = viewModel(factory = AppGraph.viewModelFactory)
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    MeowScaffold(
        title = stringResource(R.string.statistics_title),
        navigationIcon = { BackButton(onBack) },
    ) { padding ->
        StatisticsScreen(state = state, contentPadding = padding)
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(
            Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.common_back),
        )
    }
}
