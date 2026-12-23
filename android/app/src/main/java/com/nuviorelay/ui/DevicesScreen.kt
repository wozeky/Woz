package com.nuviorelay.ui

import android.widget.Toast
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuviorelay.R
import com.nuviorelay.core.ActivePinState
import com.nuviorelay.core.PairedTvDevice
import com.nuviorelay.core.PendingPairRequest
import com.nuviorelay.ui.theme.RelayColors
import kotlinx.coroutines.delay

@Composable
fun DevicesScreen(
    deviceId: String,
    deviceName: String,
    pinState: ActivePinState,
    pendingRequests: List<PendingPairRequest>,
    pairedDevices: List<PairedTvDevice>,
    onSaveDeviceName: (String) -> Unit,
    onGeneratePin: () -> Unit,
    onPrunePendingRequests: () -> Unit,
    onApproveRequest: (String) -> Unit,
    onRejectRequest: (String) -> Unit,
    onRevokeDevice: (String) -> Unit
) {
    val context = LocalContext.current
    var deviceNameDraft by remember(deviceName) { mutableStateOf(deviceName) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Auto-generate PIN once on opening Devices tab if none is active and not locked out
    LaunchedEffect(Unit) {
        onPrunePendingRequests()
        val now = System.currentTimeMillis()
        val isLocked = pinState.lockedUntilMs > now
        val hasActivePin = pinState.pin != null && pinState.expiresAtMs > now
        if (!isLocked && !hasActivePin) {
            onGeneratePin()
        }
    }

    LaunchedEffect(pinState.expiresAtMs, pinState.lockedUntilMs, pendingRequests.size) {
        while (true) {
            nowMs = System.currentTimeMillis()
            onPrunePendingRequests()
            val hasPinOrLock = pinState.expiresAtMs > nowMs || pinState.lockedUntilMs > nowMs
            if (!hasPinOrLock && pendingRequests.isEmpty()) break
            delay(1_000L)
        }
    }

    val lockedRemainingSec = ((pinState.lockedUntilMs - nowMs) / 1000L).coerceAtLeast(0L)
    val pinRemainingSec = ((pinState.expiresAtMs - nowMs) / 1000L).coerceAtLeast(0L)
    val activePin = if (pinState.pin != null && pinRemainingSec > 0L) pinState.pin else null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.tab_devices),
            style = MaterialTheme.typography.headlineMedium
        )
        Text(
            text = stringResource(R.string.label_device_id, deviceId.take(12)),
            style = MaterialTheme.typography.labelSmall
        )

        // Editable Phone Name card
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
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RelayColors.CyanContainer,
                        contentColor = RelayColors.CyanPrimary
                    )
                ) {
                    Text(stringResource(R.string.btn_save))
                }
            }
        }

        // PIN Pairing card
        RelayCard(borderColor = RelayColors.CyanPrimary.copy(alpha = 0.45f)) {
            Text(stringResource(R.string.section_pairing_pin), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.pairing_pin_desc), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(14.dp))

            if (lockedRemainingSec > 0L) {
                Text(
                    text = stringResource(R.string.label_pin_locked, lockedRemainingSec),
                    style = MaterialTheme.typography.bodyMedium,
                    color = RelayColors.Error
                )
            } else if (activePin != null) {
                Text(
                    text = activePin.chunked(3).joinToString(" "),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 36.sp,
                        letterSpacing = 6.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = RelayColors.CyanPrimary
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.label_pin_expires, pinRemainingSec),
                    style = MaterialTheme.typography.bodySmall,
                    color = RelayColors.TextSecondary
                )
            }

            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onGeneratePin,
                enabled = lockedRemainingSec == 0L,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = RelayColors.CyanPrimary,
                    contentColor = RelayColors.Background
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.btn_generate_pin), fontWeight = FontWeight.Bold)
            }
        }

        // Pending TV Requests
        Text(stringResource(R.string.section_pending_requests), style = MaterialTheme.typography.titleMedium)
        if (pendingRequests.isEmpty()) {
            RelayCard {
                Text(stringResource(R.string.no_pending_requests), style = MaterialTheme.typography.bodySmall)
            }
        } else {
            pendingRequests.forEach { req ->
                RelayCard(borderColor = RelayColors.Warning.copy(alpha = 0.6f)) {
                    Text(req.tvName, style = MaterialTheme.typography.titleMedium)
                    Text("${req.remoteIp} · ${req.tvId.take(12)}", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { onRejectRequest(req.requestId) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(stringResource(R.string.btn_reject), color = RelayColors.Error)
                        }
                        Button(
                            onClick = { onApproveRequest(req.requestId) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = RelayColors.Success,
                                contentColor = RelayColors.Background
                            )
                        ) {
                            Text(stringResource(R.string.btn_approve), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Paired TVs
        Text(stringResource(R.string.section_paired_tvs), style = MaterialTheme.typography.titleMedium)
        if (pairedDevices.isEmpty()) {
            RelayCard {
                Text(stringResource(R.string.no_paired_tvs), style = MaterialTheme.typography.bodySmall)
            }
        } else {
            pairedDevices.forEach { tv ->
                RelayCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tv.tvName, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = stringResource(R.string.label_fingerprint, tv.fingerprint()),
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                text = stringResource(R.string.label_paired_at, RelayFormat.timestamp(tv.pairedAtMs)),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = stringResource(R.string.label_last_seen, RelayFormat.timestamp(tv.lastSeenAtMs)),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        OutlinedButton(
                            onClick = { onRevokeDevice(tv.tvId) },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(stringResource(R.string.btn_revoke), color = RelayColors.Error)
                        }
                    }
                }
            }
        }
    }
}
