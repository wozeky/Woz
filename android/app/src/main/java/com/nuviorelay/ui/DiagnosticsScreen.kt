package com.nuviorelay.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.nuviorelay.R
import com.nuviorelay.core.LiveMetrics
import com.nuviorelay.core.LogEntry
import com.nuviorelay.ui.theme.RelayColors
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticsScreen(
    metrics: LiveMetrics,
    logsFlow: StateFlow<List<LogEntry>>,
    onExportReport: suspend (format: String) -> File?,
    onClearLogs: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs by logsFlow.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.tab_diagnostics),
            style = MaterialTheme.typography.headlineMedium
        )

        // Root-cause summary card
        val causeColor = when (metrics.rootCause) {
            "HEALTHY" -> RelayColors.Success
            "ENGINE_UNRESPONSIVE", "PHONE_THERMAL_THROTTLE" -> RelayColors.Error
            else -> RelayColors.Warning
        }
        val causeBg = when (metrics.rootCause) {
            "HEALTHY" -> RelayColors.SuccessContainer
            "ENGINE_UNRESPONSIVE", "PHONE_THERMAL_THROTTLE" -> RelayColors.ErrorContainer
            else -> RelayColors.WarningContainer
        }
        RelayCard(borderColor = causeColor.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(stringResource(R.string.section_root_cause), style = MaterialTheme.typography.titleMedium)
                StatusBadge(
                    text = "${metrics.rootCauseConfidence}%",
                    color = causeColor,
                    backgroundColor = causeBg
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = metrics.rootCause.replace('_', ' '),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                color = causeColor
            )
            if (metrics.rootCauseDetail.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(text = metrics.rootCauseDetail, style = MaterialTheme.typography.bodySmall)
            }
            if (metrics.activeStreams > 0) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        R.string.label_runway_summary,
                        String.format(Locale.US, "%.1f", metrics.runwaySec),
                        String.format(Locale.US, "%.0f", metrics.upstreamWaitAvgMs),
                        String.format(Locale.US, "%.0f", metrics.downstreamWaitAvgMs)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.TextSecondary
                )
            }
        }

        // Infinix / XOS Android 16 Battery Guide
        RelayCard(borderColor = RelayColors.CyanPrimary.copy(alpha = 0.35f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    stringResource(R.string.section_battery_guide),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                StatusBadge(
                    text = if (metrics.batteryOptimizationExempt) {
                        stringResource(R.string.label_battery_exempt_ok)
                    } else {
                        stringResource(R.string.label_battery_exempt_missing)
                    },
                    color = if (metrics.batteryOptimizationExempt) RelayColors.Success else RelayColors.Warning,
                    backgroundColor = if (metrics.batteryOptimizationExempt) RelayColors.SuccessContainer else RelayColors.WarningContainer
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.battery_step_1), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.battery_step_2), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.battery_step_3), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.battery_step_4), style = MaterialTheme.typography.bodySmall)
            val lnStatus = com.nuviorelay.core.LocalNetworkPermissionHelper.getStatus(context)
            if (lnStatus != com.nuviorelay.core.LocalNetworkPermissionHelper.LocalNetworkStatus.NOT_REQUIRED_PRE_37) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.label_local_network_status, lnStatus.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (lnStatus == com.nuviorelay.core.LocalNetworkPermissionHelper.LocalNetworkStatus.GRANTED) {
                        RelayColors.Success
                    } else {
                        RelayColors.Warning
                    }
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { openBatteryOptimizationSettings(context) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(stringResource(R.string.btn_ignore_battery), color = RelayColors.CyanPrimary, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { openAppDetailsSettings(context) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(stringResource(R.string.btn_app_settings), color = RelayColors.TextPrimary, maxLines = 1)
                }
            }
        }

        // System Snapshot
        Text(stringResource(R.string.section_system_stats), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            MetricTile(
                label = stringResource(R.string.label_ram_usage),
                value = "${metrics.appRamUsedMb} MB",
                subtitle = stringResource(R.string.label_ram_free, metrics.sysRamAvailMb, metrics.sysRamTotalMb),
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = stringResource(R.string.label_engine_restarts),
                value = metrics.engineRestarts.toString(),
                subtitle = stringResource(R.string.label_sdk_version, Build.VERSION.SDK_INT),
                accent = if (metrics.engineRestarts > 0) RelayColors.Warning else RelayColors.Success,
                modifier = Modifier.weight(1f)
            )
        }

        // Export actions
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    scope.launch {
                        val file = onExportReport("txt")
                        shareExported(context, file, "text/plain")
                    }
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = RelayColors.CyanContainer, contentColor = RelayColors.CyanPrimary)
            ) {
                Text(stringResource(R.string.btn_export_txt), fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Button(
                onClick = {
                    scope.launch {
                        val file = onExportReport("json")
                        shareExported(context, file, "application/json")
                    }
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = RelayColors.CyanContainer, contentColor = RelayColors.CyanPrimary)
            ) {
                Text(stringResource(R.string.btn_export_json), fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = onClearLogs,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(stringResource(R.string.btn_clear_logs), color = RelayColors.TextSecondary)
            }
        }

        // Live redacted logs
        Text(stringResource(R.string.section_live_logs), style = MaterialTheme.typography.titleMedium)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(RelayColors.Surface)
                .padding(12.dp)
        ) {
            if (logs.isEmpty()) {
                Text(stringResource(R.string.no_logs), style = MaterialTheme.typography.bodySmall)
            } else {
                val df = SimpleDateFormat("HH:mm:ss", Locale.US)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    logs.takeLast(80).reversed().forEach { entry ->
                        val color = when (entry.level) {
                            "E" -> RelayColors.Error
                            "W" -> RelayColors.Warning
                            else -> RelayColors.TextSecondary
                        }
                        Text(
                            text = "${df.format(Date(entry.timestampMs))} [${entry.level}/${entry.tag}] ${entry.message}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            ),
                            color = color
                        )
                    }
                }
            }
        }
    }
}

private fun shareExported(context: Context, file: File?, mimeType: String) {
    if (file == null || !file.exists()) {
        Toast.makeText(context, context.getString(R.string.msg_export_error), Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val clipData = ClipData.newRawUri(file.name, uri)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            this.clipData = clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, file.name).apply {
            this.clipData = clipData
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
    } catch (_: Exception) {
        Toast.makeText(context, context.getString(R.string.msg_export_error), Toast.LENGTH_SHORT).show()
    }
}

private fun openBatteryOptimizationSettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            openAppDetailsSettings(context)
        }
    }
}

private fun openAppDetailsSettings(context: Context) {
    try {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    } catch (_: Exception) {
    }
}
