package com.nuviorelay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.nuviorelay.ui.NuvioRelayRoot
import com.nuviorelay.ui.theme.NuvioRelayTheme
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val needsNotificationPermission = mutableStateOf(false)

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshNotificationPermissionState()
        }

    override fun attachBaseContext(newBase: Context) {
        val prefs = newBase.getSharedPreferences("nuvio_relay_config", Context.MODE_PRIVATE)
        val lang = prefs.getString("language_override", "system") ?: "system"
        if (lang == "tr" || lang == "en") {
            val locale = Locale.forLanguageTag(lang)
            Locale.setDefault(locale)
            val cfg = Configuration(newBase.resources.configuration)
            cfg.setLocale(locale)
            super.attachBaseContext(newBase.createConfigurationContext(cfg))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshNotificationPermissionState()

        val app = application as RelayApp
        setContent {
            NuvioRelayTheme {
                NuvioRelayRoot(
                    app = app,
                    needsNotificationPermission = needsNotificationPermission.value,
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onLanguageChanged = {
                        recreate()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationPermissionState()
        (application as RelayApp).apply {
            networkGuard.refresh()
            diagnostics.refreshDeviceStats()
        }
    }

    private fun refreshNotificationPermissionState() {
        needsNotificationPermission.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        } else {
            false
        }
    }
}
