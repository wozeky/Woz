package com.nuviorelay

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.nuviorelay.core.CacheProfile
import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.EncryptedPrefsSecretStorage
import com.nuviorelay.core.NetworkGuard
import com.nuviorelay.core.RelayConfigStore
import com.nuviorelay.core.SecurityManager
import com.nuviorelay.core.StreamHealthEngine
import com.nuviorelay.engine.TorrServerProcessManager
import com.nuviorelay.service.RelayForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class RelayServiceState {
    STOPPED,
    STARTING,
    RUNNING,
    ERROR
}

class RelayApp : Application() {
    lateinit var configStore: RelayConfigStore
        private set
    lateinit var securityManager: SecurityManager
        private set
    lateinit var networkGuard: NetworkGuard
        private set
    lateinit var diagnostics: DiagnosticsCollector
        private set
    lateinit var processManager: TorrServerProcessManager
        private set

    private val _serviceState = MutableStateFlow(RelayServiceState.STOPPED)
    val serviceState: StateFlow<RelayServiceState> = _serviceState.asStateFlow()

    internal fun setServiceState(state: RelayServiceState) {
        _serviceState.value = state
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        configStore = RelayConfigStore(this)
        securityManager = SecurityManager(EncryptedPrefsSecretStorage(this))
        networkGuard = NetworkGuard(this)
        diagnostics = DiagnosticsCollector(this)
        processManager = TorrServerProcessManager(
            context = this,
            diagnostics = diagnostics,
            configProvider = { configStore.current() },
            activeStreamsProvider = { RelayForegroundService.currentActiveStreams() },
            resolvedSettingsProvider = { cfg ->
                if (cfg.cacheProfile == CacheProfile.AUTO) {
                    val m = diagnostics.metrics.value
                    StreamHealthEngine.recommendAutoSettings(
                        availRamMb = m.sysRamAvailMb,
                        estimatedBitrateMbps = 15.0,
                        thermalStatus = m.thermalStatus,
                        baseConfig = cfg,
                        thermalAutoThrottle = cfg.thermalAutoThrottle
                    )
                } else {
                    cfg.resolve()
                }
            }
        )
        networkGuard.startMonitoring()
        diagnostics.info("App", "Nuvio Relay v${BuildConfig.VERSION_NAME} initialized (id=${securityManager.deviceId.take(8)})")
    }

    fun localizedContext(base: Context = this): Context {
        val lang = configStore.current().languageOverride
        val locale = if (lang == "tr" || lang == "en") {
            Locale.forLanguageTag(lang)
        } else {
            Resources.getSystem().configuration.locales[0]
        }
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        return base.createConfigurationContext(cfg)
    }

    companion object {
        @Volatile
        lateinit var instance: RelayApp
            private set
    }
}
