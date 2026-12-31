package com.takaisaisei.pixelims.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.takaisaisei.pixelims.data.SettingsRepository
import com.takaisaisei.pixelims.system.WirelessDebugging.recover
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Recovers wireless debugging when its `adbd` daemon fails to start after a reboot.
 *
 * On some Pixels, `persist.adb.tls_server.enable` stays `1` across reboots but `adbd` remains
 * stopped, so `AdbDebuggingManager` never publishes a connect port.
 * Manually toggling wireless debugging fixes it; [recover] does the same thing by
 * rewriting the `adb_wifi_enabled` global setting, which re-runs the framework enable path.
 */
object WirelessDebugging {

    fun canToggle(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED

    fun isEnabled(context: Context): Boolean =
        Settings.Global.getInt(context.applicationContext.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    /**
     * Runs [block] with wireless debugging on, turning it off again afterwards if it was off.
     * [block] receives false when it could not be turned on: the permission is missing, or the
     * system reverted the setting because the user has not allowed debugging on this Wi-Fi network.
     */
    suspend fun <T> withTemporarilyEnabled(
        context: Context,
        block: suspend (available: Boolean) -> T,
    ): T {
        if (isEnabled(context)) return block(true)
        if (!canToggle(context)) return block(false)
        // Persisted first, so [cleanUp] can turn it off if the process dies halfway.
        SettingsRepository(context).wirelessDebuggingForced = true
        try {
            write(context, true)
            delay(SETTLE_DELAY_MS.milliseconds)
            return block(isEnabled(context))
        } finally {
            withContext(NonCancellable) { cleanUp(context) }
        }
    }

    /** Turns wireless debugging off if [withTemporarilyEnabled] left it on. */
    fun cleanUp(context: Context) {
        val settings = SettingsRepository(context)
        if (!settings.wirelessDebuggingForced) return
        if (isEnabled(context)) write(context, false)
        settings.wirelessDebuggingForced = false
    }

    private fun write(context: Context, enabled: Boolean) {
        runCatching {
            Settings.Global.putInt(
                context.applicationContext.contentResolver, ADB_WIFI_ENABLED, if (enabled) 1 else 0
            )
        }.onSuccess { Log.d(TAG, "Set $ADB_WIFI_ENABLED to $enabled") }
            .onFailure { Log.e(TAG, "Failed to write $ADB_WIFI_ENABLED", it) }
    }

    suspend fun recover(context: Context): Boolean {
        if (!canToggle(context)) {
            Log.d(TAG, "WRITE_SECURE_SETTINGS not granted; cannot recover wireless debugging")
            return false
        }
        if (!isEnabled(context)) {
            Log.d(TAG, "Wireless debugging disabled by the user; not forcing it on")
            return false
        }
        val resolver = context.applicationContext.contentResolver
        return runCatching {
            Settings.Global.putInt(resolver, ADB_WIFI_ENABLED, 0)
            delay(TOGGLE_DELAY_MS.milliseconds)
            Settings.Global.putInt(resolver, ADB_WIFI_ENABLED, 1)
            Log.d(TAG, "Toggled $ADB_WIFI_ENABLED to restart wireless adbd")
            true
        }.onFailure { Log.e(TAG, "Failed to toggle $ADB_WIFI_ENABLED", it) }.getOrDefault(false)
    }

    private const val TAG = "WirelessDebugging"

    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val SETTLE_DELAY_MS = 2_000L
    private const val TOGGLE_DELAY_MS = 1_000L
}
