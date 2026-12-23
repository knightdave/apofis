package pl.rycerz.apofis.push

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.notify.Notifier

/** Implemented by the Application class; null while not connected or while a connection is being published. */
interface WakeProvider {
    val wakeTarget: WakeTarget?
}

/** What a wake job checks: the graph of connection epoch [generation] and its notifier. */
class WakeTarget(val connected: Connected, val generation: Long, val notifier: Notifier)

internal enum class Outcome { DONE, UNFINISHED, RETRY }

private const val EXECUTIONS = 3 // a network or unavailable error: three executions in total

/** Test-only: runs after each settled run, with "settled <run id>". */
internal var wakeStep: suspend (String) -> Unit = {}

/** One check at a time, process wide: a replaced one keeps it until it has left its non-cancellable work. */
private val checking = Mutex()

/**
 * Runs one [check] for the current connection; while stored runs are unfinished, or another program's reply goes on, it
 * asks for one delayed follow-up, at most three in a row.
 */
class WakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        // "tick": the periodic work as an earlier version stored it.
        val cause = inputData.getString(CAUSE)?.let { if (it == "tick") CAUSE_PERIODIC else it } ?: CAUSE_PUSH
        val target = (c as? WakeProvider)?.wakeTarget ?: return Result.success()
        val outcome = try {
            check(c, target, cause)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Outcome.RETRY // the database or the notifier (the check's own summary line says so)
        }
        if (outcome == Outcome.RETRY && runAttemptCount < EXECUTIONS - 1) return Result.retry()
        val followUp = inputData.getInt(FOLLOW_UP, 0)
        val unfinished = outcome == Outcome.UNFINISHED || (outcome == Outcome.RETRY && runCatching { target.connected.db.activeRunDao().any() }.getOrDefault(false))
        if (unfinished && followUp < RECHECK_DELAYS_S.size) Wake.followUp(c, followUp + 1)
        return Result.success()
    }
}

/**
 * One check, the only effect of a wake: the outbox is replayed, then the stored runs are settled, then one
 * [Connected.look] tells what other programs did. A refused key ends the check; one run's failure never stops the
 * others. In debuggable builds exactly one summary line is written per check, on every path.
 */
internal suspend fun check(context: Context, target: WakeTarget, cause: String = CAUSE_PUSH): Outcome = checking.withLock {
    var runs = 0
    var settled = 0
    var failed = 0
    var result: Outcome? = null
    try {
        val conn = target.connected
        val dao = conn.db.activeRunDao()
        target.notifier.replayOutbox(target.generation)
        val stored = dao.all()
        runs = stored.size
        var retry = false
        var refused = false
        for (run in stored) {
            if (!conn.isOpen || refused) break
            try {
                conn.follower.settle(run.runId)
                settled++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                refused = e is ApiError.Unauthorized // nothing more until the key is replaced
                if (e is ApiError.Network || e is ApiError.Unavailable) retry = true
            }
            wakeStep("settled ${run.runId}")
        }
        val answering = try {
            !refused && conn.isOpen && conn.look()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            refused = e is ApiError.Unauthorized
            if (e is ApiError.Network || e is ApiError.Unavailable) retry = true
            false
        }
        when {
            refused || !conn.isOpen -> Outcome.DONE // refused, or switched meanwhile
            retry -> Outcome.RETRY
            dao.any() || answering -> Outcome.UNFINISHED
            else -> Outcome.DONE
        }.also { result = it }
    } finally {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Log.i("ApofisWake", "cause=$cause runs=$runs settled=$settled failed=$failed outcome=${result?.name ?: "none"}")
        }
    }
}
