package io.github.madeye.meow.preference

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [Ipv6Store] as a flow for Settings. Only Settings writes the switch, so
 * one read per process stays current. The read is synchronous, one short
 * file, so the switch opens in its real position instead of sliding into
 * it. A running VPN does not follow a flip: the TUN's addresses are fixed
 * when it is established, and the next connect reads the file.
 */
class Ipv6Preference(
    private val store: Ipv6Store = Ipv6Store.default,
) {
    private val _enabled = MutableStateFlow(store.load())
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun set(enabled: Boolean) {
        store.save(enabled)
        _enabled.value = enabled
    }
}
