package io.github.madeye.meow.ui.screens.proxies

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyGroupSnapshotsTest {
    private val groups = listOf(ProxyGroupUi("Proxy", "Selector", "Tokyo", emptyList()))

    @Test
    fun `failed refresh leaves the last successful groups visible`() {
        val state = ProxyGroupSnapshots()
        state.updateProfile(connected = true, selected = 1)
        state.finishRefresh(state.beginRefresh(), groups)
        state.finishRefresh(state.beginRefresh(), null)

        assertEquals(groups, state.current.groups)
        assertTrue(state.current.refreshFailed)
    }

    @Test
    fun `a successful empty list clears the previous groups and failure`() {
        val state = ProxyGroupSnapshots()
        state.updateProfile(connected = true, selected = 1)
        state.finishRefresh(state.beginRefresh(), groups)
        state.finishRefresh(state.beginRefresh(), null)
        state.finishRefresh(state.beginRefresh(), emptyList())

        assertTrue(state.current.groups.isEmpty())
        assertFalse(state.current.refreshFailed)
    }

    @Test
    fun `switching profiles clears groups and discards an in-flight refresh`() {
        val state = ProxyGroupSnapshots()
        state.updateProfile(connected = true, selected = 1)
        state.finishRefresh(state.beginRefresh(), groups)
        val old = state.beginRefresh()
        state.updateProfile(connected = true, selected = 2)

        assertFalse(state.finishRefresh(old, groups))
        assertTrue(state.current.groups.isEmpty())
        assertEquals(null, state.current.profileId)

        state.updateProfile(connected = false, selected = 2)
        state.updateProfile(connected = true, selected = 2)
        assertEquals(2L, state.current.profileId)
    }

    @Test
    fun `a disconnected session cannot populate the next session of the same profile`() {
        val state = ProxyGroupSnapshots()
        state.updateProfile(connected = true, selected = 1)
        val old = state.beginRefresh()
        state.updateProfile(connected = false, selected = 1)
        state.updateProfile(connected = true, selected = 1)

        assertFalse(state.finishRefresh(old, groups))
        assertTrue(state.current.groups.isEmpty())
    }

    @Test
    fun `a late failure cannot overwrite a newer successful refresh`() {
        val state = ProxyGroupSnapshots()
        state.updateProfile(connected = true, selected = 1)
        val old = state.beginRefresh()
        state.finishRefresh(state.beginRefresh(), groups)

        assertFalse(state.finishRefresh(old, null))
        assertFalse(state.current.refreshFailed)
        assertEquals(groups, state.current.groups)
    }

    @Test
    fun `a conflated reconnect activates a newly selected profile`() {
        val state = ProxyGroupSnapshots()
        assertTrue(state.updateProfile(connected = true, selected = 1, session = 1))
        state.finishRefresh(state.beginRefresh(), groups)
        assertTrue(state.updateProfile(connected = true, selected = 2, session = 1))
        assertEquals(null, state.current.profileId)

        assertTrue(state.updateProfile(connected = true, selected = 2, session = 2))
        assertEquals(2L, state.current.profileId)
        assertTrue(state.current.groups.isEmpty())
    }

    @Test
    fun `a conflated reconnect of the same profile clears stale groups`() {
        val state = ProxyGroupSnapshots()
        assertTrue(state.updateProfile(connected = true, selected = 1, session = 1))
        state.finishRefresh(state.beginRefresh(), groups)
        val old = state.beginRefresh()

        assertTrue(state.updateProfile(connected = true, selected = 1, session = 2))
        assertFalse(state.finishRefresh(old, groups))
        assertEquals(1L, state.current.profileId)
        assertTrue(state.current.groups.isEmpty())
    }

    @Test
    fun `initial null selection does not pin the session before Room emits`() {
        val state = ProxyGroupSnapshots()
        assertFalse(state.updateProfile(connected = true, selected = null, session = 1))
        assertTrue(state.updateProfile(connected = true, selected = 1, session = 1))
        assertEquals(1L, state.current.profileId)
    }
}
