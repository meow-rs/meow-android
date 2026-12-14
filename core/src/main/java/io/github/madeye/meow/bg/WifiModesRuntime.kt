package io.github.madeye.meow.bg

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import io.github.madeye.meow.Core
import io.github.madeye.meow.api.RouteMode
import io.github.madeye.meow.core.MeowCore
import io.github.madeye.meow.preference.RouteModeStore
import io.github.madeye.meow.preference.WifiModeCommand
import io.github.madeye.meow.preference.WifiModeState
import io.github.madeye.meow.preference.WifiModeStore
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The bound service owns the physical observer and persistent writes. Network deliveries,
 * settings, Home choices, and engine attachment all go through the same FIFO lane.
 */
internal class WifiModesRuntime(
    private val context: Context,
    private val publish: (WifiModeState) -> Unit,
) {
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    private val refreshPending = AtomicBoolean()
    // The service is the sole writer. Only advance cached state after a successful write.
    private var savedDefault = RouteModeStore.default.load()
    private val controller = WifiModeController(WifiModeStore.default.load(), WifiModeStore.default::save) {
        RouteModeStore.default.save(it)
        savedDefault = it
    }
    private var access = WifiIdentity.access(context)
    private var readingName = controller.config.enabled && access == WifiIdentity.Access.Ready
    private var session: Session? = null
    private var applied: RouteMode? = null
    private var physical: PhysicalNetworkSnapshot? = null
    private var latestIdentity = WifiIdentity()
    private var lastState: WifiModeState? = null
    private val monitor = DefaultNetwork(context, onSnapshot = { next ->
        queue.trySend {
            val changed = next.generation != (physical?.generation ?: 0L)
            physical = next
            latestIdentity = next.identity
            if (changed) session?.onNetwork?.invoke(next.network, next.capabilities)
            reconcile()
        }
    })
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val appOps = context.getSystemService(AppOpsManager::class.java)
    private val listener = AppOpsManager.OnOpChangedListener { _, packageName ->
        if (packageName == context.packageName) refresh()
    }

    init {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                RouteModeStore.default.migrate()
                WifiModeStore.default.migrate()
            } catch (_: IOException) {
                // The previous snapshot remains readable if migration could not commit.
            }
            for (work in queue) work()
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            appOps.startWatchingMode(AppOpsManager.OPSTR_FINE_LOCATION, context.packageName, listener)
            appOps.startWatchingMode(AppOpsManager.OPSTR_COARSE_LOCATION, context.packageName, listener)
        } catch (_: RuntimeException) {
            // Capability deliveries, user commands and the existing VPN traffic tick also recheck access.
        }
        monitor.start(readingName)
    }

    private data class Session(
        val id: Long,
        val profileMode: RouteMode,
        val onNetwork: (Network?, NetworkCapabilities?) -> Unit,
    )

    suspend fun attach(
        id: Long,
        profileMode: RouteMode,
        bootMode: RouteMode,
        networkChanged: (Network?, NetworkCapabilities?) -> Unit,
    ) {
        submit(Unit) {
            session = Session(id, profileMode, networkChanged)
            applied = bootMode
            networkChanged(physical?.network, physical?.capabilities)
            reconcile()
        }
    }

    suspend fun detach(id: Long) {
        submit(Unit) {
            if (session?.id == id) {
                session = null
                applied = null
                controller.clearOverride()
                reconcile()
            }
        }
    }

    fun refresh() {
        if (refreshPending.compareAndSet(false, true)) queue.trySend {
            refreshPending.set(false)
            reconcile()
        }
    }

    fun sendSnapshot() {
        queue.trySend { publish(reconcile()) }
    }

    suspend fun command(command: WifiModeCommand): WifiModeCommand.Result =
        submit(WifiModeCommand.Result.Failed) {
            // Recheck access before a network-specific write. Apply the result only once.
            if (command is WifiModeCommand.Select || command is WifiModeCommand.SetRule) syncIdentity()
            val result = try {
                controller.execute(command)
            } catch (_: IOException) {
                WifiModeCommand.Result.Failed
            }
            val state = reconcile()
            if (!state.modeApplied && result == WifiModeCommand.Result.Applied) WifiModeCommand.Result.Failed
            else result
        }

    fun close() {
        context.unregisterReceiver(receiver)
        appOps.stopWatchingMode(listener)
        monitor.stop()
        queue.close()
    }

    private fun defaultMode(): RouteMode =
        savedDefault ?: session?.profileMode ?: Core.currentProfile?.yamlContent?.let(RouteMode::configured) ?: RouteMode.Rule

    private fun syncIdentity() {
        access = WifiIdentity.access(context)
        val allowed = controller.config.enabled && access == WifiIdentity.Access.Ready
        if (allowed != readingName) {
            readingName = allowed
            latestIdentity = latestIdentity.copy(name = null)
            monitor.refreshIdentity(allowed)
        }
        controller.network(if (allowed) latestIdentity else latestIdentity.copy(name = null), physical?.generation ?: 0L)
    }

    private fun reconcile(): WifiModeState {
        syncIdentity()
        val desired = controller.state(defaultMode(), access)
        val running = session
        val success = running == null || desired.mode == applied ||
            MeowCore.nativeSetSessionMode(running.id, desired.mode.wire)
        if (success && running != null) applied = desired.mode
        val state = desired.copy(
            mode = if (success) desired.mode else applied ?: desired.defaultMode,
            followsProfile = savedDefault == null,
            engineRunning = running != null,
            modeApplied = success,
        )
        if (lastState != state) {
            lastState = state
            publish(state)
        }
        return state
    }

    private suspend fun <T> submit(fallback: T, work: () -> T): T {
        val result = CompletableDeferred<T>()
        if (queue.trySend { result.complete(runCatching(work).getOrDefault(fallback)) }.isFailure) return fallback
        return result.await()
    }
}
