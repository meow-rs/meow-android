package io.github.madeye.meow.ui.screens.captiveportal

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.madeye.meow.R
import io.github.madeye.meow.preference.AddCaptivePortalRuleResult
import io.github.madeye.meow.preference.BUILTIN_CAPTIVE_PORTAL_DOMAINS
import io.github.madeye.meow.preference.CaptivePortalPreference
import io.github.madeye.meow.preference.CaptivePortalRuleType
import io.github.madeye.meow.preference.captivePortalRuleDisplay
import io.github.madeye.meow.ui.components.GlassCard
import io.github.madeye.meow.ui.components.SectionHeader
import io.github.madeye.meow.ui.theme.MeowTextStyles
import io.github.madeye.meow.ui.theme.meow
import java.io.IOException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import timber.log.Timber

@Immutable
data class CaptivePortalUiState(
    val enabled: Boolean = true,
    val customRules: List<String> = emptyList(),
)

class CaptivePortalViewModel(
    private val preference: CaptivePortalPreference,
) : ViewModel() {

    val uiState: StateFlow<CaptivePortalUiState> = preference.config
        .map { CaptivePortalUiState(enabled = it.enabled, customRules = it.customDomains) }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            preference.config.value.let { CaptivePortalUiState(enabled = it.enabled, customRules = it.customDomains) },
        )

    fun onEnabledChange(enabled: Boolean) {
        try {
            preference.setEnabled(enabled)
        } catch (e: IOException) {
            Timber.w(e, "saving the captive-portal bypass switch failed")
        }
    }

    fun onAddRule(
        raw: String,
        type: CaptivePortalRuleType? = null,
    ): AddCaptivePortalRuleResult = try {
        preference.addCustomRule(raw, type)
    } catch (e: IOException) {
        Timber.w(e, "saving custom captive-portal rule failed")
        AddCaptivePortalRuleResult.Invalid
    }

    fun onRemoveRule(rule: String) {
        try {
            preference.removeCustomRule(rule)
        } catch (e: IOException) {
            Timber.w(e, "removing custom captive-portal rule failed")
        }
    }
}

/**
 * Dedicated settings page for captive-portal bypass: master switch, typed
 * user-added custom rules, and the read-only list of built-in portal domains,
 * gateway IPs, and OEM connectivity checks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptivePortalScreen(
    state: CaptivePortalUiState,
    contentPadding: PaddingValues,
    onEnabledChange: (Boolean) -> Unit,
    onAddRule: (String, CaptivePortalRuleType) -> AddCaptivePortalRuleResult,
    onRemoveRule: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.meow
    var selectedType by rememberSaveable { mutableStateOf(CaptivePortalRuleType.Domain) }
    var typeMenuExpanded by remember { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var errorRes by rememberSaveable { mutableStateOf<Int?>(null) }

    fun submit() {
        when (onAddRule(draft, selectedType)) {
            is AddCaptivePortalRuleResult.Added -> {
                draft = ""
                errorRes = null
            }
            AddCaptivePortalRuleResult.Duplicate -> {
                errorRes = R.string.settings_captive_portal_rule_duplicate
            }
            AddCaptivePortalRuleResult.Invalid -> {
                errorRes = when (selectedType) {
                    CaptivePortalRuleType.Domain -> R.string.settings_captive_portal_invalid_domain
                    CaptivePortalRuleType.DomainSuffix -> R.string.settings_captive_portal_invalid_suffix
                    CaptivePortalRuleType.IpCidr -> R.string.settings_captive_portal_invalid_ip_cidr
                    CaptivePortalRuleType.IpCidr6 -> R.string.settings_captive_portal_invalid_ip_cidr6
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(
                top = contentPadding.calculateTopPadding(),
                bottom = contentPadding.calculateBottomPadding() + 24.dp,
            )
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(
                        value = state.enabled,
                        role = Role.Switch,
                        onValueChange = onEnabledChange,
                    )
                    .padding(vertical = 4.dp)
                    .testTag("captive_portal_enabled"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(colors.accent.copy(alpha = 0.10f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Wifi,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(17.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_captive_portal_enable),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.settings_captive_portal_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedText,
                    )
                }
                // Null: the row's toggleable owns the click and the semantics.
                Switch(checked = state.enabled, onCheckedChange = null)
            }
        }

        Spacer(Modifier.height(8.dp))
        SectionHeader(stringResource(R.string.settings_captive_portal_custom_header))
        GlassCard(contentPadding = PaddingValues(16.dp)) {
            ExposedDropdownMenuBox(
                expanded = typeMenuExpanded,
                onExpandedChange = { typeMenuExpanded = it },
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = selectedType.wireName,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.settings_captive_portal_rule_type)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.merge(MeowTextStyles.monoDigits),
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeMenuExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, true)
                        .testTag("captive_portal_rule_type_select"),
                )
                ExposedDropdownMenu(
                    expanded = typeMenuExpanded,
                    onDismissRequest = { typeMenuExpanded = false },
                    shape = MaterialTheme.shapes.medium,
                    containerColor = colors.panel,
                    border = BorderStroke(1.dp, colors.border),
                ) {
                    CaptivePortalRuleType.entries.forEach { option ->
                        val selected = option == selectedType
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = option.wireName,
                                    style = MaterialTheme.typography.bodyMedium.merge(MeowTextStyles.monoDigits),
                                )
                            },
                            leadingIcon = {
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                } else {
                                    Spacer(Modifier.size(18.dp))
                                }
                            },
                            trailingIcon = {
                                Text(
                                    text = stringResource(
                                        when (option) {
                                            CaptivePortalRuleType.Domain ->
                                                R.string.settings_captive_portal_type_domain
                                            CaptivePortalRuleType.DomainSuffix ->
                                                R.string.settings_captive_portal_type_suffix
                                            CaptivePortalRuleType.IpCidr ->
                                                R.string.settings_captive_portal_type_ip_cidr
                                            CaptivePortalRuleType.IpCidr6 ->
                                                R.string.settings_captive_portal_type_ip_cidr6
                                        },
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.mutedText,
                                )
                            },
                            onClick = {
                                typeMenuExpanded = false
                                if (selectedType != option) {
                                    selectedType = option
                                    errorRes = null
                                }
                            },
                            modifier = Modifier.testTag("captive_portal_rule_type_${option.name.lowercase()}"),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        if (errorRes != null) errorRes = null
                    },
                    placeholder = {
                        Text(
                            text = stringResource(
                                when (selectedType) {
                                    CaptivePortalRuleType.Domain ->
                                        R.string.settings_captive_portal_placeholder_domain
                                    CaptivePortalRuleType.DomainSuffix ->
                                        R.string.settings_captive_portal_placeholder_suffix
                                    CaptivePortalRuleType.IpCidr ->
                                        R.string.settings_captive_portal_placeholder_ip_cidr
                                    CaptivePortalRuleType.IpCidr6 ->
                                        R.string.settings_captive_portal_placeholder_ip_cidr6
                                },
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    isError = errorRes != null,
                    supportingText = errorRes?.let { res ->
                        { Text(stringResource(res)) }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("captive_portal_rule_input"),
                )
                // Pin container/content to primaryContainer so the pill reads as
                // Meow's blue accent rather than M3's default ginger secondary.
                FilledTonalIconButton(
                    onClick = ::submit,
                    enabled = draft.isNotBlank(),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .size(48.dp)
                        .testTag("captive_portal_rule_add"),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.settings_captive_portal_rule_add),
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(
                    when (selectedType) {
                        CaptivePortalRuleType.Domain ->
                            R.string.settings_captive_portal_hint_domain
                        CaptivePortalRuleType.DomainSuffix ->
                            R.string.settings_captive_portal_hint_suffix
                        CaptivePortalRuleType.IpCidr ->
                            R.string.settings_captive_portal_hint_ip_cidr
                        CaptivePortalRuleType.IpCidr6 ->
                            R.string.settings_captive_portal_hint_ip_cidr6
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedText,
            )

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = colors.border)

            if (state.customRules.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_captive_portal_custom_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedText,
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                Column(modifier = Modifier.padding(top = 4.dp)) {
                    state.customRules.forEachIndexed { index, rule ->
                        if (index > 0) {
                            HorizontalDivider(color = colors.border)
                        }
                        val display = captivePortalRuleDisplay(rule)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            RuleTypeBadge(label = display.typeBadge)
                            Text(
                                text = display.payload,
                                style = MaterialTheme.typography.bodyMedium.merge(MeowTextStyles.monoDigits),
                                modifier = Modifier
                                    .weight(1f)
                                    .wrapContentWidth(Alignment.Start),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(
                                onClick = { onRemoveRule(rule) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(
                                        R.string.settings_captive_portal_rule_remove,
                                    ),
                                    tint = colors.mutedText,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        SectionHeader(
            stringResource(
                R.string.settings_captive_portal_builtin_header,
                BUILTIN_CAPTIVE_PORTAL_DOMAINS.size,
            ),
        )
        GlassCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = stringResource(R.string.settings_captive_portal_builtin_desc),
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedText,
            )
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = colors.border)
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BUILTIN_CAPTIVE_PORTAL_DOMAINS.forEach { rule ->
                    val display = captivePortalRuleDisplay(rule)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RuleTypeBadge(label = display.typeBadge, muted = true)
                        Text(
                            text = display.payload,
                            style = MaterialTheme.typography.bodySmall.merge(MeowTextStyles.monoDigits),
                            color = colors.mutedText,
                            modifier = Modifier
                                .weight(1f)
                                .wrapContentWidth(Alignment.Start),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleTypeBadge(
    label: String,
    muted: Boolean = false,
) {
    val colors = MaterialTheme.meow
    val tint = if (muted) colors.mutedText else colors.accent
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.merge(MeowTextStyles.monoDigits),
        color = tint,
        maxLines = 1,
        modifier = Modifier
            .background(tint.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
