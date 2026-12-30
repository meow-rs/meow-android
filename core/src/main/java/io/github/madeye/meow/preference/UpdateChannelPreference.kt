package io.github.madeye.meow.preference

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [DataStore.updateChannel] as a flow so Settings reflects the active channel
 * immediately and `SettingsViewModel.checkForUpdates` queries the matching
 * GitHub release endpoint. Only the UI process reads it.
 */
class UpdateChannelPreference(
    read: () -> UpdateChannel = { UpdateChannel.fromWire(DataStore.updateChannel) },
    private val write: (UpdateChannel) -> Unit = { DataStore.updateChannel = it.toWire() },
) {
    private val _channel = MutableStateFlow(read())
    val channel: StateFlow<UpdateChannel> = _channel.asStateFlow()

    fun set(channel: UpdateChannel) {
        _channel.value = channel
        write(channel)
    }
}
