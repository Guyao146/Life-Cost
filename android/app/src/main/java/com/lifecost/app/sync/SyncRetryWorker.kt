package com.lifecost.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.Repository
import com.lifecost.app.data.TokenStore
import com.lifecost.app.net.ApiFactory
import java.util.concurrent.TimeUnit

class SyncRetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val owner = inputData.getLong(OWNER, 0)
        val session = TokenStore(applicationContext)
        if (!session.isLoggedIn || session.userId != owner) return Result.success()
        val db = AppDatabase.get(applicationContext, session.databaseName(owner))
        val repo = Repository(ApiFactory.service, db, session, owner)
        if (repo.pendingCount() == 0) return Result.success()
        val result = repo.incrementalSync()
        return if (result is SyncEngine.SyncResult.Failure && result.retryable && runAttemptCount < 5) {
            Result.retry()
        } else Result.success()
    }

    companion object {
        private const val OWNER = "owner"

        fun schedule(context: Context, owner: Long) {
            val work = OneTimeWorkRequestBuilder<SyncRetryWorker>()
                .setInputData(workDataOf(OWNER to owner))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(20, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("lifecost-retry-$owner", ExistingWorkPolicy.KEEP, work)
        }
    }
}
