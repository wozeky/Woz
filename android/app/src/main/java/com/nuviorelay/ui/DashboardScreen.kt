package com.nuviorelay.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nuviorelay.R
import com.nuviorelay.RelayServiceState
import com.nuviorelay.core.LiveMetrics
import com.nuviorelay.core.NetworkState
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.ui.theme.RelayColors
import java.util.Locale

@Composable
fun DashboardScreen(
    serviceState: RelayServiceState,
    metrics: LiveMetrics,
    networkState: NetworkState,
    config: RelayConfig,
    needsNotificationPermission: Boolean,
    onRequestNotificationPermission: () -> Unit,
    onToggleRelay: () -> Unit,
    onSaveDeviceName: (String) -> Unit,
    onChangeLanguage: (String) -> Unit
) {
    val context = LocalContext.current
    val isRunning = serviceState == RelayServiceState.RUNNING
    val isStarting = serviceState == RelayServiceState.STARTING
    val isMobileBlocked = config.blockOnMobileData && (
        (networkState.isDefaultCellular && !networkState.isDefaultWifiOrEthernet) ||
            (networkState.isCellular && !networkState.isWifiOrEthernet)
        )
    var deviceNameDraft by remember(config.deviceName) { mutableStateOf(config.deviceName) }

    val (statusLabel, statusColor, statusBg) = when (serviceState) {
        RelayServiceState.RUNNING -> Triple(stringResource(R.string.status_running), RelayColors.Success, RelayColors.SuccessContainer)
        RelayServiceState.STARTING -> Triple(stringResource(R.string.status_starting), RelayColors.CyanPrimary, RelayColors.CyanContainer)
        RelayServiceState.ERROR -> Triple(stringResource(R.string.status_error), RelayColors.Error, RelayColors.ErrorContainer)
        RelayServiceState.STOPPED -> Triple(stringResource(R.string.status_stopped), RelayColors.TextSecondary, RelayColors.SurfaceVariant)
    }

    val lanAddress = networkState.lanIpv4?.let { "http://$it:${config.gatewayPort}" }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = RelayColors.TextPrimary
                )
                Text(
                    text = config.deviceName,
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.TextSecondary
                )
            }
            StatusBadge(text = statusLabel, color = statusColor, backgroundColor = statusBg)
        }

        if (needsNotificationPermission) {
            RelayCard(
                containerColor = RelayColors.WarningContainer,
                borderColor = RelayColors.Warning.copy(alpha = 0.5f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.label_notification_permission),
                        style = MaterialTheme.typography.bodySmall,
                        color = RelayColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onRequestNotificationPermission) {
                        Text(stringResource(R.string.btn_grant_permission), color = RelayColors.Warning)
                    }
                }
            }
        }

        if (!metrics.batteryOptimizationExempt) {
            RelayCard(
                containerColor = RelayColors.WarningContainer,
                borderColor = RelayColors.Warning.copy(alpha = 0.5f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Warning, contentDescription = null, tint = RelayColors.Warning)
                    Text(
                        text = stringResource(R.string.label_battery_restricted_banner),
                        style = MaterialTheme.typography.bodySmall,
                        color = RelayColors.TextPrimary
                    )
                }
            }
        }

        if (isMobileBlocked) {
            RelayCard(
                containerColor = RelayColors.ErrorContainer,
                borderColor = RelayColors.Error.copy(alpha = 0.6f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Warning, contentDescription = null, tint = RelayColors.Error)
                    Text(
                        text = stringResource(R.string.label_mobile_data_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = RelayColors.TextPrimary
                    )
                }
            }
        }

        // Hero control card
        RelayCard(
            borderColor = if (isRunning) RelayColors.CyanPrimary.copy(alpha = 0.55f) else RelayColors.Border
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Wifi,
                            contentDescription = null,
                            tint = if (lanAddress != null) RelayColors.CyanPrimary else RelayColors.TextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.label_lan_address),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = lanAddress ?: stringResource(R.string.label_no_lan),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = if (lanAddress != null) FontFamily.Monospace else FontFamily.Default,
                            fontWeight = FontWeight.Bold
                        ),
                        color = if (lanAddress != null) RelayColors.CyanPrimary else RelayColors.TextSecondary
                    )
                }
                if (lanAddress != null) {
                    IconButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Nuvio Relay URL", lanAddress))
                        Toast.makeText(context, context.getString(R.string.msg_copied), Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.btn_copy), tint = RelayColors.CyanSecondary)
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Button(
                onClick = onToggleRelay,
                enabled = isRunning || isStarting || !isMobileBlocked,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRunning || isStarting) RelayColors.Error else RelayColors.CyanPrimary,
                    contentColor = if (isRunning || isStarting) RelayColors.TextPrimary else RelayColors.Background
                )
            ) {
                Icon(
                    imageVector = if (isRunning || isStarting) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isRunning || isStarting) stringResource(R.string.btn_stop_relay) else stringResource(R.string.btn_start_relay),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }

            if (isRunning && metrics.idleRemainingSec >= 0L) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.label_idle_remaining, RelayFormat.durationSec(metrics.idleRemainingSec)),
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.TextSecondary
                )
            }

            if (!metrics.lastError.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = metrics.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.Error
                )
            }
        }

        // Metrics Grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MetricTile(
                label = stringResource(R.string.label_download),
                value = RelayFormat.speedBps(metrics.downloadBps),
                accent = RelayColors.CyanPrimary,
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = stringResource(R.string.label_upload),
                value = RelayFormat.speedBps(metrics.uploadBps),
                accent = RelayColors.CyanSecondary,
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MetricTile(
                label = stringResource(R.string.label_peers_seeds),
                value = "${metrics.connectedSeeders} / ${metrics.activePeers}",
                subtitle = stringResource(R.string.label_total_peers, metrics.totalPeers),
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = stringResource(R.string.label_active_streams),
                value = metrics.activeStreams.toString(),
                subtitle = "${stringResource(R.string.label_lan_throughput)}: ${RelayFormat.speedBps(metrics.lanSpeedBps)}",
                accent = if (metrics.activeStreams > 0) RelayColors.Success else RelayColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        // RAM Cache fill bar
        RelayCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.label_cache_fill), style = MaterialTheme.typography.labelMedium)
                Text(
                    text = "${RelayFormat.bytes(metrics.cacheUsedBytes)} / ${RelayFormat.bytes(if (metrics.cacheCapacityBytes > 0L) metrics.cacheCapacityBytes else config.resolve().cacheBytes)} (${String.format(Locale.US, "%.0f", metrics.cacheFillPct)}%)",
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.CyanPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (metrics.cacheFillPct / 100.0).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = RelayColors.CyanPrimary,
                trackColor = RelayColors.SurfaceVariant
            )
            if (metrics.activeStreams > 0) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(
                            R.string.label_buffer_runway,
                            String.format(Locale.US, "%.1f", metrics.runwaySec)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = RelayColors.TextSecondary
                    )
                    Text(
                        text = if (metrics.predictedStallSec in 0.0..20.0) {
                            stringResource(R.string.label_stall_eta, String.format(Locale.US, "%.0f", metrics.predictedStallSec))
                        } else {
                            metrics.rootCause.replace('_', ' ')
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (metrics.rootCause == "HEALTHY") RelayColors.Success else RelayColors.Warning
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val thermalLabel = when (metrics.thermalStatus) {
                "LIGHT" -> stringResource(R.string.label_thermal_light)
                "MODERATE" -> stringResource(R.string.label_thermal_moderate)
                "SEVERE" -> stringResource(R.string.label_thermal_severe)
                "CRITICAL", "EMERGENCY", "SHUTDOWN" -> stringResource(R.string.label_thermal_critical)
                else -> stringResource(R.string.label_thermal_ok)
            }
            val tempAccent = when (metrics.thermalStatus) {
                "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN" -> RelayColors.Error
                "MODERATE" -> RelayColors.Warning
                else -> RelayColors.Success
            }
            MetricTile(
                label = stringResource(R.string.label_temperature),
                value = if (metrics.temperatureC > 0f) String.format(Locale.US, "%.1f °C", metrics.temperatureC) else "—",
                subtitle = thermalLabel,
                accent = tempAccent,
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = stringResource(R.string.label_uptime),
                value = RelayFormat.durationSec(metrics.uptimeSec),
                subtitle = if (metrics.engineReady) {
                    stringResource(R.string.label_engine_ready, config.enginePort)
                } else {
                    stringResource(R.string.label_engine_offline)
                },
                modifier = Modifier.weight(1f)
            )
        }

        // Device Name + Language Switcher
        RelayCard {
            Text(stringResource(R.string.label_device_name), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = deviceNameDraft,
                    onValueChange = { deviceNameDraft = it.take(48) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = MaterialTheme.typography.bodyMedium
                )
                Button(
                    onClick = {
                        onSaveDeviceName(deviceNameDraft)
                        Toast.makeText(context, context.getString(R.string.msg_device_name_saved), Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = RelayColors.CyanContainer, contentColor = RelayColors.CyanPrimary)
                ) {
                    Text(stringResource(R.string.btn_save))
                }
            }

            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.label_language), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "system" to stringResource(R.string.lang_system),
                    "tr" to stringResource(R.string.lang_tr),
                    "en" to stringResource(R.string.lang_en)
                ).forEach { (code, label) ->
                    FilterChip(
                        selected = config.languageOverride == code,
                        onClick = { onChangeLanguage(code) },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = RelayColors.CyanContainer,
                            selectedLabelColor = RelayColors.CyanPrimary
                        )
                    )
                }
            }
        }
    }
}
