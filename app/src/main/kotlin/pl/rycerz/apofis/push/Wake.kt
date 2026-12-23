package pl.rycerz.apofis.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * While a stored run is unfinished, or another program's reply goes on, follow-up checks come this many seconds after the
 * check before, at most three.
 */
val RECHECK_DELAYS_S = intArrayOf(10, 30, 90)

internal const val WAKE_WORK = "apofis-wake"
internal const val FOLLOW_UP_WORK = "apofis-recheck"
internal const val CHECK_WORK = "apofis-check"
internal const val CAUSE = "cause"
internal const val FOLLOW_UP = "follow_up" // follow-ups already in this sequence, 0 for a fresh one
internal const val CAUSE_PUSH = "push"
internal const val CAUSE_PERIODIC = "periodic"
internal const val CAUSE_RECHECK = "recheck"

private val networked = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

/**
 * The wake work. A push carries nothing this app reads: it only makes [WakeWorker] look, and so does the check every
 * 15 minutes.
 */
object Wake {
    /** A delivered push: stored by WorkManager before this returns. It replaces a running check and starts over. */
    fun push(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(FOLLOW_UP_WORK)
        val job = OneTimeWorkRequestBuilder<WakeWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(networked)
            .setInputData(workDataOf(CAUSE to CAUSE_PUSH))
            .build()
        wm.enqueueUniqueWork(WAKE_WORK, ExistingWorkPolicy.REPLACE, job).result.get(8, TimeUnit.SECONDS)
    }

    /** Follow-up [n] of a sequence; appended, because the asking job may itself be a follow-up. */
    fun followUp(context: Context, n: Int) {
        val job = OneTimeWorkRequestBuilder<WakeWorker>()
            .setInitialDelay(RECHECK_DELAYS_S[n - 1].toLong(), TimeUnit.SECONDS)
            .setConstraints(networked)
            .setInputData(workDataOf(CAUSE to CAUSE_RECHECK, FOLLOW_UP to n))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(FOLLOW_UP_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, job)
    }

    /** The 15 minute check exists as long as a connection does, push on or off (UPDATE keeps the running schedule). */
    fun periodic(context: Context, connected: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!connected) {
            wm.cancelUniqueWork(CHECK_WORK)
            return
        }
        val check = PeriodicWorkRequestBuilder<WakeWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(15, TimeUnit.MINUTES)
            .setConstraints(networked)
            .setInputData(workDataOf(CAUSE to CAUSE_PERIODIC))
            .build()
        wm.enqueueUniquePeriodicWork(CHECK_WORK, ExistingPeriodicWorkPolicy.UPDATE, check)
    }
}
