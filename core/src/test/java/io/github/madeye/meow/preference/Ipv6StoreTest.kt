package io.github.madeye.meow.preference

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Ipv6StoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun storeFile(): File = File(tmp.root, "ipv6_enabled")

    @Test
    fun `nothing saved means ipv6 is off`() {
        assertFalse(Ipv6Store(storeFile()).load())
    }

    @Test
    fun `a save is visible to a separate instance`() {
        // Stands in for the UI process writing and `:vpn` reading.
        Ipv6Store(storeFile()).save(true)

        assertTrue(Ipv6Store(storeFile()).load())
    }

    @Test
    fun `switching back off is saved too`() {
        val store = Ipv6Store(storeFile())
        store.save(true)
        store.save(false)

        assertFalse(store.load())
        assertFalse(Ipv6Store(storeFile()).load())
        assertFalse(File(tmp.root, "ipv6_enabled.tmp").exists())
    }

    @Test
    fun `an invalid value means off`() {
        storeFile().writeText("yes")

        assertFalse(Ipv6Store(storeFile()).load())
    }

    @Test
    fun `an empty file means off`() {
        storeFile().writeText("")

        assertFalse(Ipv6Store(storeFile()).load())
    }

    @Test
    fun `an unreadable path means off`() {
        // A directory reliably fails readText even when tests run as root.
        assertTrue(storeFile().mkdir())

        assertFalse(Ipv6Store(storeFile()).load())
    }

    @Test
    fun `removing a saved preference restores off`() {
        Ipv6Store(storeFile()).save(true)
        assertTrue(storeFile().delete())

        assertFalse(Ipv6Store(storeFile()).load())
    }
}
