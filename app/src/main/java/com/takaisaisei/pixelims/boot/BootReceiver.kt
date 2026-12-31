package com.takaisaisei.pixelims.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.takaisaisei.pixelims.data.SettingsRepository
import java.util.concurrent.TimeUnit

/**
 * Enqueues [ReapplyWorker] after a reboot, but only when the user has opted at least one SIM into
 * "Apply on boot" - otherwise there is nothing to do, and we stay completely idle.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (SettingsRepository(context).bootSlots().isEmpty()) return

        // Wireless debugging only works on Wi-Fi, so wait for it rather than for any network.
        val wifi = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val request = OneTimeWorkRequestBuilder<ReapplyWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkRequest(wifi, NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()

        // Replace work left from an earlier boot, which may be waiting out a long backoff.
        WorkManager.getInstance(context)
            .enqueueUniqueWork(ReapplyWorker.WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}
