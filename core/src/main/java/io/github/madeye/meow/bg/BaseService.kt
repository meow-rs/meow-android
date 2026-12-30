package io.github.madeye.meow.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import androidx.core.content.ContextCompat
import io.github.madeye.meow.Core
import io.github.madeye.meow.aidl.IMeowService
import io.github.madeye.meow.aidl.IMeowServiceCallback
import io.github.madeye.meow.aidl.SessionStats
import io.github.madeye.meow.aidl.TrafficStats
import io.github.madeye.meow.core.MeowCore
import io.github.madeye.meow.utils.Action
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

object BaseService {
    enum class State(val canStop: Boolean = false) {
        Idle,
        Connecting(true),
        Connected(true),
        Stopping,
        Stopped,
    }

    private val _localState = MutableStateFlow(State.Stopped)

    /**
     * The state of the service in *this* process, observable without binding.
     * Only `:vpn` hosts the service, so only code running there can use it:
     * the Quick Settings tile is declared in `:vpn` for exactly this. Any
     * other process must go through the binder
     * ([io.github.madeye.meow.aidl.MeowConnection]).
     */
    val localState: StateFlow<State> = _localState.asStateFlow()

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        @Volatile var state = State.Stopped
            set(value) {
                field = value
                _localState.value = value
            }
        @Volatile var meowInstance: MeowInstance? = null
        var notification: ServiceNotification? = null
        var closeReceiver: android.content.BroadcastReceiver? = null
        val binder = Binder(this)
        var connectingJob: Job? = null
        internal val session = VpnSession()

        /**
         * A reload arrived mid-start; [Interface.reloadIfChanged] runs again
         * once connected. A stale flag from a start that failed is harmless:
         * the check compares against what the next start actually read.
         */
        var reloadPending = false

        fun newCloseReceiver() = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (this !== closeReceiver || session.retired) return
                when (intent?.action) {
                    Intent.ACTION_SHUTDOWN -> {}
                    Action.RELOAD -> service.reloadIfChanged()
                    else -> service.stopRunner()
                }
            }
        }

        fun unregisterCloseReceiver() {
            val receiver = closeReceiver ?: return
            closeReceiver = null
            (service as Context).unregisterReceiver(receiver)
        }

        fun dismissNotification() {
            notification?.destroy()
            notification = null
        }

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            binder.stateChanged(s, msg)
            state = s
            notification?.onStateChanged(s)
        }
    }

    class Binder(@Volatile private var data: Data? = null) : IMeowService.Stub(), CoroutineScope, AutoCloseable {
        // RemoteCallbackList drops dead binders automatically; the parallel
        // bandwidthListeners map must mirror that. If a binder that died with
        // the app process stayed in the map, the 1 Hz traffic looper would
        // keep ticking for it and a later (re)registering listener would be
        // silently skipped by the isEmpty() guard — freezing traffic stats
        // until the service itself is destroyed.
        private val callbacks = object : RemoteCallbackList<IMeowServiceCallback>() {
            override fun onCallbackDied(callback: IMeowServiceCallback) {
                launch {
                    if (bandwidthListeners.remove(callback.asBinder()) != null &&
                        bandwidthListeners.isEmpty()
                    ) {
                        looper?.cancel()
                        looper = null
                    }
                }
            }
        }
        private val bandwidthListeners = mutableMapOf<IBinder, Long>()
        override val coroutineContext = Dispatchers.Main.immediate + Job()
        private var looper: Job? = null

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.meowInstance?.profileName ?: "Idle"

        override fun registerCallback(cb: IMeowServiceCallback) { callbacks.register(cb) }

        private fun broadcast(work: (IMeowServiceCallback) -> Unit) {
            val count = callbacks.beginBroadcast()
            try {
                repeat(count) {
                    try { work(callbacks.getBroadcastItem(it)) }
                    catch (_: RemoteException) {}
                    catch (e: Exception) { Timber.w(e) }
                }
            } finally { callbacks.finishBroadcast() }
        }

        private suspend fun loop() {
            while (true) {
                delay(bandwidthListeners.values.minOrNull() ?: return)
                val instance = data?.meowInstance ?: continue
                if (data?.state != State.Connected || bandwidthListeners.isEmpty()) continue
                val stats = instance.requestTrafficUpdate()
                broadcast { item ->
                    if (bandwidthListeners.contains(item.asBinder())) {
                        item.trafficUpdated(0, stats)
                    }
                }
            }
        }

        override fun startListeningForBandwidth(cb: IMeowServiceCallback, timeout: Long) {
            launch {
                // Always (re)register the listener — the previous guard only
                // added it when the map was empty, so after an app-process
                // restart the new binder was silently ignored while the stale
                // dead entry kept the looper running for nobody.
                bandwidthListeners[cb.asBinder()] = timeout
                if (looper?.isActive != true) {
                    looper = launch { loop() }
                }
            }
        }

        override fun stopListeningForBandwidth(cb: IMeowServiceCallback) {
            launch {
                if (bandwidthListeners.remove(cb.asBinder()) != null && bandwidthListeners.isEmpty()) {
                    looper?.cancel()
                    looper = null
                }
            }
        }

        override fun unregisterCallback(cb: IMeowServiceCallback) {
            stopListeningForBandwidth(cb)
            callbacks.unregister(cb)
        }

        // Runs on the calling binder thread, not Main: a probe blocks for as
        // long as it measures.
        override fun probeProxy(id: Long, proxy: String, kind: String, arg: String): String =
            MeowCore.nativeProbeProxy(id, proxy, kind, arg)
                ?: """{"error":"the probe returned no answer","code":"failed"}"""

        override fun cancelProxyProbe(id: Long) = MeowCore.nativeCancelProxyProbe(id)

        // On the binder thread too: a switch builds a resolver, and waits out
        // an engine start in progress. With no instance there is no engine,
        // and the next one reads the store, so the engine library is not
        // loaded into an idle :vpn just to say so.
        override fun setBuiltinDns(enabled: Boolean): String? = when {
            data?.meowInstance == null -> null
            MeowCore.nativeSetBuiltinDns(enabled) == 0 -> null
            else -> MeowCore.nativeGetLastError()
        }

        // On the binder thread: two counter reads, nothing that blocks.
        override fun getSessionStats(): SessionStats? = data?.meowInstance?.sessionStats()

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        override fun close() {
            callbacks.kill()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        fun forceLoad() {
            val s = data.state
            when {
                s == State.Stopped -> startRunner()
                s.canStop -> stopRunner(true)
                else -> Timber.w("Illegal state $s when invoking use")
            }
        }

        /**
         * Handles [Action.RELOAD], which the UI sends after committing a
         * change to the selected profile (`vpn.ConfigReloader`). Unlike
         * [forceLoad] it never starts a stopped service, and it restarts only
         * if the selected profile now differs from the one this run started
         * with, so duplicate or cancelled-out requests cost nothing.
         *
         * The restart is [stopRunner]'s: the TUN goes down and comes back,
         * [onStartCommand] reads the selected profile from Room afresh,
         * [MeowInstance.start] replays the route mode from `RouteModeStore`,
         * and the engine restores selector picks from its own cache file
         * (`selector-cache.json` in the engine home dir, keyed by group name).
         */
        fun reloadIfChanged() {
            val data = data
            val running = ActiveConfig.of(data.meowInstance?.profile)
            when (ReloadPolicy.onRequest(data.state, running) { ActiveConfig.of(Core.currentProfile) }) {
                ReloadPolicy.Decision.Restart -> {
                    Timber.i("Reloading: the selected profile changed")
                    stopRunner(true)
                }
                ReloadPolicy.Decision.Defer -> data.reloadPending = true
                ReloadPolicy.Decision.Ignore -> {}
            }
        }

        val isVpnService get() = false

        suspend fun startProcesses()

        /** Starts this service again, e.g. on reload; see [VpnService.start]. */
        fun startRunner() {
            this as Context
            try {
                ContextCompat.startForegroundService(this, Intent(this, javaClass))
            } catch (e: IllegalStateException) {
                // A refused restart leaves the VPN stopped; crashing :vpn over
                // it would not bring it back either. Nothing will start behind
                // the notification stopRunner kept for the restart, so drop it.
                Timber.w(e, "restart refused")
                data.dismissNotification()
            } catch (e: SecurityException) {
                // A refused launch (see [VpnService.start]); not expected
                // here, as :vpn is already running, but handled the same.
                Timber.w(e, "restart refused")
                data.dismissNotification()
            }
        }

        suspend fun killProcesses()

        fun stopRunner(restart: Boolean = false, msg: String? = null) {
            // onRevoke can arrive on Binder. Serialize the decision on Main
            // and let teardown outlive the service and its connecting job.
            GlobalScope.launch(Dispatchers.Main.immediate) {
                val data = data
                if (!data.session.beginStop(restart)) return@launch
                data.changeState(State.Stopping)
                if (restart) data.notification?.showConnecting()
                data.connectingJob?.cancelAndJoin()
                val failure = runCatching { killProcesses() }.exceptionOrNull()
                if (failure != null) Timber.w(failure, "VPN teardown failed")
                data.unregisterCloseReceiver()

                // No suspension between releasing the engine and Stopped.
                // Only a live reload keeps the foreground notification.
                val restartNow = data.session.finishStop() && failure == null
                if (!restartNow) data.dismissNotification()
                data.changeState(State.Stopped, failure?.localizedMessage ?: msg)
                if (!data.session.retired) {
                    if (restartNow) startRunner() else (this@Interface as Service).stopSelf()
                }
            }
        }

        suspend fun preInit() {}

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            val data = data
            if (data.session.retired) return Service.START_NOT_STICKY
            // Starts arrive through startForegroundService (see
            // VpnService.start), whose watchdog kills :vpn unless
            // startForeground() follows within seconds — so answer it before
            // anything can bail out, including the redundant-start,
            // null-intent and no-profile returns below and the Room lookup in
            // between. After a restart the notification is still up and this
            // only refreshes it.
            val notification = data.notification
                ?: createNotification().also { data.notification = it }
            notification.startForeground()
            if (data.state != State.Stopped) return Service.START_NOT_STICKY
            // Every real start carries an intent: VpnService.start's, or the
            // system's always-on one. A null intent is the system re-creating
            // :vpn after its process died, which it does despite
            // START_NOT_STICKY while the UI is still bound. Connecting on it
            // would turn a VPN the user just stopped back on whenever the stop
            // is what killed :vpn, so it only takes the notification down.
            if (intent == null || !data.session.claim()) {
                data.dismissNotification()
                (this as Service).stopSelf(startId)
                return Service.START_NOT_STICKY
            }

            val profile = Core.currentProfile
            this as Context
            if (profile == null) {
                stopRunner(false, "No profile selected")
                return Service.START_NOT_STICKY
            }
            notification.setProfileName(profile.name)

            data.meowInstance = MeowInstance(profile)

            if (data.closeReceiver == null) {
                val receiver = data.newCloseReceiver()
                ContextCompat.registerReceiver(this, receiver, IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                }, ContextCompat.RECEIVER_NOT_EXPORTED)
                data.closeReceiver = receiver
            }

            data.changeState(State.Connecting)
            data.connectingJob = GlobalScope.launch(Dispatchers.Main.immediate) {
                try {
                    preInit()
                    startProcesses()
                    data.changeState(State.Connected)
                    if (data.reloadPending) {
                        data.reloadPending = false
                        reloadIfChanged()
                    }
                } catch (_: CancellationException) {
                } catch (exc: Throwable) {
                    Timber.w(exc)
                    stopRunner(false, "Service failed: ${exc.localizedMessage}")
                } finally {
                    data.connectingJob = null
                }
            }
            return Service.START_NOT_STICKY
        }
    }
}
