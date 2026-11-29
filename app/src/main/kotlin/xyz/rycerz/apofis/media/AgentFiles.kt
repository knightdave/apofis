package xyz.rycerz.apofis.media

import android.database.SQLException
import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.api.MediaFile
import xyz.rycerz.apofis.api.MediaPing
import xyz.rycerz.apofis.db.AgentFileEntity
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.images.ImageFormat
import xyz.rycerz.apofis.images.ImageStore
import xyz.rycerz.apofis.media.AttachmentState.Bound
import xyz.rycerz.apofis.media.AttachmentState.Failed
import xyz.rycerz.apofis.media.AttachmentState.Loading
import xyz.rycerz.apofis.media.AttachmentState.Off
import xyz.rycerz.apofis.sync.isBeingDeleted
import xyz.rycerz.apofis.sync.withRepositoryLock

private const val FRESH_MS = 600_000L
private val SETTLED = setOf(AddonStatus.READY, AddonStatus.NEEDED, AddonStatus.NOT_READY, AddonStatus.APP_OLD)
private val REPLY_KEY = Regex("r([0-9]+)")
private val FORMATS = mapOf(
    "png" to ImageFormat.PNG, "jpg" to ImageFormat.JPEG, "jpeg" to ImageFormat.JPEG,
    "gif" to ImageFormat.GIF, "webp" to ImageFormat.WEBP,
)

/** The stored reply's row id, or null for any key that is not `r` and ASCII digits fitting a Long. */
private fun messageIdOf(replyKey: String): Long? = REPLY_KEY.matchEntire(replyKey)?.groupValues?.get(1)?.toLongOrNull()

/** The picture format named by the last name's suffix, ASCII case-insensitive; null when it names none. */
private fun pictureFormat(path: String): ImageFormat? =
    path.substringAfterLast('/').substringAfterLast('.', "").takeIf { s -> s.all { it < '\u0080' } }?.lowercase()?.let(FORMATS::get)

/**
 * The picture add-on of one connection: its status (one shared ping, fresh for 10 minutes) and one coordinator per
 * (chat, reply, path) that turns a stored reply's picture path into a bound file (spec 6.3, 6.4). Collecting
 * [Attachments.state] is the demand; at most two file requests run at a time. Logs nothing: a path never reaches a log.
 *
 * Every event (a collector arriving or leaving, a retry, a repair, a Room snapshot, a file answer, a ping) changes
 * inputs under one monitor and then calls [reconcile], which reserves or revokes the work those inputs ask for and
 * publishes the display. Nothing is parked on a signal: what should run follows from the inputs at each event.
 */
class AgentFiles(
    private val api: HermesApi,
    private val db: AppDatabase,
    private val imageStore: ImageStore,
    private val scope: CoroutineScope,
    private val isOpen: () -> Boolean = { scope.isActive },
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    /** The one monitor. Every input changes inside [monitored], which never suspends, calls no hook and starts no job. */
    private val lock = Any()
    private var depth = 0 // acquisitions now open: a collector that calls back from a publication nests
    // Reserved inside: job starts, cancels, repairs and the completion of a flight's result. Run after the outermost exit.
    private val pending = ArrayList<() -> Unit>()

    /**
     * Runs [block] under [lock]. A publication inside may resume a collector on this thread that calls back into this
     * class: that call nests, and every job start or cancel that it or [block] reserved runs after the outermost
     * acquisition has ended, never under the monitor. A repair's start and a flight's result are reserved the same way.
     */
    private fun <T> monitored(block: () -> T): T {
        var after: List<() -> Unit>? = null
        try {
            return synchronized(lock) {
                depth++
                try {
                    block()
                } finally {
                    depth--
                    if (depth == 0 && pending.isNotEmpty()) {
                        after = pending.toList()
                        pending.clear()
                    }
                }
            }
        } finally {
            after?.forEach { it() }
        }
    }

    internal var beforeSlot: suspend (path: String) -> Unit = {} // after the stamp, just before the slot wait
    internal var afterAnswer: suspend (path: String) -> Unit = {} // after mediaFile returned or threw, before the lock or a failure
    internal var beforeInsert: suspend (path: String) -> Unit = {} // inside the lock and the shield, between put and insert
    internal var afterInsert: suspend (path: String) -> Unit = {} // inside the lock and the shield, right after insert
    internal var afterDelete: suspend (path: String) -> Unit = {} // a repair's delete returned or failed, before its outcome
    internal var afterPingAnswer: suspend () -> Unit = {} // after mediaPing returned, before the answer is claimed

    /** Starts the one ping, or joins the one that runs, whatever the status; nothing on a closed connection. */
    fun check() {
        monitored { startPing() }
    }

    /** As [check], only when the status is UNKNOWN, ERROR, or settled and no longer fresh; never while a ping runs. */
    fun checkIfStale() {
        monitored { if (ping.flight == null && !ping.fresh(now())) startPing() }
    }

    /** The status is a fresh, settled READY of an open connection, and no ping runs. Never waits, never starts one. */
    fun readyNow(): Boolean = monitored { live() && ready(now()) }

    fun forChat(sessionKey: String): Attachments = object : Attachments {
        override fun state(replyKey: String, path: String) = stateOf(Id(sessionKey, replyKey, path))
        override fun retry(replyKey: String, path: String) = retryOf(Id(sessionKey, replyKey, path))
        override fun generation(replyKey: String, path: String) = monitored { entry(Id(sessionKey, replyKey, path)).counter }
        override fun repair(replyKey: String, path: String, digest: String, generation: Long) =
            repairOf(Id(sessionKey, replyKey, path), digest, generation)
    }

    // ---- status: one authoritative snapshot ----

    private class Flight {
        // Null: the ping ended without an answer that counts. Completed only after the outermost unlock, reserved as a job
        // start is, so a waiter resumed right there (an attempt deciding from its own ping) never runs under the monitor.
        val result = CompletableDeferred<MediaPing?>()
    }

    /** The add-on's one authoritative state: it changes only by one assignment under the monitor. */
    private data class Ping(
        val flight: Flight? = null, // the one running ping
        val everSettled: Boolean = false, // a ping settled once: a later flight shows CHECKING, not UNKNOWN
        val status: AddonStatus = AddonStatus.UNKNOWN, // what [status] shows: UNKNOWN or CHECKING while a flight runs
        val settledLimits: AddonLimits? = null, // the last settled offer
        val limitsGeneration: Long = 0L, // raised only when a settled offer differs from the one before it
        val stale: Boolean = false, // a route 404 found the route may be gone, until the next settlement
        val settledAt: Long = 0L,
    ) {
        /** What [limits] shows: the settled offer of a READY status with no flight, else null. */
        val limits: AddonLimits? get() = if (flight == null && status == AddonStatus.READY) settledLimits else null

        fun fresh(now: Long) = flight == null && !stale && status in SETTLED && now - settledAt < FRESH_MS
    }

    /** The one source of [status] and [limits]: the snapshot, written by one assignment per change, under the monitor. */
    private val pingFlow = MutableStateFlow(Ping())

    /** UNKNOWN until a ping settles (and again after a ping that ended without an answer); CHECKING during later pings. */
    val status: StateFlow<AddonStatus> = view { it.status }

    /**
     * The settled offer of a READY status; null otherwise and while any ping runs. This and [status] are views of one
     * snapshot, so what is read of both at one moment belongs together. Two reads are two moments: a ping that starts or
     * settles between them (on another thread, or by the reading collector's own check) makes the second newer. So treat
     * null as not ready, and do not combine the two flows, which emit one after the other.
     */
    val limits: StateFlow<AddonLimits?> = view { it.limits }

    /**
     * A [StateFlow] that is a view of the snapshot: its value, its replay and its emissions are [project] of [pingFlow]'s,
     * never stored a second time. Like any StateFlow it emits only when its own value changes. An `onSubscription`
     * action is not run for these views: a collector of a view is projected, not registered with the source.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a library upgrade that changes StateFlow fails to compile here
    private fun <T> view(project: (Ping) -> T): StateFlow<T> = object : StateFlow<T> {
        override val value: T get() = project(pingFlow.value)

        override val replayCache: List<T> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<T>): Nothing {
            pingFlow.map { project(it) }.distinctUntilChanged().collect(collector)
            error("a StateFlow never completes")
        }
    }

    /** The snapshot. An assignment is its publication: a collector resumed by it reads both views of that one value. */
    private var ping: Ping
        get() = pingFlow.value
        set(value) {
            pingFlow.value = value
        }

    private fun live() = isOpen() && scope.isActive

    /** Under the monitor: a settled READY, fresh at [t]; a running flight is never fresh ([Ping.fresh]). */
    private fun ready(t: Long) = ping.status == AddonStatus.READY && ping.fresh(t)

    /** Under the monitor: the running ping, or one reserved here on an open connection. A start is every entry's event. */
    private fun startPing(): Flight? {
        ping.flight?.let { return it }
        if (!live()) return null
        val f = Flight()
        pending += { launch(f) } // queued before the assignment publishes: a collector it resumes queues behind it
        ping = Ping(
            flight = f, everSettled = ping.everSettled,
            status = if (ping.everSettled) AddonStatus.CHECKING else AddonStatus.UNKNOWN,
            settledLimits = ping.settledLimits, limitsGeneration = ping.limitsGeneration,
            stale = ping.stale, settledAt = ping.settledAt,
        )
        reconcileAll()
        return f
    }

    /** Outside the monitor: the reserved ping. One that cannot start still ends, so no flight is left hanging. */
    private fun launch(f: Flight) {
        if (!live()) {
            monitored { abandon(f) }
            return
        }
        // ATOMIC: cancelled before it is dispatched, the body still starts, and so does the finally that ends the flight.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                if (!live()) return@launch
                val answer = api.mediaPing()
                afterPingAnswer()
                val job = currentCoroutineContext().job
                monitored { settle(f, answer, job) }
            } finally {
                monitored { abandon(f) }
            }
        }
    }

    /** Under the monitor: an answer is accepted only for the running flight, from its own live job on an open connection. */
    private fun settle(f: Flight, answer: MediaPing, job: Job) {
        if (ping.flight !== f || !job.isActive || !live()) return // not accepted: the abandonment ends the flight
        ping = Ping(
            everSettled = true, status = answer.status, settledLimits = answer.limits,
            limitsGeneration = if (answer.limits == ping.settledLimits) ping.limitsGeneration else ping.limitsGeneration + 1,
            settledAt = now(),
        )
        reconcileAll()
        pending += { f.result.complete(answer) } // queued last: its waiters run after every start reserved above
    }

    /** Under the monitor: ends a flight that did not settle; a live one returns to UNKNOWN and wakes its waiters. */
    private fun abandon(f: Flight) {
        if (f.result.isCompleted) return
        if (ping.flight === f) { // never a successor's
            // After close this changes neither view: a running flight's status stays as shown, and its limits are null.
            ping = if (live()) ping.copy(flight = null, status = AddonStatus.UNKNOWN) else ping.copy(flight = null)
            if (live()) reconcileAll()
        }
        pending += { f.result.complete(null) }
    }

    // ---- identities ----

    private data class Id(val chat: String, val replyKey: String, val path: String)

    /** What the installed watcher knows of the identity's binding. */
    private sealed interface Binding {
        data object Pending : Binding // its first snapshot is not in: the display stays the replay
        data object Absent : Binding // a snapshot showed no binding
        data object Fault : Binding // the observation failed: its last digest is not trusted, until a retry clears it
        data class Present(val digest: String) : Binding
    }

    /** A reserved job. It starts after the monitor is released; a reservation detached before that is never run. */
    private abstract class Work {
        @Volatile var attached = true
        @Volatile var job: Job? = null
    }

    private class Watcher : Work()

    /** One stamped attempt: number, limits and limits generation are fixed here, before anything is started. */
    private class Attempt(val entry: Entry, val number: Long, val limits: AddonLimits, val limitsGeneration: Long) : Work()

    /** One identity. [reconcile] derives all of its work and its display from these inputs. */
    private class Entry(val id: Id) {
        val messageId = messageIdOf(id.replyKey)
        val format = pictureFormat(id.path)
        val valid get() = messageId != null && format != null
        var counter = 0L // the attempt number: rises on a stamp, a retry, the last departure and a successful repair
        var collectors = 0
        var binding: Binding = Binding.Pending
        var repaired = false // the committed mark: a repair removed the binding; nothing starts until a retry
        var repairing: Any? = null // the token of the repair now deleting: blocks work and shows nothing
        var verdict: AttachmentState? = null // TooLarge, NotPicture, Unavailable or a file-level Failed, until a retry
        var watcher: Watcher? = null
        // The authoritative attempt, or none. A binding, a watcher fault, a retry or a departure revokes it; its job
        // drains on in `running`.
        var attempt: Attempt? = null
        val running = HashSet<Attempt>() // every attempt still running, the authoritative one included
        val state = MutableStateFlow<AttachmentState>(Loading) // the display; the last one is replayed while a snapshot is pending
    }

    // Kept for the connection's lifetime, so an identity's counter and verdict never go back.
    private val entries = HashMap<Id, Entry>()
    private val slots = Semaphore(2)

    private fun entry(id: Id) = entries.getOrPut(id) { Entry(id) }

    /** Under the monitor: Room validated an absence, and no committed mark, provisional repair or kept verdict covers the entry. */
    private fun clear(e: Entry) = e.binding == Binding.Absent && !e.repaired && e.repairing == null && e.verdict == null

    private fun stateOf(id: Id): Flow<AttachmentState> = flow {
        // Every arrival is an event: the status may have expired since this entry's last evaluation.
        val e = monitored { entry(id).also { it.collectors++; reconcile(it) } }
        try {
            emitAll(e.state)
        } finally {
            monitored { if (--e.collectors == 0) depart(e) }
        }
    }

    /**
     * Under the monitor, the last collector left: this demand's generation ends and no job of it survives. A watcher
     * fault is kept: it is a file-side Failed that only a retry clears, not the row leaving the screen.
     */
    private fun depart(e: Entry) {
        e.counter++
        e.watcher?.let(::detach)
        e.watcher = null
        if (e.binding != Binding.Fault) e.binding = Binding.Pending
        e.attempt = null
        e.running.forEach(::detach)
        e.running.clear()
        e.repairing = null
    }

    /** Under the monitor: a start, a settlement or an abandonment of the ping is every demanded entry's event. */
    private fun reconcileAll() {
        entries.values.toList().forEach { reconcile(it) } // a copy: a collector may add an entry from inside
    }

    /**
     * Under the monitor: the one decision for an identity. It reserves what the inputs ask for (a watcher, the shared
     * ping, one attempt) or withholds it, and publishes the display last, so a collector that calls back from that
     * publication finds every reservation installed. Run again with unchanged inputs and clock, it reserves nothing
     * new. One clock value serves the whole evaluation: a status that expires during it either starts a ping or
     * reserves an attempt, so a demanded row is never left Loading with no owner.
     *
     * [resetReplay] is a Retry's: the knowledge is pending and the replay is not a remembered Bound, so the display is
     * the Loading that replaces the replay a Retry may have dismissed. It is published here like any display, after the
     * reservation the Retry made due (the watcher of a cleared fault). Pending knowledge blocks work, so such an
     * evaluation reserves no ping or attempt and always reaches its publication.
     *
     * A closed connection evaluates nothing: a snapshot, an attempt's end or a repair's end after the close may change
     * the inputs (the entry then knows what Room showed) but reserves nothing and publishes no tile. The end of a
     * demand and a job's own retirement still happen where they are made.
     */
    private fun reconcile(e: Entry, resetReplay: Boolean = false) {
        if (!live()) return
        val t = now()
        if (e.collectors > 0 && e.valid) {
            if (e.watcher == null && e.binding != Binding.Fault) installWatcher(e)
            val unblocked = clear(e)
            if (unblocked) {
                if (e.attempt == null && ping.flight == null && ping.status != AddonStatus.ERROR && !ping.fresh(t)) {
                    startPing() // reconciles every entry, this one included
                    return
                }
                if (e.attempt == null && ready(t) && e.format in ping.settledLimits!!.types) reserve(e)
            }
        }
        e.state.value = if (resetReplay) Loading else display(e, t)
    }

    /**
     * Under the monitor: the display is a projection of the inputs at the clock value [t] of this evaluation. It is
     * derived, never stored.
     */
    private fun display(e: Entry, t: Long): AttachmentState {
        if (!e.valid) return Off
        (e.binding as? Binding.Present)?.let { return Bound(it.digest) }
        // The last shown Bound is what a returning collector sees while the new watcher's first snapshot is pending,
        // before a kept verdict and before a committed mark under it. An entry nobody collects is pending as well (its
        // departure made it so) unless a watcher fault stayed behind: so a ping event's visit to an idle entry writes the
        // display it already has, the replay or the fault's own Failed.
        if (e.binding == Binding.Pending && e.state.value is Bound) return e.state.value
        if (e.repaired) return Failed
        e.verdict?.let { return it }
        if (e.binding == Binding.Fault) return Failed
        if (e.binding == Binding.Pending) return e.state.value // the replay, or the initial Loading
        return when {
            ping.status == AddonStatus.ERROR -> Failed
            ping.flight != null || !ping.fresh(t) -> Loading
            ping.status != AddonStatus.READY || e.format !in ping.settledLimits!!.types -> Off
            else -> Loading
        }
    }

    // ---- the binding watcher ----

    /** Under the monitor: one fresh Room observation of the binding; work waits for its first snapshot. */
    private fun installWatcher(e: Entry) {
        e.watcher?.let(::detach)
        val w = Watcher()
        e.watcher = w
        e.binding = Binding.Pending
        pending += { start(w) { watch(e, w) } }
    }

    /**
     * The body of a watcher: it forwards Room's snapshots while it is the installed one. However the observation
     * ends, the finally retires it: a cancellation leaves the knowledge as it is, and any other exit, the observation
     * having ended or having failed in any way (SQL or not), is a fault. So an observation that keeps failing is
     * never relaunched in a loop: the entry shows a recoverable Failed until a retry.
     */
    private suspend fun watch(e: Entry, w: Watcher) {
        val job = currentCoroutineContext().job
        try {
            if (!monitored { e.watcher === w && live() }) return
            val messageId = e.messageId ?: return
            db.agentFileDao().observe(e.id.chat)
                .map { list -> list.firstOrNull { it.messageId == messageId && it.path == e.id.path }?.digest }
                .distinctUntilChanged()
                .collect { digest -> monitored { sample(e, w, digest) } }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // A failure of the observation is not thrown on: the finally makes it the entry's fault.
        } finally {
            monitored { retire(e, w, fault = job.isActive) } // cancelled: detached already, or closed: nothing more is published
        }
    }

    /**
     * Under the monitor: a snapshot counts only from the installed watcher. A binding revokes the attempt installed
     * before it, as a retry does: the job drains on in [Entry.running] and can no longer act for the entry.
     */
    private fun sample(e: Entry, w: Watcher, digest: String?) {
        if (e.watcher !== w) return
        e.binding = if (digest == null) Binding.Absent else Binding.Present(digest)
        if (digest != null) e.attempt = null
        reconcile(e)
    }

    /**
     * Under the monitor: a watcher that ended while it was still the installed one. A failure on an open connection
     * distrusts its last digest and shows a recoverable Failed, and revokes the attempt installed before it, as a
     * binding does: nothing that attempt decides later, a verdict or a readback, clears the fault. Only a retry does.
     * A cancellation after close changes no display.
     */
    private fun retire(e: Entry, w: Watcher, fault: Boolean) {
        if (e.watcher !== w) return
        e.watcher = null
        w.attached = false
        e.binding = if (fault && live()) Binding.Fault else Binding.Pending
        if (e.binding == Binding.Fault) e.attempt = null // its job drains on, and can no longer act for the entry
        reconcile(e)
    }

    // ---- reserved jobs ----

    /** Under the monitor: [w] is detached, so it counts no more; its job is cancelled once the monitor is released. */
    private fun detach(w: Work) {
        w.attached = false
        pending += { w.job?.cancel() }
    }

    /** Outside the monitor: starts a reserved job in this scope. */
    private fun start(w: Work, body: suspend () -> Unit) {
        if (!w.attached) return // detached before its start: nothing is run
        // ATOMIC: cancelled before it is dispatched, the body still starts, and its finally retires the reservation.
        scope.launch(start = CoroutineStart.ATOMIC) { body() }.also { job ->
            w.job = job
            if (!w.attached) job.cancel() // detached meanwhile: the departure found no job to cancel
        }
    }

    // ---- retry ----

    private fun retryOf(id: Id) {
        monitored {
            if (!live()) return@monitored // a closed connection: as a repair's claim, a Retry is refused, and changes nothing
            val e = entry(id)
            // A Failed that an ERROR status explains (no mark, provisional repair, verdict or fault behind it) makes
            // this Retry check the add-on.
            val statusFailed = e.state.value == Failed && !e.repaired && e.repairing == null && e.verdict == null &&
                e.binding != Binding.Fault && ping.status == AddonStatus.ERROR
            e.counter++ // ends the authority of the current attempt; a request it already sent is not cancelled
            e.attempt = null
            e.repaired = false
            e.repairing = null
            e.verdict = null
            if (e.binding == Binding.Fault) e.binding = Binding.Pending // the fault is cleared: a new watcher is due
            // While the knowledge is pending the display is the replay, which may be a Failed this Retry just dismissed:
            // the pending snapshot owns the row now, and a Loading is what it shows. The evaluation owns that Loading: it
            // reserves what the Retry made due, the watcher of a cleared fault, and publishes the Loading last. A
            // remembered Bound is no dismissed replay: binding first, it stays what the row shows.
            reconcile(e, resetReplay = e.valid && e.binding == Binding.Pending && e.state.value !is Bound)
            if (statusFailed) startPing()
        }
    }

    // ---- repair ----

    private fun repairOf(id: Id, digest: String, generation: Long) {
        val messageId = messageIdOf(id.replyKey) ?: return
        // A reserved start, like every other: called from inside a publication, it launches after the outermost unlock.
        monitored { pending += { startRepair(id, messageId, digest, generation) } }
    }

    /** Outside the monitor: the reserved repair, started in this scope. Its claim and its end are under the repository lock. */
    private fun startRepair(id: Id, messageId: Long, digest: String, generation: Long) {
        scope.launch {
            withRepositoryLock {
                val job = currentCoroutineContext().job
                val (e, token) = monitored {
                    val e = entry(id)
                    val claimed = live() && job.isActive && e.counter == generation && e.collectors > 0
                    if (!claimed) null else {
                        val token = Any()
                        e.repairing = token // provisional: it blocks work, and only a deleted row commits the mark
                        reconcile(e)
                        e to token
                    }
                } ?: return@withRepositoryLock
                var deleted = false
                try {
                    try {
                        deleted = db.agentFileDao().deleteIf(id.chat, messageId, id.path, digest) == 1
                    } catch (_: SQLException) {
                        // counts as zero rows
                    } finally {
                        afterDelete(id.path)
                    }
                } finally {
                    monitored { endRepair(e, token, generation, deleted, job.isActive) } // cancellation included
                }
            }
        }
    }

    /** Under the monitor: the end of a repair is a reconciliation. Only a live, still-owned one-row deletion commits the mark. */
    private fun endRepair(e: Entry, token: Any, generation: Long, deleted: Boolean, active: Boolean) {
        if (e.repairing === token) e.repairing = null // only its own token
        if (deleted && active && live() && e.counter == generation) {
            e.repaired = true // the mark it owed: nothing starts until a retry
            e.counter++
        }
        reconcile(e)
    }

    // ---- the attempt (spec 6.3, steps 5 to 10) ----

    /** What an attempt's body decided; its exit hands it to [finish]. */
    private sealed interface Outcome {
        data object None : Outcome // nothing to apply: stale, dropped, cancelled, or left to the reconciliation
        data class Verdict(val state: AttachmentState) : Outcome
        data object Readback : Outcome // committed, or Room has a binding: read back if still entitled at [finish]
    }

    private sealed interface Admission {
        data object Committed : Admission
        data object Dropped : Admission // closed, cancelled, attempt not current, no collector, or the entry blocked
        data object Recheck : Admission // not a fresh READY, or the limits generation moved
        data object ChatGone : Admission // chat row missing, hidden or being deleted
        data object AlreadyBound : Admission // a binding for this identity exists
    }

    /** Under the monitor: this attempt is still the installed one with the current number. */
    private fun current(a: Attempt) = a.entry.attempt === a && a.number == a.entry.counter

    /** Under the monitor: [a] is [current], its job runs, the connection is open and the entry is demanded. */
    private fun mayAct(a: Attempt, job: Job) = current(a) && job.isActive && live() && a.entry.collectors > 0

    /**
     * Under the monitor: [a] may still act for its entry. It [mayAct], the entry is [clear] (so no binding, mark,
     * provisional repair, verdict or watcher fault blocks it), and the offer is the one it was stamped with. Checked
     * wherever an attempt acts: before its request is sent, at a route 404 and before a verdict is kept. The admission's
     * claims test the same conditions in their fixed order.
     */
    private fun entitled(a: Attempt, job: Job) =
        mayAct(a, job) && clear(a.entry) && ping.limitsGeneration == a.limitsGeneration

    /** Under the monitor: stamps and installs one attempt; its job starts only after the monitor is released. */
    private fun reserve(e: Entry) {
        val a = Attempt(e, ++e.counter, ping.settledLimits!!, ping.limitsGeneration)
        e.attempt = a
        e.running += a
        pending += { start(a) { attempt(a) } }
    }

    /** The body of one attempt: steps 6 to 9. Whatever way it ends, [finish] retires it. */
    private suspend fun attempt(a: Attempt) {
        var outcome: Outcome = Outcome.None
        val job = currentCoroutineContext().job
        try {
            if (monitored { current(a) && live() }) outcome = fetch(a) // else: superseded or detached before this body ran
        } finally {
            monitored { finish(a, outcome, job) } // the job's activity is read inside, under the monitor
        }
    }

    /**
     * Under the monitor, on every exit of an attempt's body: it retires exactly its own reservation, then applies what
     * it decided, and only if it is still the installed attempt with the current number, its job active (read here, so a
     * cancellation that won the monitor is seen), on an open connection with demand; a verdict, and the new
     * observation of a readback, also need a validated absence that no mark, provisional repair or verdict covers,
     * under the limits the attempt was stamped with. Then it reconciles, so a stale completion neither retires, fails
     * nor starts anything for a successor.
     */
    private fun finish(a: Attempt, outcome: Outcome, job: Job) {
        val e = a.entry
        // Revoked by a binding or a watcher fault, superseded by a retry or detached by a departure: nothing it decided
        // is applied.
        if (e.attempt !== a) {
            e.running.remove(a)
            return
        }
        val kept = entitled(a, job)
        e.attempt = null // retired before anything it decided becomes visible
        e.running.remove(a)
        when (outcome) {
            // A readback replaces the observation only for an attempt that is still entitled, by the predicate a verdict
            // needs as well: a write past its claim is complete, but a new observation is the entry's decision, not part
            // of the write. An attempt whose offer changed, or whose entry is blocked or pending, replaces none: it has
            // retired, and the evaluation decides (under a changed READY offer a successor finds the binding by its own
            // lookup and reads back; a pending observation delivers by itself; a blocked entry waits for what blocks it).
            // A watcher fault or a binding revoked that attempt, so no readback of an older one clears the fault.
            Outcome.Readback -> if (kept) installWatcher(e)
            is Outcome.Verdict -> if (kept) e.verdict = outcome.state
            Outcome.None -> {}
        }
        reconcile(e)
    }

    /**
     * Steps 6 to 9 for one stamped attempt. The permit covers the lookup, the request and the admission; the ping a
     * route 404 waits for is decided once the permit is returned.
     */
    private suspend fun fetch(a: Attempt): Outcome {
        val e = a.entry
        val path = e.id.path
        val job = currentCoroutineContext().job
        var failure: ApiError? = null
        beforeSlot(path)
        val outcome = slots.withPermit {
            currentCoroutineContext().ensureActive()
            // Step 7: no binding (one in Room is read back if still entitled, see [finish]), then the attempt's own
            // authority: still installed and entitled, under a fresh READY with the limits it was stamped with.
            val bound = try {
                db.agentFileDao().get(e.id.chat, e.messageId!!, path) != null
            } catch (_: SQLException) {
                return@withPermit Outcome.Verdict(Failed) // a failed read is this attempt's file-level Failed
            }
            if (bound) return@withPermit Outcome.Readback
            if (!monitored { entitled(a, job) && readyNow() }) {
                return@withPermit Outcome.None // step 1 again, by reconciliation
            }
            val answer = try {
                api.mediaFile(path, a.limits)
            } catch (x: ApiError) {
                afterAnswer(path)
                failure = x
                return@withPermit null
            }
            afterAnswer(path)
            admit(a, answer)
        }
        return outcome ?: refused(a, failure!!)
    }

    /** Step 9, the response table of spec 5.3. The route 404 first waits for its own ping. */
    private suspend fun refused(a: Attempt, x: ApiError): Outcome {
        val http = x as? ApiError.Http ?: return Outcome.Verdict(Failed)
        return when (http.status) {
            404 -> if (http.code == "file_unavailable") Outcome.Verdict(AttachmentState.Unavailable) else route(a)
            413 -> Outcome.Verdict(AttachmentState.TooLarge)
            415 -> Outcome.Verdict(AttachmentState.NotPicture)
            else -> Outcome.Verdict(Failed)
        }
    }

    /**
     * The route may be gone. In one monitor step an attempt that is still entitled marks the status stale and takes the
     * one flight (running, or started here), then decides from that flight's own answer: READY is a file-level Failed.
     * This attempt sends no second request.
     */
    private suspend fun route(a: Attempt): Outcome {
        val job = currentCoroutineContext().job
        val flight = monitored {
            if (!entitled(a, job)) null else {
                ping = ping.copy(stale = true)
                startPing()
            }
        } ?: return Outcome.None
        return if (flight.result.await()?.status == AddonStatus.READY) Outcome.Verdict(Failed) else Outcome.None
    }

    /**
     * The ordered checks of the commit; null admits. Under the repository lock and the monitor: open, active, current
     * and demanded (and the entry [clear]), then fresh with the stamped limits generation, before the reads.
     */
    private fun claim(a: Attempt, job: Job): Admission? = monitored {
        val e = a.entry
        when {
            !isOpen() || !job.isActive || !current(a) || e.collectors == 0 || !clear(e) -> Admission.Dropped
            !readyNow() || ping.limitsGeneration != a.limitsGeneration -> Admission.Recheck
            else -> null
        }
    }

    /** The commit (spec 6.4) under the repository lock; only the admitted write is shielded. */
    private suspend fun admit(a: Attempt, file: MediaFile): Outcome {
        val e = a.entry
        val (chat, _, path) = e.id
        val messageId = e.messageId!!
        val job = currentCoroutineContext().job
        val outcome = try {
            withRepositoryLock {
                claim(a, job)?.let { return@withRepositoryLock it }
                val s = db.sessionDao().get(chat)
                if (s == null || s.hidden || isBeingDeleted(chat)) return@withRepositoryLock Admission.ChatGone
                if (db.agentFileDao().get(chat, messageId, path) != null) return@withRepositoryLock Admission.AlreadyBound
                // The linearization point: a retry or a departure before this claim wins; a cancellation after it may
                // lose to the commit.
                claim(a, job)?.let { return@withRepositoryLock it }
                withContext(NonCancellable) {
                    val digest = imageStore.put(file.bytes) { isOpen() } ?: return@withContext Admission.Dropped
                    beforeInsert(path)
                    db.agentFileDao().insert(AgentFileEntity(chat, messageId, path, digest))
                    afterInsert(path)
                    Admission.Committed
                }
            }
        } catch (_: IOException) {
            null // a file put wrote and no binding names is left to the image collection: another binding may share it
        } catch (_: SQLException) {
            null
        }
        return when (outcome) {
            Admission.Committed, Admission.AlreadyBound -> Outcome.Readback
            Admission.Dropped, Admission.Recheck -> Outcome.None
            Admission.ChatGone, null -> Outcome.Verdict(Failed)
        }
    }
}
