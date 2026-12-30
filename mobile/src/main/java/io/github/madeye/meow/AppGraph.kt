package io.github.madeye.meow

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.toRoute
import io.github.madeye.meow.analytics.Analytics
import io.github.madeye.meow.api.MeowApi
import io.github.madeye.meow.bg.MeowInstance
import io.github.madeye.meow.boot.StartOnBoot
import io.github.madeye.meow.boot.StartOnBootPreference
import io.github.madeye.meow.net.ExitIpLookup
import io.github.madeye.meow.logbook.LogbookReader
import io.github.madeye.meow.net.IpGeoLookup
import io.github.madeye.meow.net.ProxyProber
import io.github.madeye.meow.preference.ApiSecretStore
import io.github.madeye.meow.preference.BuiltinDnsPreference
import io.github.madeye.meow.preference.CaptivePortalPreference
import io.github.madeye.meow.preference.ExitIpPreference
import io.github.madeye.meow.preference.Ipv6Preference
import io.github.madeye.meow.preference.RouteModeStore
import io.github.madeye.meow.preference.ThemeModePreference
import io.github.madeye.meow.preference.UpdateChannelPreference
import io.github.madeye.meow.repo.ConfigValidator
import io.github.madeye.meow.repo.InstalledAppsRepository
import io.github.madeye.meow.repo.PerAppRepository
import io.github.madeye.meow.repo.ProfileRepository
import io.github.madeye.meow.repo.TrafficHistoryRepository
import io.github.madeye.meow.traffic.TrafficGroup
import io.github.madeye.meow.traffic.TrafficLedgerReader
import io.github.madeye.meow.ui.screens.captiveportal.CaptivePortalViewModel
import io.github.madeye.meow.ui.screens.connections.AppLabels
import io.github.madeye.meow.ui.screens.connections.ConnectionDetailViewModel
import io.github.madeye.meow.ui.screens.connections.ConnectionsViewModel
import io.github.madeye.meow.ui.screens.connections.RecentConnectionsStore
import io.github.madeye.meow.ui.screens.connections.connectionsPolling
import io.github.madeye.meow.ui.screens.dns.DnsViewModel
import io.github.madeye.meow.ui.screens.home.ExitIpViewModel
import io.github.madeye.meow.ui.screens.home.HomeViewModel
import io.github.madeye.meow.ui.screens.home.RouteChanges
import io.github.madeye.meow.ui.screens.home.defaultNetworkIsVpn
import io.github.madeye.meow.ui.screens.logbook.LogbookKinds
import io.github.madeye.meow.ui.screens.logbook.LogbookViewModel
import io.github.madeye.meow.ui.screens.logs.LogsViewModel
import io.github.madeye.meow.ui.screens.perapp.PerAppProxyViewModel
import io.github.madeye.meow.ui.nav.Dest
import io.github.madeye.meow.ui.screens.proxies.ProxyDetailViewModel
import io.github.madeye.meow.ui.screens.proxies.ProxyGroupsViewModel
import io.github.madeye.meow.ui.screens.providers.ProxyServersViewModel
import io.github.madeye.meow.ui.screens.providers.ProxyEditViewModel
import io.github.madeye.meow.ui.screens.rules.RulesViewModel
import io.github.madeye.meow.ui.screens.settings.SettingsViewModel
import io.github.madeye.meow.ui.screens.statistics.StatisticsViewModel
import io.github.madeye.meow.ui.screens.subscribe.RuleSetUpdater
import io.github.madeye.meow.ui.screens.subscribe.SubscribeViewModel
import io.github.madeye.meow.ui.screens.traffic.TrafficViewModel
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficDetailsViewModel
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficFilter
import io.github.madeye.meow.ui.screens.trafficdetails.TrafficPeriod
import io.github.madeye.meow.ui.screens.yaml.YamlEditorViewModel
import io.github.madeye.meow.ui.util.AppVersions
import io.github.madeye.meow.update.GitHubReleases
import io.github.madeye.meow.vpn.ConfigReloader
import io.github.madeye.meow.vpn.VpnStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * Hand-written dependency graph.
 *
 * A dozen ViewModels over a handful of singletons does not justify Hilt's
 * annotation processing round; this reads top to bottom.
 */
object AppGraph {

    private lateinit var appContext: Context

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val api: MeowApi by lazy { MeowApi(secret = ApiSecretStore.default::load) }
    val vpn: VpnStateRepository by lazy { VpnStateRepository() }

    /** Survives leaving the Connections screen; see [RecentConnectionsStore]. */
    val recentConnections: RecentConnectionsStore by lazy { RecentConnectionsStore() }
    val profiles: ProfileRepository by lazy { ProfileRepository() }
    val trafficHistory: TrafficHistoryRepository by lazy { TrafficHistoryRepository() }
    val perApp: PerAppRepository by lazy { PerAppRepository() }
    val installedApps: InstalledAppsRepository by lazy { InstalledAppsRepository(appContext) }

    /** Names of the apps behind connections, shared by the list and the detail page. */
    val appLabels: AppLabels by lazy { AppLabels(scope, installedApps::label) }
    val configValidator: ConfigValidator by lazy { ConfigValidator() }
    val analytics: Analytics by lazy { Analytics(appContext) }
    val appVersions: AppVersions by lazy { AppVersions(appContext) }
    val routeModes: RouteModeStore get() = RouteModeStore.default
    val configReloader: ConfigReloader get() = ConfigReloader.default

    /** Settings flips it; Home's exit-IP card follows. */
    val showExitIp: ExitIpPreference by lazy { ExitIpPreference(scope) }
    val builtinDns: BuiltinDnsPreference by lazy {
        BuiltinDnsPreference(scope) { vpn.applyBuiltinDns(it) }
    }
    /** Settings' captive-portal bypass switch and custom rules. The next VPN connect reads the file. */
    val captivePortal: CaptivePortalPreference by lazy { CaptivePortalPreference() }
    /** Settings' IPv6 switch. The next VPN connect reads the file. */
    val ipv6: Ipv6Preference by lazy { Ipv6Preference() }
    val exitIpLookup: ExitIpLookup by lazy { ExitIpLookup() }
    val ipGeoLookup: IpGeoLookup by lazy { IpGeoLookup { MeowInstance.homeDir(appContext) } }
    val logbookReader: LogbookReader by lazy { LogbookReader { MeowInstance.homeDir(appContext) } }
    val trafficLedger: TrafficLedgerReader by lazy { TrafficLedgerReader { MeowInstance.homeDir(appContext) } }

    /** Proxy detail tests and Home's NAT test, run in `:vpn` over the activity's binding. */
    val proxyProber: ProxyProber by lazy { ProxyProber(vpn) }

    /** Node and route-mode switches, for the exit-IP card; see [RouteChanges]. */
    val routeChanges: RouteChanges by lazy { RouteChanges() }

    /** Settings picks it; each Activity applies it, see `applyThemeMode`. */
    val themeMode: ThemeModePreference by lazy { ThemeModePreference() }

    /** Settings picks the GitHub update channel (non-Play builds only). */
    val updateChannel: UpdateChannelPreference by lazy { UpdateChannelPreference() }

    /** Settings' "Start on boot"; see [StartOnBoot]. */
    val startOnBoot: StartOnBootPreference by lazy {
        StartOnBootPreference(
            read = { StartOnBoot.isEnabled(appContext) },
            write = { StartOnBoot.setEnabled(appContext, it) },
        )
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * The traffic ledger as [route] narrows it: the Traffic page's or Home's
     * card's (unnarrowed) or a row's, read again every [pollIntervalMs].
     * Built per page, not by [viewModelFactory], as the Traffic page's route
     * carries no ledger arguments.
     */
    fun trafficDetails(
        route: Dest.TrafficDetails,
        pollIntervalMs: Long = TrafficDetailsViewModel.POLL_INTERVAL_MS,
    ): TrafficDetailsViewModel = TrafficDetailsViewModel(
        filter = TrafficFilter(host = route.host, app = route.app, policy = route.policy, network = route.network),
        period = TrafficPeriod.entries.firstOrNull { it.name == route.period } ?: TrafficPeriod.Today,
        by = TrafficGroup.entries.firstOrNull { it.name == route.by } ?: TrafficGroup.Host,
        read = { from, to, by, filter ->
            trafficLedger.read(from, to, by, filter.host, filter.app, filter.policy, filter.network)
        },
        clearLedger = trafficLedger::clear,
        appLabels = appLabels.labels,
        requestAppLabels = appLabels::request,
        pollIntervalMs = pollIntervalMs,
    )

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            when (modelClass) {
                HomeViewModel::class.java ->
                    HomeViewModel(vpn, profiles, api, analytics, routeModes, routeChanges)

                ExitIpViewModel::class.java -> ExitIpViewModel(
                    lookup = exitIpLookup::lookup,
                    natType = proxyProber::routedNatType,
                    vpnState = vpn.state,
                    enabled = showExitIp.enabled,
                    routedViaVpn = appContext::defaultNetworkIsVpn,
                    routeChanges = routeChanges.events,
                )

                ProxyGroupsViewModel::class.java ->
                    ProxyGroupsViewModel(vpn, profiles, api, analytics, routeChanges)

                ProxyServersViewModel::class.java -> ProxyServersViewModel(api, profiles)

                ProxyEditViewModel::class.java -> ProxyEditViewModel(
                    extras.createSavedStateHandle(),
                    profiles,
                    configValidator,
                )

                ProxyDetailViewModel::class.java -> {
                    val route = extras.createSavedStateHandle().toRoute<Dest.ProxyDetail>()
                    ProxyDetailViewModel(
                        name = route.name,
                        testUrl = route.testUrl,
                        vpnState = vpn.state,
                        describe = api::proxy,
                        tcpDelay = { name, url -> api.testProxyDelay(name, url) },
                        prober = proxyProber,
                    )
                }

                SubscribeViewModel::class.java -> SubscribeViewModel(
                    profiles,
                    configValidator,
                    analytics,
                    RuleSetUpdater(
                        vpnState = vpn.state,
                        listProviders = api::ruleProviders,
                        updateProvider = api::updateRuleProvider,
                    ),
                )

                TrafficViewModel::class.java ->
                    TrafficViewModel(vpn, trafficHistory)

                SettingsViewModel::class.java -> SettingsViewModel(
                    appVersions::read,
                    showExitIp,
                    builtinDns,
                    captivePortal,
                    ipv6,
                    themeMode,
                    updateChannel,
                    startOnBoot,
                    // Null in the Play build, which may only update through
                    // Play. Built here, not in a lazy property: that delegate
                    // is created with AppGraph, so R8 would keep the client.
                    latestRelease = if (BuildConfig.PLAY_STORE) {
                        null
                    } else {
                        val releases = GitHubReleases(userAgent = "meow-android/${BuildConfig.VERSION_NAME}")
                        releases::latest
                    },
                    installedVersion = BuildConfig.VERSION_NAME,
                )

                PerAppProxyViewModel::class.java ->
                    PerAppProxyViewModel(perApp, installedApps, analytics)

                CaptivePortalViewModel::class.java ->
                    CaptivePortalViewModel(captivePortal)

                YamlEditorViewModel::class.java ->
                    YamlEditorViewModel(extras.createSavedStateHandle(), profiles, configValidator, analytics)

                ConnectionsViewModel::class.java -> ConnectionsViewModel(api, recentConnections, appLabels)
                RulesViewModel::class.java ->
                    RulesViewModel(api, focus = extras.createSavedStateHandle().toRoute<Dest.Rules>().focus)

                ConnectionDetailViewModel::class.java -> ConnectionDetailViewModel(
                    id = extras.createSavedStateHandle().toRoute<Dest.ConnectionDetail>().id,
                    store = recentConnections,
                    polling = connectionsPolling(api, recentConnections),
                    rules = api::rules,
                    closeConnection = api::closeConnection,
                    proxies = api::proxies,
                    dnsCache = { host -> api.dnsResults(search = host) },
                    ipGeo = ipGeoLookup::lookup,
                    appLabel = appLabels::labelOf,
                    connectionNotes = api::connectionNotes,
                )
                DnsViewModel::class.java -> DnsViewModel(fetch = { search -> api.dnsResults(search) })
                StatisticsViewModel::class.java -> StatisticsViewModel(
                    // A binder call into :vpn; not on the main thread.
                    session = { withContext(Dispatchers.IO) { vpn.sessionStats() } },
                    proxyTraffic = api::proxyTraffic,
                )
                LogsViewModel::class.java -> LogsViewModel(api)
                LogbookViewModel::class.java -> LogbookViewModel(
                    read = { before, since, limit, kind -> logbookReader.read(before, since, limit, kind = kind) },
                    kindLabel = { kind -> LogbookKinds.of(kind)?.let { appContext.getString(it.label) } },
                )

                else -> error("unknown ViewModel: ${modelClass.name}")
            } as T
    }
}
