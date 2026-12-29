package io.github.madeye.meow.preference

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface AddCaptivePortalRuleResult {
    data class Added(val rule: String) : AddCaptivePortalRuleResult
    data object Duplicate : AddCaptivePortalRuleResult
    data object Invalid : AddCaptivePortalRuleResult
}

/**
 * [CaptivePortalStore] as a flow for Settings. Synchronous initial read keeps
 * the switch in its real position when Settings opens; changes apply on the
 * next VPN connect (the TUN app-exclusion list and engine routing rules are
 * fixed at start).
 */
class CaptivePortalPreference(
    private val store: CaptivePortalStore = CaptivePortalStore.default,
) {
    private val _config = MutableStateFlow(store.load())
    val config: StateFlow<CaptivePortalConfig> = _config.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        val updated = _config.value.copy(enabled = enabled)
        store.save(updated)
        _config.value = updated
    }

    fun addCustomRule(
        raw: String,
        type: CaptivePortalRuleType? = null,
    ): AddCaptivePortalRuleResult {
        val normalized = if (type != null) {
            normalizeCaptivePortalRule(raw, type)
        } else {
            normalizeCaptivePortalRule(raw)
        } ?: return AddCaptivePortalRuleResult.Invalid
        val current = _config.value
        if (normalized in BUILTIN_CAPTIVE_PORTAL_DOMAINS || normalized in current.customDomains) {
            return AddCaptivePortalRuleResult.Duplicate
        }
        val updated = current.copy(customDomains = current.customDomains + normalized)
        store.save(updated)
        _config.value = updated
        return AddCaptivePortalRuleResult.Added(normalized)
    }

    fun removeCustomRule(rule: String) {
        val current = _config.value
        if (rule !in current.customDomains) return
        val updated = current.copy(customDomains = current.customDomains - rule)
        store.save(updated)
        _config.value = updated
    }
}
