package ru.mycapital.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

internal object PortfolioSyncScheduler {
    private const val LEGACY_PERIODIC_NAME = "mycapital-portfolio-sync-daily"
    private const val LEGACY_DELAYED_NAME = "mycapital-portfolio-sync-now"
    private const val MANUAL_NAME = "mycapital-portfolio-sync-manual"

    private fun networkConstraints() = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun enqueueNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<PortfolioSyncWorker>()
            .setConstraints(networkConstraints())
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            MANUAL_NAME, ExistingWorkPolicy.REPLACE, request
        )
    }

    /**
     * Removes automatic work scheduled by earlier app versions.
     * Manual sync uses a separate unique-work name and remains user-triggered only.
     */
    fun cancelAutomatic(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(LEGACY_PERIODIC_NAME)
        WorkManager.getInstance(context).cancelUniqueWork(LEGACY_DELAYED_NAME)
    }

    fun cancel(context: Context) {
        cancelAutomatic(context)
        WorkManager.getInstance(context).cancelUniqueWork(MANUAL_NAME)
    }
}
