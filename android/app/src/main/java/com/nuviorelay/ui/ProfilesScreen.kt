package com.nuviorelay.ui

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nuviorelay.R
import com.nuviorelay.core.CacheProfile
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.ui.theme.RelayColors

@Composable
fun ProfilesScreen(
    config: RelayConfig,
    onApplyConfig: (RelayConfig) -> Unit,
    onClearDiskCache: () -> Unit
) {
    val context = LocalContext.current
    var draft by remember(config) { mutableStateOf(config) }
    var uploadLimitText by remember(config.uploadLimitKbps) { mutableStateOf(config.uploadLimitKbps.toString()) }

    val profiles = listOf(
        Triple(CacheProfile.AUTO, stringResource(R.string.profile_auto), stringResource(R.string.profile_auto_desc)),
        Triple(CacheProfile.ECO, stringResource(R.string.profile_eco), stringResource(R.string.profile_eco_desc)),
        Triple(CacheProfile.BALANCED, stringResource(R.string.profile_balanced), stringResource(R.string.profile_balanced_desc)),
        Triple(CacheProfile.REMUX_4K, stringResource(R.string.profile_remux_4k), stringResource(R.string.profile_remux_4k_desc)),
        Triple(CacheProfile.CUSTOM, stringResource(R.string.profile_custom), stringResource(R.string.profile_custom_desc))
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.tab_profiles),
            style = MaterialTheme.typography.headlineMedium
        )

        // Profile cards
        profiles.forEach { (profile, title, desc) ->
            val selected = draft.cacheProfile == profile
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { draft = draft.copy(cacheProfile = profile) },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) RelayColors.CyanContainer else RelayColors.Surface
                ),
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) RelayColors.CyanPrimary else RelayColors.Border
                )
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (selected) RelayColors.CyanPrimary else RelayColors.TextPrimary
                        )
                        if (profile == CacheProfile.AUTO) {
                            Text(
                                text = stringResource(R.string.profile_auto_badge),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) RelayColors.CyanPrimary else RelayColors.TextSecondary
                            )
                        } else if (profile != CacheProfile.CUSTOM) {
                            Text(
                                text = "${profile.cacheMb} MB",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) RelayColors.CyanPrimary else RelayColors.TextSecondary
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(text = desc, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (draft.cacheProfile == CacheProfile.CUSTOM) {
            RelayCard {
                Text(
                    stringResource(R.string.label_cache_size_mb, draft.customCacheMb),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = draft.customCacheMb.toFloat(),
                    onValueChange = { draft = draft.copy(customCacheMb = (it.toInt() / 16) * 16) },
                    valueRange = 64f..768f,
                    colors = SliderDefaults.colors(thumbColor = RelayColors.CyanPrimary, activeTrackColor = RelayColors.CyanPrimary)
                )

                Text(
                    stringResource(R.string.label_read_ahead, draft.customReadAheadPct),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = draft.customReadAheadPct.toFloat(),
                    onValueChange = { draft = draft.copy(customReadAheadPct = it.toInt()) },
                    valueRange = 50f..100f,
                    colors = SliderDefaults.colors(thumbColor = RelayColors.CyanPrimary, activeTrackColor = RelayColors.CyanPrimary)
                )

                Text(
                    stringResource(R.string.label_preload, draft.customPreloadPct),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = draft.customPreloadPct.toFloat(),
                    onValueChange = { draft = draft.copy(customPreloadPct = it.toInt()) },
                    valueRange = 5f..90f,
                    colors = SliderDefaults.colors(thumbColor = RelayColors.CyanPrimary, activeTrackColor = RelayColors.CyanPrimary)
                )

                Text(
                    stringResource(R.string.label_connections, draft.customConnectionsLimit),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = draft.customConnectionsLimit.toFloat(),
                    onValueChange = { draft = draft.copy(customConnectionsLimit = it.toInt()) },
                    valueRange = 10f..100f,
                    colors = SliderDefaults.colors(thumbColor = RelayColors.CyanPrimary, activeTrackColor = RelayColors.CyanPrimary)
                )
            }
        }

        // Advanced toggles
        RelayCard {
            ToggleRow(
                title = stringResource(R.string.label_thermal_auto_throttle),
                subtitle = stringResource(R.string.label_thermal_auto_throttle_desc),
                checked = draft.thermalAutoThrottle,
                onCheckedChange = { draft = draft.copy(thermalAutoThrottle = it) }
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                title = stringResource(R.string.label_disk_cache),
                subtitle = stringResource(R.string.label_disk_cache_desc),
                checked = draft.useDiskCache,
                onCheckedChange = { draft = draft.copy(useDiskCache = it) }
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                title = stringResource(R.string.label_remove_on_drop),
                subtitle = null,
                checked = draft.removeCacheOnDrop,
                onCheckedChange = { draft = draft.copy(removeCacheOnDrop = it) }
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                title = stringResource(R.string.label_mobile_guard),
                subtitle = stringResource(R.string.label_mobile_guard_desc),
                checked = draft.blockOnMobileData,
                onCheckedChange = { draft = draft.copy(blockOnMobileData = it) }
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                title = stringResource(R.string.label_enable_mdns),
                subtitle = stringResource(R.string.label_enable_mdns_desc),
                checked = draft.enableMdnsDiscovery,
                onCheckedChange = { draft = draft.copy(enableMdnsDiscovery = it) }
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                title = stringResource(R.string.label_enable_upload),
                subtitle = null,
                checked = draft.enableUpload,
                onCheckedChange = { draft = draft.copy(enableUpload = it) }
            )
            if (draft.enableUpload) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = uploadLimitText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(7)
                        uploadLimitText = digits
                        draft = draft.copy(uploadLimitKbps = digits.toIntOrNull() ?: 0)
                    },
                    label = { Text(stringResource(R.string.label_upload_limit)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.label_idle_timeout), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    0 to stringResource(R.string.idle_off),
                    15 to stringResource(R.string.idle_15m),
                    30 to stringResource(R.string.idle_30m),
                    60 to stringResource(R.string.idle_60m)
                ).forEach { (minutes, label) ->
                    FilterChip(
                        selected = draft.idleShutdownMinutes == minutes,
                        onClick = { draft = draft.copy(idleShutdownMinutes = minutes) },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = RelayColors.CyanContainer,
                            selectedLabelColor = RelayColors.CyanPrimary
                        )
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    onClearDiskCache()
                    Toast.makeText(context, context.getString(R.string.msg_cache_cleared), Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(stringResource(R.string.btn_clear_disk_cache), color = RelayColors.TextPrimary)
            }
            Button(
                onClick = {
                    onApplyConfig(draft)
                    Toast.makeText(context, context.getString(R.string.msg_profile_saved), Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = RelayColors.CyanPrimary,
                    contentColor = RelayColors.Background
                )
            ) {
                Text(stringResource(R.string.btn_apply_profile), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(text = subtitle, style = MaterialTheme.typography.bodySmall)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = RelayColors.Background,
                checkedTrackColor = RelayColors.CyanPrimary
            )
        )
    }
}
