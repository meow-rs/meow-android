package io.github.madeye.meow.preference

import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateChannelTest {

    @Test
    fun `the preference starts from the stored channel and writes every pick`() {
        val written = mutableListOf<UpdateChannel>()
        val pref = UpdateChannelPreference(read = { UpdateChannel.ALPHA }, write = { written += it })
        assertEquals(UpdateChannel.ALPHA, pref.channel.value)

        pref.set(UpdateChannel.STABLE)

        assertEquals(UpdateChannel.STABLE, pref.channel.value)
        assertEquals(listOf(UpdateChannel.STABLE), written)
    }

    @Test
    fun `toWire round-trips through fromWire for every channel`() {
        UpdateChannel.entries.forEach { channel ->
            assertEquals(channel, UpdateChannel.fromWire(channel.toWire()))
        }
    }

    @Test
    fun `fromWire accepts the stored spellings case-insensitively`() {
        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromWire("stable"))
        assertEquals(UpdateChannel.ALPHA, UpdateChannel.fromWire("Alpha"))
        assertEquals(UpdateChannel.ALPHA, UpdateChannel.fromWire("ALPHA\n"))
    }

    @Test
    fun `fromWire falls back to stable on anything else`() {
        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromWire("beta"))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromWire(""))
    }
}
