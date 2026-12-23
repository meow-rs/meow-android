package io.github.madeye.meow.ui.screens.proxies

/** Last successful group list for the selected profile while the VPN is connected. */
internal class ProxyGroupSnapshots {
    data class Snapshot(
        val profileId: Long? = null,
        val groups: List<ProxyGroupUi> = emptyList(),
        val refreshFailed: Boolean = false,
    )

    var current = Snapshot()
        private set
    private var connectedProfileId: Long? = null
    private var connectedSession: Long? = null
    private var revision = 0L

    fun updateProfile(connected: Boolean, selected: Long?, session: Long = 0L): Boolean {
        val sessionChanged: Boolean
        if (!connected) {
            sessionChanged = false
            connectedProfileId = null
            connectedSession = null
        } else if (connectedSession != session || connectedProfileId == null) {
            sessionChanged = connectedSession != null && connectedSession != session
            connectedSession = if (selected != null) session else null
            connectedProfileId = selected
        } else {
            sessionChanged = false
        }
        // Selection can change before the VPN restarts. Keep replies from
        // the old controller out of the newly selected profile's snapshot.
        val profileId = selected.takeIf { it == connectedProfileId }
        if (current.profileId == profileId && !sessionChanged) return false
        revision++
        current = Snapshot(profileId)
        return true
    }

    fun beginRefresh(): Long = ++revision

    fun finishRefresh(ticket: Long, groups: List<ProxyGroupUi>?): Boolean {
        if (ticket != revision || current.profileId == null) return false
        current = if (groups == null) {
            current.copy(refreshFailed = true)
        } else {
            current.copy(groups = groups, refreshFailed = false)
        }
        return true
    }
}
