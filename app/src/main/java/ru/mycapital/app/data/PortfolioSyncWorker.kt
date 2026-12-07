package ru.mycapital.app.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class PortfolioSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!PortfolioSyncTokenStore.isEnabled(applicationContext)) return Result.success()
        return try {
            val token = PortfolioSyncTokenStore.readToken(applicationContext)
                ?: return Result.success()
            val dao = PortfolioDatabase.getInstance(applicationContext).portfolioDao()
            val version = applicationContext.packageManager
                .getPackageInfo(applicationContext.packageName, 0).versionName ?: "unknown"
            val snapshot = PortfolioSyncSnapshotBuilder.build(dao, version)
            PortfolioSyncApi.upload(token, snapshot)
            PortfolioSyncTokenStore.setLastSuccessAt(applicationContext, System.currentTimeMillis())
            Result.success()
        } catch (_: IllegalArgumentException) {
            Result.failure()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
