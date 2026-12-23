package pl.rycerz.apofis.run

import android.database.SQLException
import androidx.room.withTransaction
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.ControlResult
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.api.RunEvent
import pl.rycerz.apofis.api.RunStatus
import pl.rycerz.apofis.api.TERMINAL_STATUSES
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeOutboxEntity
import pl.rycerz.apofis.db.ReplyOutcomeEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.NoticeReceipts
import pl.rycerz.apofis.notify.NoticeSink
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.PendingState
import pl.rycerz.apofis.sync.RunStarter
import pl.rycerz.apofis.sync.SendError
import pl.rycerz.apofis.sync.deliveredIn
import pl.rycerz.apofis.sync.withRepositoryLock

// The only statuses ever stored: server text outside this list is stored as running (and followed like it).
private val KNOWN = TERMINAL_STATUSES + setOf("queued", "running", "waiting_for_approval", "stopping", "unknown")

private fun stored(status: String) = if (status in KNOWN) status else "running"

// Events after which the pending controls may have changed; each one is checked against a fresh status read.
private val CONTROL_EVENTS = setOf("approval.responded", "approval.settled", "clarify.request", "clarify.settled")
private const val FIRST_RETRY_MS = 1_000L
private const val MAX_RETRY_MS = 30_000L
private const val POLL_MS = 3_000L
private const val SAVE_EVERY_EVENTS = 20
private const val SAVE_EVERY_NS = 500_000_000L

/** The result of answering an approval or clarify request. */
enum class AnswerResult {
    SENT,
    CHANGED, // another request is pending now; nothing was sent
    GONE, // no request is pending any more; nothing was sent, or the server no longer wanted the answer
}

/** The follower's state machine; one step per loop turn. */
private sealed interface Next {
    data object Attach : Next
    data object Check : Next // after a drop: wait (1 s doubling to 30 s), then read the status
    data object Queued : Next
    data object Poll : Next // no stream any more: read status and transcript every 3 s
    data object Unknown : Next
    // null: the server no longer knows the run; no finish notice, but a stored terminal status can still determine
    // the reply outcome
    data class Finish(val status: String?) : Next
}

/**
 * Follows every active run while the app is visible: streams the reply into [live], survives drops and restarts by
 * resuming or polling, and when the run ends replaces the streamed reply with the server transcript.
 * [onRunFinished] runs after each run is cleaned up; the app passes `{ sendQueue.drain() }`.
 */
class RunFollower(
    private val api: HermesApi,
    private val db: AppDatabase,
    private val repo: ChatRepository,
    private val scope: CoroutineScope,
    private val delayMs: suspend (Long) -> Unit = { delay(it) },
    private val onRunFinished: suspend (sessionKey: String) -> Unit = {},
    private val active: () -> Boolean = { true }, // false once this follower's connection is closed
    private val onNotice: NoticeSink = NoticeSink { _, _, _, _, _, _, _ -> },
    // No answer pending for the run any more ([ended]: the run ended without a finish notice).
    private val onControlsCleared: suspend (key: String, runId: String, ended: Boolean) -> Unit = { _, _, _ -> },
    private val generation: () -> Long = { 0 }, // this follower's connection, captured into every notice it hands on
) : RunStarter {
    private val lives = ConcurrentHashMap<String, MutableStateFlow<LiveReply?>>()
    private val jobs = HashMap<String, Job>() // by run id; it also guards [foreground]
    @Volatile private var foreground = false // opened by resumeAll, closed by pauseAll; no follower starts while closed
    private val reads = ConcurrentHashMap<String, Mutex>() // by run id: one status read at a time, so none lands over a newer one
    private val showing = Mutex() // a status is stored and shown in one step

    /** True once the server refused the API key; the runs stay stored. Cleared by the next request that succeeds. */
    val credentialsRejected: StateFlow<Boolean> = api.keyRefused

    /** Test-only: runs at the start of Finish's database phase, to cancel or fail it there. */
    internal var beforeFinishWrite: suspend RunFollower.() -> Unit = {}

    /** Run ids with a follower job; for tests. */
    internal val following: Set<String> get() = synchronized(jobs) { jobs.keys.toSet() }

    fun live(sessionKey: String): StateFlow<LiveReply?> = state(sessionKey).asStateFlow()

    // Called by the send queue under the repository lock: it only starts a coroutine. While the app is in the
    // background it does nothing; the stored row is followed on the next resumeAll.
    override fun onRunStarted(sessionKey: String, runId: String) = start(runId, Next.Attach)

    /** Call on app start and every return to the foreground. */
    suspend fun resumeAll() {
        synchronized(jobs) { foreground = true }
        db.activeRunDao().all().forEach { start(it.runId, Next.Check) } // start checks the gate again
    }

    /** Call when the app leaves the foreground: cancels the streams and keeps every stored run. */
    fun pauseAll() {
        val running = synchronized(jobs) {
            foreground = false
            jobs.values.toList()
        }
        // Outside the lock and over a copy: a job may complete inside cancel() and run its completion handler.
        running.forEach { it.cancel() }
    }

    /**
     * For the send worker while the app is in the background, where no follower runs: one status read of [runId]. A run
     * that ended, or that the server no longer knows, is finished by the same transcript transaction as a follower's
     * Finish, whose hand-off drains the queue. No stream is opened; a run still going is left for a later check.
     * Returns the status read (null: nothing was read, or the server no longer knows the run).
     */
    suspend fun settle(runId: String): String? {
        if (foreground) return null // a follower owns it
        val run = db.activeRunDao().get(runId) ?: return null
        val receipts = NoticeReceipts()
        val status = withContext(receipts) {
            val status = try {
                readStatus(run).status
            } catch (_: ApiError.NotFound) {
                null
            }
            if (status == null || status in TERMINAL_STATUSES) Follow(run, Next.Finish(status)).finish(status)
            status
        }
        // Outside every lock: done only once this check's own approvals and clears are posted or decided (its finish
        // is durable in the outbox already); NoticeNotDelivered otherwise, so its caller retries with backoff.
        receipts.await()
        return status
    }

    /** Stops the run the user saw ([runId] of [sessionKey]); nothing when it is gone, never the run that followed it. */
    suspend fun stop(sessionKey: String, runId: String) {
        stop(db.activeRunDao().get(runId)?.takeIf { it.sessionKey == sessionKey } ?: return)
    }

    /** Stops every active run of the chat, one request each, in order; the first failure throws and stops the rest. */
    suspend fun stopAll(sessionKey: String) {
        db.activeRunDao().allForSession(sessionKey).forEach { stop(it) }
    }

    private suspend fun stop(run: ActiveRunEntity) {
        // Stored before the request and never taken back: the user did press Stop, so a cancel, also one seen after a
        // restart, is theirs. Not cancellable: a caller that goes away does not take the request with it.
        withContext(NonCancellable) {
            db.activeRunDao().setStopRequested(run.runId)
            api.stop(run.runId)
        }
        refresh(run)
    }

    /**
     * Answers the approval the user saw ([requestId], [executionGeneration]) for the run the user saw ([runId]); never
     * the run that followed it. Only if that run is an active run of [sessionKey]; the server takes it only while it
     * waits for exactly that request, and otherwise [live] shows what is pending now.
     */
    suspend fun answerApproval(sessionKey: String, runId: String, requestId: String, executionGeneration: Long, choice: ApprovalChoice): AnswerResult =
        answer(sessionKey, runId, requestId, executionGeneration) { api.approve(it, requestId, executionGeneration, choice) }

    /**
     * Same rule as [answerApproval], for a clarify request shown in [LiveReply.pending]: for the run the user saw
     * ([runId]); never the run that followed it.
     */
    suspend fun answerClarify(sessionKey: String, runId: String, requestId: String, executionGeneration: Long, answer: String): AnswerResult =
        answer(sessionKey, runId, requestId, executionGeneration) { api.clarify(it, requestId, executionGeneration, answer) }

    /** For a run whose status is `unknown`: resolves it with the ids from the status, then ends it as interrupted. */
    suspend fun resolveUnknown(sessionKey: String) {
        val run = db.activeRunDao().forSession(sessionKey) ?: return
        val s = readStatus(run)
        if (s.status != "unknown") return start(run.runId, Next.Check)
        val admission = s.admissionId ?: throw ApiError.Protocol
        val generation = s.executionGeneration ?: throw ApiError.Protocol
        api.resolveUnknown(run.runId, admission, generation)
        start(run.runId, Next.Finish("interrupted"), replace = true)
    }

    private suspend fun answer(sessionKey: String, runId: String, requestId: String, generation: Long, post: suspend (runId: String) -> ControlResult): AnswerResult {
        val run = db.activeRunDao().get(runId)?.takeIf { it.sessionKey == sessionKey } ?: return AnswerResult.GONE // the run the user saw; never the run that followed it
        val unclear: ApiError? = try {
            if (post(run.runId) == ControlResult.RESOLVED) {
                refresh(run) // accepted is SENT, whatever this read does
                return AnswerResult.SENT
            }
            null // already resolved
        } catch (_: ApiError.Conflict) {
            null // answered elsewhere, expired, or a newer generation
        } catch (e: ApiError.Protocol) {
            e // an undocumented body: the answer may or may not have been taken
        } catch (e: ApiError.Network) {
            e // the request or its response was cut off: the same
        }
        val after = readStatus(run).pendingControls
        if (after.any { it.requestId == requestId && it.executionGeneration == generation }) throw unclear ?: ApiError.Protocol // said resolved, yet still pending
        return if (after.isEmpty()) AnswerResult.GONE else AnswerResult.CHANGED
    }

    private fun state(sessionKey: String) = lives.getOrPut(sessionKey) { MutableStateFlow(null) }

    private fun edit(run: ActiveRunEntity, change: (LiveReply) -> LiveReply) =
        state(run.sessionKey).update { if (it?.runId == run.runId) change(it) else it }

    private suspend fun readStatus(run: ActiveRunEntity): RunStatus = reads.getOrPut(run.runId) { Mutex() }.withLock {
        api.runStatus(run.runId).also { publish(run, it.status, it.pendingControls.firstOrNull()) }
    }

    /** After a stop or an answer: shows what it changed without waiting. The stream or the next poll covers a failure. */
    private fun refresh(run: ActiveRunEntity) {
        if (foreground) scope.launch {
            try {
                readStatus(run)
            } catch (_: ApiError) {
            }
        }
    }

    /**
     * The only writer of a run's stored status and shown controls: stores [status] (never over a terminal one), shows
     * what the row then holds, and hands what is pending to the notifier in the order accepted. Not cancellable: the
     * send queue must never steer into a finished run. False when the database failed.
     */
    private suspend fun publish(run: ActiveRunEntity, status: String, pending: PendingControl?): Boolean = withContext(NonCancellable) {
        try {
            showing.withLock {
                // Checked in the write's own transaction: once a switch has closed this connection and written (the
                // cache clear or the key quarantine), no store of it lands.
                var closed = false
                val held = db.withTransaction {
                    if (active()) db.activeRunDao().storeStatus(run.runId, stored(status)) else null.also { closed = true }
                }
                if (closed) return@withLock
                if (held == null) {
                    state(run.sessionKey).update { if (it?.runId == run.runId) null else it }
                } else {
                    val accepted = held == stored(status)
                    edit(run) { it.copy(status = held, pending = pending.takeIf { accepted }) }
                    if (accepted && status !in TERMINAL_STATUSES) handOverControls(run, pending)
                }
            }
            true
        } catch (_: SQLException) {
            false
        }
    }

    /**
     * A pending approval or clarify request becomes a NEEDS_ANSWER notice (not stored: the next read derives it again,
     * the notifier drops a repeat); nothing pending clears the run's request notification.
     */
    private suspend fun handOverControls(run: ActiveRunEntity, pending: PendingControl?) {
        val request = pending?.takeIf { it.kind == "approval" || it.kind == "clarify" }?.requestId
        val gen = generation()
        try {
            if (request != null) {
                onNotice.notice(run.sessionKey, run.runId, run.startedAt, Notice.NEEDS_ANSWER, "req:${run.runId}:$request:$gen", gen, false)
            } else if (pending == null) {
                onControlsCleared(run.sessionKey, run.runId, false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // the status is stored and shown; a failing notification must not undo that
        }
    }

    private fun start(runId: String, first: Next, replace: Boolean = false): Unit = synchronized(jobs) {
        if (!foreground) return
        val old = jobs[runId]
        if (old?.isActive == true && !replace) return
        old?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Not cancellable, so a cancelled waiter still ends after its predecessor: joining the newest job is enough.
            withContext(NonCancellable) { old?.join() }
            // Everything the job uses is read here, after the join: the earlier job may have set polling, moved
            // lastSeq, stored a status, or finished and deleted the run.
            val row = db.activeRunDao().get(runId) ?: return@launch
            Follow(row, first).run()
        }
        jobs[runId] = job
        job.invokeOnCompletion { synchronized(jobs) { jobs.remove(runId, job) } }
        job.start()
    }

    private inner class Follow(private val run: ActiveRunEntity, private var next: Next) {
        private val id = run.runId
        private val key = run.sessionKey
        private var lastSeq = run.lastSeq
        private var polling = run.polling
        private var backoff = if (next == Next.Check) 0L else FIRST_RETRY_MS // a resume checks the status at once
        private var unsaved = 0
        private var savedAt = System.nanoTime()
        private val toolStarts = HashMap<String, Double>()
        private var outboxRow: NoticeOutboxEntity? = null // written by the last write(); handed on only once it committed

        suspend fun run() {
            state(key).update { if (it?.runId == id) it else LiveReply(id, run.status, "", emptyList(), null, Connection.LIVE) }
            try {
                // shortcut: after a restart the stream resumes at lastSeq, so earlier text of this reply shows only
                // as far as the server already stored it, until the run ends and the transcript is synced.
                if (next == Next.Check && run.lastSeq != null && state(key).value?.text.isNullOrEmpty()) syncQuietly()
                if (polling && next !is Next.Finish) next = Next.Poll // a run that lost its stream never reattaches
                while (true) {
                    next = when (val step = next) {
                        Next.Attach -> attach()
                        Next.Check -> {
                            edit(run) { it.copy(connection = Connection.RECONNECTING) }
                            retryWait()
                            status()
                        }
                        Next.Queued -> {
                            delayMs(POLL_MS)
                            status()
                        }
                        Next.Poll -> {
                            edit(run) { it.copy(connection = Connection.POLLING) }
                            delayMs(POLL_MS)
                            syncQuietly()
                            status()
                        }
                        Next.Unknown -> return // status() stored it; waits for resolveUnknown
                        is Next.Finish -> {
                            if (finish(step.status)) return
                            // No cap while in the foreground: connectivity may come back without a resume. pauseAll ends it.
                            retryWait()
                            step
                        }
                    }
                }
            } catch (_: ApiError.Unauthorized) {
                // The row stays for a later resumeAll.
            } catch (_: IllegalArgumentException) {
                // HermesApi refuses a malformed run id before any request: the run can never be followed.
                finish("failed", sync = false, verified = false) // a local refusal, not a status the server reported
            }
        }

        private suspend fun retryWait() {
            if (backoff > 0) delayMs(backoff)
            backoff = (backoff * 2).coerceIn(FIRST_RETRY_MS, MAX_RETRY_MS)
        }

        private suspend fun attach(): Next {
            var next: Next = Next.Check // a stream that ends without a terminal event is a drop, not the run's end
            try {
                api.runEvents(id, lastSeq).takeWhile { event -> handle(event)?.also { next = it } == null }.collect()
            } catch (e: ApiError) {
                if (e == ApiError.Unauthorized) throw e
                if (e == ApiError.NotFound) next = fallBackToPolling()
            } finally {
                withContext(NonCancellable) { save() }
            }
            return next
        }

        /** Applies [event]; returns the next step when the stream should be left. */
        private suspend fun handle(event: RunEvent): Next? {
            val seq = event.seq.takeIf { it >= 0 } // frames without a sequence number are applied but never stored
            if (seq != null && lastSeq.let { it != null && seq <= it }) return null // already applied
            if (state(key).value?.connection != Connection.LIVE) edit(run) { it.copy(connection = Connection.LIVE) }
            val next = apply(event)
            // Check means a control change could not be read: leave without storing this seq, so the event replays.
            if (next == Next.Check) return next
            backoff = FIRST_RETRY_MS
            if (seq != null) {
                lastSeq = seq
                // A write per token would thrash the database: store at most every 20 events or 500 ms, and on stream end.
                if (++unsaved >= SAVE_EVERY_EVENTS || System.nanoTime() - savedAt >= SAVE_EVERY_NS) save()
            }
            return next
        }

        private suspend fun apply(event: RunEvent): Next? {
            when (event) {
                is RunEvent.MessageDelta -> edit(run) { it.copy(text = it.text + event.delta) }
                is RunEvent.MessageInterim -> if (!event.alreadyStreamed) edit(run) { it.copy(text = it.text + event.text) }
                is RunEvent.ToolStarted -> {
                    toolStarts[event.toolCallId] = event.timestamp
                    val step = ToolStep(event.toolCallId, event.tool, event.preview, null, resultTruncated = false, error = false, running = true)
                    edit(run) { it.copy(steps = it.steps + step) }
                }
                is RunEvent.ToolCompleted -> {
                    val started = toolStarts.remove(event.toolCallId)
                    val duration = if (started != null && started > 0 && event.timestamp > 0) (event.timestamp - started).takeIf { it >= 0 } else null
                    edit(run) { it.copy(steps = it.steps.completed(event, duration)) }
                }
                // The event's ids are never used: pending controls come only from a status read.
                is RunEvent.ApprovalRequested -> return readControls()
                is RunEvent.Other -> if (event.name in CONTROL_EVENTS) return readControls()
                is RunEvent.Truncated -> return fallBackToPolling()
                is RunEvent.Terminal -> {
                    // Stored at once and not cancellable: the send queue must never steer into a finished run.
                    if (!publish(run, event.status, pending = null)) return Next.Check // not stored: read the status again
                    return Next.Finish(event.status)
                }
                is RunEvent.Steered -> Unit
            }
            return null
        }

        /** Null when the status was read; Check (retry with backoff, event not stored) when it failed. */
        private suspend fun readControls(): Next? = try {
            readStatus(run)
            null
        } catch (e: ApiError) {
            if (e == ApiError.Unauthorized) throw e
            Next.Check
        }

        /** Stored before anything else can suspend or be cancelled: once the stream is gone, it is never requested again. */
        private suspend fun fallBackToPolling(): Next {
            if (!polling) {
                polling = true
                withContext(NonCancellable) { db.activeRunDao().setPolling(id) }
            }
            return Next.Poll
        }

        private suspend fun save() {
            val seq = lastSeq ?: return
            if (unsaved == 0) return
            unsaved = 0
            savedAt = System.nanoTime()
            db.activeRunDao().updateLastSeq(id, seq)
        }

        private suspend fun status(): Next {
            val status = try {
                readStatus(run).status
            } catch (e: ApiError) {
                return when (e) {
                    ApiError.Unauthorized -> throw e
                    ApiError.NotFound -> Next.Finish(null)
                    else -> if (polling) Next.Poll else Next.Check
                }
            }
            return when {
                status in TERMINAL_STATUSES -> Next.Finish(status)
                status == "unknown" -> Next.Unknown
                polling -> Next.Poll
                status == "queued" -> Next.Queued
                else -> Next.Attach // running, stopping, waiting_for_approval and anything new
            }
        }

        /**
         * Syncs the transcript and, in the same transaction, settles the run's pending sends, records the outcome and
         * deletes the run. False (rows kept, retried) only for a transient failure; any other failure still ends the
         * run, so the session's queue is never blocked, but then nothing counts as delivered. Only the fetch is
         * cancellable: once the write has committed, the hand-off always completes.
         */
        suspend fun finish(status: String?, sync: Boolean = true, verified: Boolean = true): Boolean {
            var wrote = false
            var settled = false
            try {
                if (sync) {
                    try {
                        repo.syncMessages(key) { rows ->
                            settled = write(status, buildTranscript(rows), verified)
                            // This end is told, or needs no telling (a stop); of a run the server forgot, only the rows can tell.
                            if (settled && status != null) rows.maxOfOrNull { it.timestamp }?.let { db.sessionDao().setTold(key, it) }
                            wrote = true
                        }
                    } catch (e: ApiError) {
                        if (e == ApiError.Unauthorized) throw e
                        if (e is ApiError.Network || e is ApiError.Unavailable) return false
                        // any other is permanent: finish without a transcript to check against
                    } catch (_: IllegalArgumentException) {
                        // the same
                    }
                }
                withContext(NonCancellable) {
                    if (!wrote) {
                        settled = withRepositoryLock {
                            db.withTransaction {
                                // Told without its rows, so without their time: the next list is this chat's new baseline.
                                write(status, items = null, verified).also { if (it && status != null) db.sessionDao().forgetTold(key) }
                            }
                        }
                    }
                    handOff(settled) // reached only when the transaction returned normally
                }
                return true
            } catch (e: CancellationException) {
                // Room can end its transaction after the call that ran it: a cancel then surfaces here, after the commit.
                if (wrote) withContext(NonCancellable) { handOff(settled) }
                throw e
            } catch (_: SQLException) {
                return false // rolled back: nothing was cleared or handed off; retried like a transient failure
            }
        }

        private suspend fun syncQuietly() {
            try {
                repo.syncMessages(key)
            } catch (e: ApiError) {
                if (e == ApiError.Unauthorized) throw e
            }
        }

        /**
         * Inside the repository lock and a transaction. A pending send is removed only when the transcript the user
         * would see ([items]; null: unknown) shows it; otherwise it becomes failed `unconfirmed` and stays on screen.
         * With a null [status] only the reply's outcome (never the notice) falls back to a terminal one the row holds.
         */
        private suspend fun write(status: String?, items: List<ChatItem>?, verified: Boolean): Boolean {
            beforeFinishWrite()
            // Still owned, checked under the repository lock that a switch, a cache clear and a delete also take: a closed
            // connection's follower settles nothing (a same-server switch keeps the row for the new one), and a deleted
            // or cleared run never comes back. There is no foreign key to refuse an orphan outcome.
            outboxRow = null
            if (!active()) return false
            val owned = db.activeRunDao().get(id)?.takeIf { it.sessionKey == key && db.sessionDao().get(key) != null } ?: return false
            val notice = if (!verified) null else when (status) {
                "completed" -> Notice.FINISHED
                "failed", "interrupted" -> Notice.FAILED // interrupted also ends a resolved unknown run
                else -> null // cancelled (a stop), or gone from the server: nothing verified to tell
            }
            if (notice != null) {
                // In this transaction: a process death after the commit still leaves the notice to replay.
                val row = NoticeOutboxEntity("run:$id", key, id, owned.startedAt, notice.name, generation(), System.currentTimeMillis())
                db.noticeOutboxDao().upsert(row)
                outboxRow = row
            }
            val stopped = owned.stopRequested
            val outcome = when (status ?: owned.status.takeIf { it in TERMINAL_STATUSES }) {
                "failed" -> ReplyOutcome.FAILED
                "interrupted" -> ReplyOutcome.INTERRUPTED
                "cancelled" -> if (stopped) ReplyOutcome.STOPPED else ReplyOutcome.INTERRUPTED
                else -> null
            }
            val shown = items.orEmpty().filterIsInstance<UserMessage>()
            val used = HashSet<String>() // one bubble confirms one send; a merged steer bubble confirms every steer in it
            val pendingDao = db.pendingSendDao()
            for (p in pendingDao.forRun(id)) {
                if (deliveredIn(p, shown, used)) {
                    pendingDao.delete(p.idempotencyKey)
                } else {
                    pendingDao.update(p.copy(state = PendingState.FAILED, error = SendError.UNCONFIRMED, runId = null))
                }
            }
            if (outcome != null) {
                db.replyOutcomeDao().upsert(ReplyOutcomeEntity(key, db.messageDao().maxId(key) ?: 0, outcome.name, detail = null))
            }
            db.activeRunDao().delete(id)
            return true
        }

        /** Drops this follower's memory of the run; only a transaction that [settled] the run starts the next work. */
        private suspend fun handOff(settled: Boolean) {
            reads -= id
            state(key).update { if (it?.runId == id) null else it }
            if (!settled) return
            val row = outboxRow
            try {
                // A finish replaces the run's request; a stop, a gone run or a local failure only retires it.
                if (row != null) onNotice.notice(key, id, row.runStartedAt, Notice.valueOf(row.notice), row.eventId, row.generation, false)
                else onControlsCleared(key, id, true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // a finish row stays in the outbox for the next replay
            }
            try {
                onRunFinished(key)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The run is finished and cleaned up; a failing drain must not undo that.
            }
        }
    }
}

private fun List<ToolStep>.completed(e: RunEvent.ToolCompleted, duration: Double?): List<ToolStep> {
    val i = indexOfFirst { it.callId == e.toolCallId }
    val done = (getOrNull(i) ?: ToolStep(e.toolCallId, e.tool, "", null, resultTruncated = false, error = false, running = false))
        .copy(result = e.preview, error = e.error, running = false, durationSeconds = duration)
    return if (i < 0) this + done else toMutableList().also { it[i] = done }
}

