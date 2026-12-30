package io.github.madeye.meow.bg

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// Main only. A replacement service has its own Stopped state, but shares
// the process's engine and TUN. Keep the claim through the last fd close.
internal class VpnSession {
    private companion object {
        var owner: VpnSession? = null
    }

    var retired = false
        private set
    private var stopping = false
    private var restartPending = false

    fun claim(): Boolean {
        if (retired || owner != null) return false
        owner = this
        return true
    }

    fun beginStop(restart: Boolean): Boolean {
        if (owner !== this) return false
        if (stopping) {
            // A user stop or revoke during a reload cancels its restart.
            if (!restart) restartPending = false
            return false
        }
        stopping = true
        restartPending = restart
        return true
    }

    fun retire() {
        retired = true
    }

    fun finishStop(): Boolean {
        check(owner === this && stopping)
        owner = null
        stopping = false
        return restartPending && !retired
    }
}

// Enter NonCancellable before dispatching, even for an already cancelled
// caller. Only the blocking join leaves Main. The fd still belongs to it.
internal suspend fun stopAndCloseTun(stop: () -> Unit, close: () -> Unit) {
    withContext(NonCancellable) {
        try {
            withContext(Dispatchers.IO) { stop() }
        } finally {
            close()
        }
    }
}
