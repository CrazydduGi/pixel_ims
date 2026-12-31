package com.takaisaisei.pixelims.boot

import android.content.Context
import android.util.Log
import com.takaisaisei.pixelims.adb.AdbController
import com.takaisaisei.pixelims.adb.AdbDiscovery
import com.takaisaisei.pixelims.adb.AdbEndpoint
import com.takaisaisei.pixelims.data.SettingsRepository
import com.takaisaisei.pixelims.domain.BrokerContract
import com.takaisaisei.pixelims.system.ConnectivityMonitor
import com.takaisaisei.pixelims.system.WirelessDebugging
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Re-applies the "Apply on boot" slots that have not been written since the last reboot, turning
 * wireless debugging on just for the run if needed. Shared by [ReapplyWorker] and the UI, and only
 * for the attached apply mode: a detached run kills the process before it can clean up.
 */
class BootApplier(context: Context) {

    enum class Outcome { NOTHING_TO_DO, APPLIED, NO_WIFI, DEBUGGING_UNAVAILABLE, NOT_PAIRED, FAILED }

    private val appContext = context.applicationContext
    private val settings = SettingsRepository(appContext)
    private val connectivity = ConnectivityMonitor(appContext)
    private val discovery = AdbDiscovery(appContext)
    private val adb = AdbController(appContext)

    fun hasPending(): Boolean = settings.pendingBootSlots().isNotEmpty()

    /** [onApplied] runs with the connect port while wireless debugging is still on. */
    suspend fun applyPending(notify: Boolean, onApplied: suspend (Int) -> Unit = {}): Outcome =
        mutex.withLock {
            WirelessDebugging.cleanUp(appContext)
            when {
                !hasPending() -> Outcome.NOTHING_TO_DO
                !connectivity.isWifiConnected() -> Outcome.NO_WIFI
                else -> WirelessDebugging.withTemporarilyEnabled(appContext) { available ->
                    if (available) connectAndApply(notify, onApplied)
                    else Outcome.DEBUGGING_UNAVAILABLE
                }
            }.also { Log.d(TAG, "Boot apply: $it") }
        }

    private suspend fun connectAndApply(notify: Boolean, onApplied: suspend (Int) -> Unit): Outcome {
        var rejected = false
        var port = findPort { rejected = true }
        // On some devices adbd stays stopped after boot although the setting is on.
        if (port == null && !rejected && WirelessDebugging.recover(appContext)) {
            port = findPort { rejected = true }
        }
        if (port == null) {
            Log.d(TAG, "No usable connect endpoint within window (rejected=$rejected)")
            // Android forgets a debugging key that has not connected for 7 days.
            return if (rejected) Outcome.NOT_PAIRED else Outcome.FAILED
        }
        adb.runApply(port, BrokerContract.SLOT_ALL_BOOT, clear = false, notify = notify)
            .onFailure { Log.e(TAG, "Boot apply failed", it) }
        // The broker records each slot it wrote; `am instrument` succeeds even when it wrote none
        // (for example because the SIM is not loaded yet).
        if (hasPending()) return Outcome.FAILED
        onApplied(port)
        return Outcome.APPLIED
    }

    /** mDNS can also report stale ports or other devices, so take the first one that accepts us. */
    private suspend fun findPort(onRejected: () -> Unit): Int? =
        withTimeoutOrNull(DISCOVERY_WINDOW_MS.milliseconds) {
            discovery.discover().filterIsInstance<AdbEndpoint.Connect>()
                .first { endpoint ->
                    adb.isAuthorized(endpoint.port).also { if (!it) onRejected() }
                }.port
        }

    private companion object {
        const val TAG = "BootApplier"
        const val DISCOVERY_WINDOW_MS = 15_000L
        val mutex = Mutex()
    }
}
