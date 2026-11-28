package com.example.data.remote

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.AioTunnelApplication
import com.example.core.logger.AppLogger
import java.util.concurrent.TimeUnit

class CatalogSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? AioTunnelApplication ?: return Result.success()
        val res = app.catalogSyncRepository.syncCatalog(forceNetworkCheck = true)
        return res.fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is CatalogSyncOutcome.Updated ->
                        AppLogger.info(TAG, "Sync periódico: catálogo v${outcome.catalogVersion} (${outcome.importedCount} servidores)")
                    is CatalogSyncOutcome.NotModified ->
                        AppLogger.info(TAG, "Sync periódico: catálogo al día (304)")
                }
                Result.success()
            },
            onFailure = { err ->
                AppLogger.warn(TAG, "Sync periódico fallido: ${err.message}")
                Result.retry()
            }
        )
    }

    companion object {
        private const val TAG = "CatalogSyncWorker"
        private const val UNIQUE_WORK_NAME = "aio_catalog_periodic_sync"

        fun schedulePeriodicSync(context: Context) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val request = PeriodicWorkRequestBuilder<CatalogSyncWorker>(12, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .build()

                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }
        }
    }
}
