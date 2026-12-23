package com.nuviorelay.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.nuviorelay.BuildConfig
import com.nuviorelay.R
import com.nuviorelay.RelayApp
import com.nuviorelay.RelayServiceState
import com.nuviorelay.service.RelayForegroundService
import com.nuviorelay.ui.theme.RelayColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class RelayTab(val labelRes: Int, val icon: ImageVector)

@Composable
fun NuvioRelayRoot(
    app: RelayApp,
    needsNotificationPermission: Boolean,
    onRequestNotificationPermission: () -> Unit,
    onLanguageChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serviceState by app.serviceState.collectAsState()
    val metrics by app.diagnostics.metrics.collectAsState()
    val networkState by app.networkGuard.state.collectAsState()
    val config by app.configStore.config.collectAsState()
    val pinState by app.securityManager.pinState.collectAsState()
    val pendingRequests by app.securityManager.pendingRequests.collectAsState()
    val pairedDevices by app.securityManager.pairedDevices.collectAsState()
    val logs by app.diagnostics.logs.collectAsState()

    val tabs = remember {
        listOf(
            RelayTab(R.string.tab_dashboard, Icons.Rounded.Dashboard),
            RelayTab(R.string.tab_profiles, Icons.Rounded.Tune),
            RelayTab(R.string.tab_devices, Icons.Rounded.Devices),
            RelayTab(R.string.tab_diagnostics, Icons.Rounded.BugReport)
        )
    }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = RelayColors.Background,
        bottomBar = {
            NavigationBar(
                containerColor = RelayColors.Surface,
                contentColor = RelayColors.TextPrimary
            ) {
                tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(stringResource(tab.labelRes)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = RelayColors.CyanPrimary,
                            selectedTextColor = RelayColors.CyanPrimary,
                            indicatorColor = RelayColors.CyanContainer,
                            unselectedIconColor = RelayColors.TextSecondary,
                            unselectedTextColor = RelayColors.TextSecondary
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> DashboardScreen(
                    serviceState = serviceState,
                    metrics = metrics,
                    networkState = networkState,
                    config = config,
                    needsNotificationPermission = needsNotificationPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onToggleRelay = {
                        if (serviceState == RelayServiceState.RUNNING || serviceState == RelayServiceState.STARTING) {
                            RelayForegroundService.stop(context)
                        } else {
                            RelayForegroundService.start(context)
                        }
                    },
                    onSaveDeviceName = { name ->
                        val previousName = app.configStore.current().deviceName
                        val updated = app.configStore.update { it.copy(deviceName = name) }
                        if (updated.deviceName != previousName) {
                            RelayForegroundService.updateDeviceName()
                        }
                    },
                    onChangeLanguage = { lang ->
                        if (config.languageOverride != lang) {
                            app.configStore.update { it.copy(languageOverride = lang) }
                            onLanguageChanged()
                        }
                    }
                )
                1 -> ProfilesScreen(
                    config = config,
                    onApplyConfig = { updated ->
                        val previousResolved = app.configStore.current().resolve()
                        val saved = app.configStore.set(updated)
                        if (saved.resolve() != previousResolved) {
                            RelayForegroundService.applyConfig(context)
                        }
                    },
                    onClearDiskCache = {
                        scope.launch(Dispatchers.IO) {
                            app.processManager.clearDiskCache()
                        }
                    }
                )
                2 -> DevicesScreen(
                    deviceId = app.securityManager.deviceId,
                    deviceName = config.deviceName,
                    pinState = pinState,
                    pendingRequests = pendingRequests,
                    pairedDevices = pairedDevices,
                    onSaveDeviceName = { name ->
                        val previousName = app.configStore.current().deviceName
                        val updated = app.configStore.update { it.copy(deviceName = name) }
                        if (updated.deviceName != previousName) {
                            RelayForegroundService.updateDeviceName()
                        }
                    },
                    onGeneratePin = { app.securityManager.generatePin() },
                    onPrunePendingRequests = { app.securityManager.pruneExpiredPendingRequests() },
                    onApproveRequest = { reqId -> app.securityManager.approvePendingRequest(reqId) },
                    onRejectRequest = { reqId -> app.securityManager.rejectPendingRequest(reqId) },
                    onRevokeDevice = { tvId -> app.securityManager.revokeDevice(tvId) }
                )
                3 -> DiagnosticsScreen(
                    metrics = metrics,
                    logs = logs,
                    onExportReport = { format ->
                        withContext(Dispatchers.IO) {
                            try {
                                app.diagnostics.exportReportFile(
                                    format = format,
                                    deviceId = app.securityManager.deviceId,
                                    deviceName = config.deviceName,
                                    config = config,
                                    appVersion = BuildConfig.VERSION_NAME
                                )
                            } catch (_: Exception) {
                                null
                            }
                        }
                    },
                    onClearLogs = { app.diagnostics.clearLogs() }
                )
            }
        }
    }
}
