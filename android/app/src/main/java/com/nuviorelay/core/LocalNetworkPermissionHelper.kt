package com.nuviorelay.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.system.ErrnoException
import android.system.OsConstants
import java.util.Locale

/**
 * Forward-compatible readiness helper for Android 17 (API 37+) Local Network Permission
 * (`android.permission.ACCESS_LOCAL_NETWORK`) and battery optimization exemption status.
 *
 * Per official Android 17 documentation, apps targeting SDK <= 36 must NOT declare or
 * request ACCESS_LOCAL_NETWORK at runtime yet; the check activates automatically only
 * once both the OS and targetSdkVersion reach API 37+.
 */
object LocalNetworkPermissionHelper {
    const val ANDROID_17_API = 37
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    enum class LocalNetworkStatus {
        NOT_REQUIRED_PRE_37,
        GRANTED,
        REQUIRED_NOT_GRANTED,
        SOCKET_EPERM_BLOCKED
    }

    fun getStatus(context: Context, lastError: Throwable? = null): LocalNetworkStatus {
        if (lastError != null && isPermissionDeniedSocketError(lastError)) {
            return LocalNetworkStatus.SOCKET_EPERM_BLOCKED
        }
        val targetSdk = try {
            context.applicationInfo.targetSdkVersion
        } catch (_: Exception) {
            0
        }
        if (Build.VERSION.SDK_INT < ANDROID_17_API || targetSdk < ANDROID_17_API) {
            return LocalNetworkStatus.NOT_REQUIRED_PRE_37
        }
        return try {
            val granted = context.checkSelfPermission(PERMISSION_ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) LocalNetworkStatus.GRANTED else LocalNetworkStatus.REQUIRED_NOT_GRANTED
        } catch (_: Exception) {
            LocalNetworkStatus.NOT_REQUIRED_PRE_37
        }
    }

    fun isPermissionDeniedSocketError(error: Throwable): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is ErrnoException && (cur.errno == OsConstants.EPERM || cur.errno == OsConstants.EACCES)) {
                return true
            }
            val msg = cur.message?.lowercase(Locale.US).orEmpty()
            if (msg.contains("eperm") || msg.contains("operation not permitted") || msg.contains("local network")) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            true
        }
    }
}
