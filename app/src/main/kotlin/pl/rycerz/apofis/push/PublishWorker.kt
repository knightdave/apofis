package pl.rycerz.apofis.push

import android.content.Context
import android.content.SharedPreferences
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** [PushRegistrar.sync], retried with backoff while something is left. */
class PublishWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val registrar = (applicationContext as? PushProvider)?.pushRegistrar ?: return Result.retry()
        return if (registrar.sync()) Result.success() else Result.retry()
    }

    companion object {
        const val NAME = "apofis-push-publish"

        /** Schedules the job while push is on or a revocation is left; replaces a queued run. */
        fun recover(context: Context, prefs: SharedPreferences = pushPrefs(context)) {
            if (!prefs.getBoolean(Keys.ENABLED, false) && !prefs.contains(Keys.REVOKE)) return
            val request = OneTimeWorkRequestBuilder<PublishWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
