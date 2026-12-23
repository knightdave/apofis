package pl.rycerz.apofis.sync

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.SessionDto
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.ArchivedOtherEntity
import pl.rycerz.apofis.db.SessionEntity

/** One list row as the reader keeps it: compact, never a SessionEntity. */
internal data class Sighting(
    val id: String, val root: String?, val lineage: List<String>, val source: String,
    val hidden: Boolean, val archived: Boolean, val pinned: Boolean, val child: Boolean, val app: Boolean,
    val label: String, val messageCount: Int, val startedAt: Double, val lastActive: Double?,
) {
    /** What two sightings of one id must agree on to be one identity; the other fields are metadata. */
    val identity: List<Any?> get() = listOf(source, root, lineage.toSet(), hidden, child, archived)
}

/**
 * One raw listed id of one refresh: the sighting shown, whether incompatible repeats disputed it, and one mutable distinct
 * union of every id any of them advertised (added to in place, never recopied per repeat).
 */
internal class Seen(var shown: Sighting, var disputed: Boolean, val ids: MutableSet<String>)

internal fun SessionDto.sighting() = Sighting(
    id = id, root = lineageRootId, lineage = lineageIds, source = source,
    hidden = hidden, archived = archived, pinned = pinned,
    child = isChild,
    app = isAppSession(copy(hidden = false, lineageIds = emptyList())) && lineageIds.none(::isReservedId),
    label = label(),
    messageCount = messageCount, startedAt = startedAt, lastActive = lastActive,
)

/**
 * Compatible repeats show their newest metadata; every display field takes part, so page order never decides.
 * The last tie breaker prefers a known activity time: lastActive=null, startedAt=2 and lastActive=2,
 * startedAt=2 would otherwise compare equal and expose different entries.
 */
private val NEWEST: Comparator<Sighting> =
    compareBy<Sighting>({ it.lastActive ?: it.startedAt }, { it.startedAt }, { it.messageCount }, { it.pinned }, { it.label }, { it.lastActive != null })

/**
 * Whether [s] repeats the identity of [old], a sighting already charged: [Sighting.identity] compared without copying the
 * aliases of [s] (a set, so a permutation or a repeated alias is the same identity).
 */
private fun sameIdentity(old: Sighting, s: Sighting): Boolean {
    if (s.source != old.source || s.root != old.root || s.hidden != old.hidden || s.child != old.child || s.archived != old.archived) return false
    val aliases = old.lineage.toSet()
    val met = HashSet<String>() // only aliases of [old]: never larger than its charged set
    for (alias in s.lineage) {
        if (alias !in aliases) return false
        met += alias
    }
    return met.size == aliases.size
}

/** The reader's additional bookkeeping limits per refresh. */
internal const val READER_MAX_IDENTITIES = 25_000
internal const val READER_MAX_CLAIMS = 100_000
internal const val READER_MAX_PAYLOAD = 8L * 1024 * 1024

/** One offered identity as partition left it, with its presentation key, before the index gives it a lease. */
internal class Candidate(val seen: Seen, val key: String)

/**
 * The drawer's presentation key: its own namespace, then 32 hex digits of the id's SHA-256, so no API takes
 * it as an id; a String, so the lazy list can key by it; stable across refreshes; in memory only. Hex-encoded through a
 * table, never a formatter per byte; computed by the index off Main, only for offered ids, which are safe.
 */
internal fun otherKey(id: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
    val out = CharArray(32)
    for (i in 0 until 16) {
        val b = digest[i].toInt() and 0xff
        out[2 * i] = HEX[b ushr 4]
        out[2 * i + 1] = HEX[b and 15]
    }
    return "other:" + String(out)
}

private const val HEX = "0123456789abcdef"

/** UTF-8 size of [s] without encoding it; past [limit] it stops at limit + 1 (every UTF-16 unit is at least one byte). */
private fun utf8Size(s: String, limit: Long): Long {
    if (s.length > limit) return limit + 1
    var n = 0L
    for (c in s) n += when {
        c.code < 0x80 -> 1
        c.code < 0x800 || c.isSurrogate() -> 2 // a surrogate pair is 2 + 2 = 4 bytes
        else -> 3
    }
    return n
}

/**
 * The list sightings of one refresh, one [Seen] per raw id, the ids exact replies named ([vetoes]: a veto only, never an
 * entry or a label) and the own claims ([own]). Fed before the pager's first-wins map, so every page counts, the repeated
 * last one too. Bounded by READER_MAX_*, each checked before anything is added or copied; an overflow or
 * any fault marks it [broken] and frees what it holds: that refresh publishes no Other, and the own refresh never sees it.
 */
internal class Sightings(
    private val maxIdentities: Int = READER_MAX_IDENTITIES,
    private val maxClaims: Int = READER_MAX_CLAIMS,
    private val maxPayload: Long = READER_MAX_PAYLOAD,
) {
    private val byId = LinkedHashMap<String, Seen>()
    val vetoes = HashSet<String>()
    var own: Set<String> = emptySet()
        private set
    var broken = false
        private set
    private var claims = 0L
    private var payload = 0L
    val all: Collection<Seen> get() = byId.values

    fun observe(page: List<SessionDto>) = guard {
        for (dto in page) {
            val s = dto.sighting()
            val old = byId[s.id]
            when {
                old == null -> {
                    if (byId.size >= maxIdentities) throw Overflow
                    charge(0) { size -> size(s.id) + size(s.root.orEmpty()) + size(s.source) + size(s.label) }
                    val ids = LinkedHashSet<String>()
                    claim(ids, s.id)
                    s.root?.let { claim(ids, it) } // an empty root or alias is kept, so validation sees it
                    val aliases = LinkedHashSet<String>()
                    for (alias in s.lineage) {
                        charge(0) { size -> size(alias) } // count every occurrence
                        claim(ids, alias)
                        aliases += alias
                    }
                    byId[s.id] = Seen(s.copy(lineage = aliases.toList()), false, ids)
                }
                old.disputed || !sameIdentity(old.shown, s) -> {
                    old.disputed = true
                    s.root?.let { unite(old.ids, it) }
                    for (alias in s.lineage) unite(old.ids, alias) // the one union of this id, in place
                }
                NEWEST.compare(s, old.shown) > 0 -> {
                    charge(0) { size -> size(s.label) }
                    old.shown = old.shown.copy(pinned = s.pinned, label = s.label, messageCount = s.messageCount, startedAt = s.startedAt, lastActive = s.lastActive)
                }
            }
        }
    }

    fun veto(dto: SessionDto) = guard {
        unite(vetoes, dto.id)
        dto.lineageRootId?.let { unite(vetoes, it) }
        for (id in dto.lineageIds) unite(vetoes, id)
    }

    /** Own claims of the rows read before and after the commit, charged before the set is built. */
    fun claimOwn(before: List<SessionEntity>, after: List<SessionEntity>) = guard {
        for (rows in listOf(before, after)) for (r in rows) {
            charge(3 + r.lineageIds.count { it == ',' }) { size -> size(r.key) + size(r.currentId) + size(r.lineageIds) }
        }
        own = claimsOf(before) + claimsOf(after)
    }

    /** The offered identities with their presentation keys; two with one key are both left out. Off Main. */
    fun offer(): List<Candidate> {
        val offered = partition(byId.values, own, vetoes).map { Candidate(it, otherKey(it.shown.id)) }
        val keys = offered.groupingBy { it.key }.eachCount()
        return offered.filter { keys.getValue(it.key) == 1 }
    }

    /** One claim for [id], counted before it is added to [ids], unless [ids] holds it already; its text is charged by the caller. */
    private fun claim(ids: MutableSet<String>, id: String) {
        if (id !in ids) {
            charge(1) { 0L }
            ids += id
        }
    }

    /** One claim and the text of [id], charged before it is added to [ids], unless [ids] holds it already. */
    private fun unite(ids: MutableSet<String>, id: String) {
        if (id !in ids) {
            charge(1) { size -> size(id) }
            ids += id
        }
    }

    /**
     * Adds [n] claim associations and the UTF-8 payload [measure] computes, refused before anything is added: the count is
     * checked first, and each field is measured against what is left, so no encoded copy of a large field is ever made.
     */
    private inline fun charge(n: Int, measure: ((String) -> Long) -> Long) {
        if (claims + n > maxClaims) throw Overflow
        val left = maxPayload - payload
        val bytes = measure { utf8Size(it, left) }
        if (bytes > left) throw Overflow
        claims += n
        payload += bytes
    }

    private inline fun guard(block: () -> Unit) {
        if (broken) return
        try {
            block()
        } catch (_: Exception) {
            broken = true
            byId.clear()
            vetoes.clear()
            own = emptySet()
        }
    }

    private object Overflow : Exception()
}

/** Claims counted over every sighting first; then the offered ones. No removal frees an id. */
internal fun partition(seen: Collection<Seen>, own: Set<String>, vetoes: Set<String>): List<Seen> {
    val claims = HashMap<String, Int>()
    for (s in seen) for (id in s.ids) if (isSafeId(id)) claims[id] = (claims[id] ?: 0) + 1
    return seen.filter { s ->
        val c = s.shown
        // Order matters: getValue is reached only once every id is safe, so counted.
        !s.disputed && !c.app && !c.hidden && !c.child && s.ids.all(::isSafeId) &&
            s.ids.none { it in own || it in vetoes || claims.getValue(it) > 1 } &&
            (c.messageCount > 0 || c.pinned || c.label.isNotEmpty())
    }
}

/**
 * One admission lease: issued fresh when an identity is newly offered, kept only across continuous, compatible offers by the
 * same index (same issuer, raw id, source, root, supplied aliases, hidden, child and archived), and retired for good on
 * omission, dispute, own overlap, a failed, closed or offline admission or an incompatible identity. Label, activity, count or
 * pin changes alone keep it. Opaque: its issuer is a plain token, never the index.
 *
 * Every synchronous reader handoff under this lease (a Copy, the accessibility selection action, a safe link) is made inside
 * [commit], and only while the lease is live. [retire] closes the lease to every later commit without waiting; [settle], called
 * after it outside the index's guard, the repository lock and any Room transaction, returns once a commit that entered before
 * the retirement has finished its handoff. So after the retiring call returns no handoff under this lease begins, and one that
 * entered while live completes.
 */
class OtherLease internal constructor(internal val issuer: Any) {
    private val ended = AtomicBoolean(false)
    private val section = Any() // held only across one commit: its admission reads and one synchronous handoff

    /** Set by the index before the retiring call returns; read at every commit decision, never cleared. */
    internal val retired: Boolean get() = ended.get()

    /** Under the index's guard. Never waits: from here on every commit of this lease is refused. */
    internal fun retire() = ended.set(true)

    /**
     * After [retire], outside the index's guard, the repository lock and any Room transaction: returns once a commit that
     * entered before the retirement has left. That is at most the rest of one synchronous handoff, for as long as its platform
     * call takes, on the thread that makes it; never a suspension, a composition or a dispatch.
     */
    internal fun settle() = synchronized(section) {}

    /**
     * The one commit point of a synchronous reader handoff. Inside this lease's section, [admitted] (the attempt's own checks,
     * which must only read) and then this lease's liveness are read; only if both hold does [handoff] run, still inside, so the
     * section is held across it. [handoff] is the synchronous platform call or stock selection apply and nothing else: whatever
     * it hands over is extracted and built before. It must not retire a lease. False when refused. An exception of [handoff]
     * leaves the section and propagates.
     */
    internal fun commit(admitted: () -> Boolean, handoff: () -> Unit): Boolean = synchronized(section) {
        if (!admitted() || ended.get()) false else {
            handoff()
            true
        }
    }

    override fun toString() = "OtherLease"
}

/**
 * The settlement batch of one call: the leases it retires under the index's guard, and the ones an earlier call retired that no
 * drain has yet proved settled. Drained by [OtherIndex.settle] outside the index's guard, the repository lock and any Room
 * transaction: by the index itself for its own paths, by refreshSessions after the repository lock for a refresh's
 * publication or clear. Only the index adds to it.
 */
internal class RetiredLeases {
    private val leases = LinkedHashSet<OtherLease>()

    /** Under the index's guard: retires [lease] (never waits) and keeps it for the drain. */
    fun add(lease: OtherLease) {
        lease.retire()
        leases += lease
    }

    /** Under the index's guard: leases an earlier call already retired, kept for the drain and never retired again. */
    fun carry(earlier: Collection<OtherLease>) {
        leases += earlier
    }

    /**
     * Outside the index's guard, the repository lock and any Room transaction: acquires each distinct lease's section once,
     * so it returns once no commit of these leases that entered before their retirement is still handing off. Returns the
     * leases it proved settled.
     */
    fun drain(): Set<OtherLease> {
        leases.forEach { it.settle() }
        return leases
    }
}

/**
 * A read handle: one offered identity of one index, with its [lease]. A newly offered identity
 * gets a new handle; a handle equals only itself, so a handle of an earlier offer never names a later one. No own API takes
 * it; its id leaves it only at the bounded read transport ([requestSegment], called from OtherRead.kt alone): no public
 * member returns a string that contains the id. [key] is a presentation key for the drawer's lazy list, never a
 * permission: the clicked value is the handle. Its text never shows the id.
 */
class OtherRef internal constructor(private val id: String, internal val lease: OtherLease, val key: String) {
    internal fun requestSegment() = id

    override fun toString() = "OtherRef"
}

/** One offered conversation of another client: a read-only display value. [label] "" means the neutral fallback. No id, alias, claim or issuer service. */
data class OtherEntry(
    val ref: OtherRef, val label: String, val pinned: Boolean, val archived: Boolean,
    val startedAt: Double, val lastActive: Double?,
) {
    override fun toString() = "OtherEntry" // never a title or an id in a message or a log
}

/** The one immutable publication of an index: membership and eligibility together, replaced whole, only by the index. */
class OtherPublication internal constructor(val version: Long, val entries: List<OtherEntry>) {
    override fun toString() = "OtherPublication"
}

/**
 * The reader's whole view of the index: the published display entries, for repaint only, and
 * one question port for the action boundaries. A question carries only a handle, its lease and a Boolean reply; the graph's
 * index answers it while a host is attached (OtherIndex.host). No host, a closed graph, a closed port or a cancelled host
 * answers false. Nothing reachable from it is the index, a database, a DAO, a raw id or a function of the index.
 */
class OtherAdmission internal constructor(private val publication: StateFlow<OtherPublication?>) {
    private class Ask(val ref: OtherRef, val lease: OtherLease, val reply: CompletableDeferred<Boolean>)

    // A question the channel handed to a host that was cancelled before taking it is denied by the channel itself.
    private val asks = Channel<Ask>(Channel.UNLIMITED, onUndeliveredElement = { it.reply.complete(false) })
    private val serving = AtomicInteger()
    private val book = Any() // guards shut and outstanding only: nothing is completed, sent, awaited or locked inside it
    private var shut = false
    private val outstanding = HashSet<Ask>() // unanswered questions whose callers have not left

    /** The entry [ref] names in the current publication, for display (repaint) only; never the permission for a read. */
    fun watch(ref: OtherRef): Flow<OtherEntry?> = publication.map { p -> p?.entries?.firstOrNull { it.ref === ref } }.distinctUntilChanged()

    /**
     * The decision at an action boundary (a tap, before and after each page, after mapping): true only if [lease] is [ref]'s
     * live lease in the current publication, the graph is open, the connectivity sample is online and no committed own row
     * is found by the per-id lookups. At most three passes, another only if a refresh replaced the offer under the same
     * lease during the previous pass. A write after its id was checked can cross the decision. Never throws but cancellation.
     */
    suspend fun confirm(ref: OtherRef, lease: OtherLease): Boolean {
        if (serving.get() == 0) return false
        val ask = Ask(ref, lease, CompletableDeferred())
        synchronized(book) {
            if (shut) return false
            outstanding += ask
        }
        try {
            ask.reply.invokeOnCompletion { synchronized(book) { outstanding.remove(ask) } }
            if (asks.trySend(ask).isFailure) return false
            if (serving.get() == 0) ask.reply.complete(false) // the last host left meanwhile: nobody will take it
            val allowed = ask.reply.await()
            return allowed && !lease.retired && synchronized(book) { !shut }
        } finally {
            synchronized(book) { outstanding -= ask } // answered, denied or given up by its caller: never kept past this call
        }
    }

    /** Run by the index's host loop: answers every question in turn; a cancelled host denies the question it holds, and the last host to leave denies every waiting one. */
    internal suspend fun serve(decide: suspend (OtherRef, OtherLease) -> Boolean): Nothing {
        serving.incrementAndGet()
        var held: Ask? = null
        try {
            for (ask in asks) {
                held = ask
                currentCoroutineContext().ensureActive()
                val allowed = decide(ask.ref, ask.lease)
                currentCoroutineContext().ensureActive()
                ask.reply.complete(allowed)
                held = null
            }
            awaitCancellation()
        } finally {
            held?.reply?.complete(false)
            if (serving.decrementAndGet() == 0) denyWaiting()
        }
    }

    /** At the index's close: no question is taken again, and every waiting one is denied. */
    internal fun close() {
        val unanswered = synchronized(book) {
            shut = true
            outstanding.toList().also { outstanding.clear() }
        }
        asks.close()
        unanswered.forEach { it.reply.complete(false) } // waiting, handed over or being decided: the first completion wins
        denyWaiting()
    }

    private fun denyWaiting() {
        while (true) asks.tryReceive().getOrNull()?.reply?.complete(false) ?: break
    }

    override fun toString() = "OtherAdmission"
}

/** The list row of an archived chat as [OtherIndex.recall] gives it to the partition. */
private fun ArchivedOtherEntity.toDto() = SessionDto(
    id = id, source = source, title = label, pinned = false, archived = true, hidden = false, startedAt = startedAt,
    lastActive = lastActive, messageCount = 1, preview = null, lineageRootId = root.takeIf { it != id },
)

/** The maximum number of passes over the ids in one decision; a decision whose offer is republished during every one of them is denied. */
private const val DECISION_READS = 3

/**
 * One connection's admission authority for other clients' listed conversations:
 * one immutable publication, made by the refresh that last committed and replaced whole; none before the first, after a
 * refresh that did not publish, after a known loss of connectivity or a failed own-claims read, or once closed. In memory
 * only. [publish] and [clear] run under the repository lock, so they follow the order the refreshes held it; [close] wins
 * over any later publication. A lease is retired under [lock] without waiting, kept pending until a drain proves it
 * settled, and drained outside [lock], the repository lock and any Room transaction, by its retiring call and by every
 * later withdrawal that finds it still pending: each such call returns only after a reader handoff that entered its
 * commit while the lease was live has finished. The reader gets [admission] only, never this object. Launches nothing:
 * its host loop runs in the coroutine of whoever attaches it (LogPrivacyTest.connectionIdle waits for a connection scope
 * to have no child, and that test builds Connected with the default index).
 */
class OtherIndex(private val db: AppDatabase) {
    /** One live offer's claims: private to this file, never handed out. */
    private class ClaimedEntry(val entry: OtherEntry, val shown: Sighting, val ids: Set<String>)

    private val token = Any() // the issuer of this index's leases: a lease never refers to the index itself
    private val lock = Any() // guards every field below; never held across a suspension
    private var claimed: Map<OtherLease, ClaimedEntry> = emptyMap()
    private val pending = HashSet<OtherLease>() // retired, not yet proved settled by a drain; never handed out
    private var version = 0L
    private var closed = false
    private var online: Boolean? = null // the attached hosts' connectivity sample; null: unknown
    private var lossEpoch = 0L // one more for every known loss: a refresh begun before it issues nothing
    private var hosts = 0
    private val publication = MutableStateFlow<OtherPublication?>(null)

    /** The reader's port: the publication, read-only, and the question port this index serves. */
    val admission = OtherAdmission(publication.asStateFlow())

    /** The token the graph's read source is bound to: a plain token, never this index. */
    internal val issuer: Any get() = token

    /** At the start of a refresh, under the repository lock: the ticket its publication must still match. */
    internal fun begin(): Long = synchronized(lock) { lossEpoch }

    /**
     * Outside [lock], the repository lock and any Room transaction: drains every lease of [retired] on this thread, each by
     * acquiring its section itself (never by waiting for another caller), then takes [lock] briefly to forget the leases it
     * proved settled. Removal is idempotent. Called by [guarded] and by refreshSessions.
     */
    internal fun settle(retired: RetiredLeases) {
        val settled = retired.drain()
        if (settled.isNotEmpty()) synchronized(lock) { pending.removeAll(settled) }
    }

    /**
     * Runs [block] under [lock] with the collector of what it retires; once the lock is released, before this returns, every
     * lease in it is drained. Not used under the repository lock: a refresh passes its own collector (publish, clear).
     */
    private inline fun <T> guarded(block: (RetiredLeases) -> T): T {
        val retired = RetiredLeases()
        try {
            return synchronized(lock) { block(retired) }
        } finally {
            settle(retired)
        }
    }

    /**
     * Under the repository lock, after the own commit, while open. The partition and the keys run off Main; the decision is
     * made under [lock], against the same graph-open state close() sets, with the caller's job still active, no known loss
     * since [ticket] and a connectivity sample that is not false. The leases it drops are retired into [retired], with every
     * lease still pending, which the caller drains through [settle] after the repository lock is released. False when nothing
     * was published.
     */
    internal suspend fun publish(seen: Sightings, ticket: Long, current: () -> Boolean, retired: RetiredLeases): Boolean {
        val job = currentCoroutineContext()[Job]
        val offered = try {
            if (seen.broken) null else withContext(Dispatchers.Default) { seen.offer() }
        } catch (e: CancellationException) {
            // The one suspension the reader adds after the own commit, where the base has none: the caller's own cancellation,
            // reported by the dispatch back, is no publication, and its job stays cancelled, so its next suspension
            // throws exactly as at the base. Any other cancellation is rethrown; neither is a bookkeeping failure.
            if (job?.isActive != false) throw e
            null
        } catch (_: Exception) {
            null
        }
        return synchronized(lock) {
            if (offered == null || closed || ticket != lossEpoch || online == false || job?.isActive == false || !current()) {
                return@synchronized false
            }
            val kept = claimed.values.associateBy { it.shown.id }
            val next = LinkedHashMap<OtherLease, ClaimedEntry>()
            for (c in offered) {
                val s = c.seen.shown
                // A continuous, compatible offer keeps its handle and lease; any other gets fresh ones.
                val ref = kept[s.id]?.takeIf { it.shown.identity == s.identity }?.entry?.ref ?: OtherRef(s.id, OtherLease(token), c.key)
                next[ref.lease] = ClaimedEntry(OtherEntry(ref, s.label, s.pinned, s.archived, s.startedAt, s.lastActive), s, c.seen.ids)
            }
            replace(next, retired)
            true
        }
    }

    /**
     * Under the repository lock, before [publish]: the server's list leaves out an archived chat that is not pinned, so one
     * archived here ([setArchived]) is added to [seen] from its record while nothing of it is listed. Once it is listed as
     * not archived, under any id of its lineage, its record goes.
     */
    internal suspend fun recall(listed: Collection<SessionDto>, seen: Sightings) {
        val records = db.archivedOtherDao().all().ifEmpty { return }
        fun idsOf(rows: Collection<SessionDto>) = rows.flatMapTo(HashSet()) { it.lineageIds + it.id + sessionKeyOf(it) }
        val any = idsOf(listed)
        val back = idsOf(listed.filter { !it.archived })
        for (r in records) {
            fun within(ids: Set<String>) = r.id in ids || r.root in ids
            if (within(back)) db.archivedOtherDao().delete(r.root) else if (!within(any)) seen.observe(listOf(r.toDto()))
        }
    }

    /**
     * Archives or unarchives [ref]'s chat on the server through [patch], which is given its id: the one change the app makes
     * to a chat of another source. The offer then stands in the other list under a fresh handle. Throws what [patch] throws,
     * and [ApiError.NotFound] when the offer or the chat is gone.
     */
    internal suspend fun setArchived(ref: OtherRef, archived: Boolean, patch: suspend (id: String) -> Unit) {
        val retired = RetiredLeases()
        try {
            withRepositoryLock {
                val claim = synchronized(lock) { claimed[ref.lease] } ?: throw ApiError.NotFound
                val s = claim.shown.copy(archived = archived) // as the next refresh sees it, so the new handle outlives that
                val root = s.root ?: s.id
                // Kept before the request: if its answer is lost, the next refresh drops the record of a chat still listed.
                if (archived) db.archivedOtherDao().upsert(ArchivedOtherEntity(root, s.id, s.source, s.label, s.startedAt, s.lastActive))
                try {
                    patch(s.id)
                } catch (e: ApiError.NotFound) {
                    db.archivedOtherDao().delete(root)
                    synchronized(lock) { withdraw(setOf(ref.lease), retired) }
                    throw e
                }
                if (!archived) db.archivedOtherDao().delete(root)
                val moved = claim.entry.copy(ref = OtherRef(s.id, OtherLease(token), ref.key), archived = archived)
                synchronized(lock) {
                    if (ref.lease in claimed) replace(claimed - ref.lease + (moved.ref.lease to ClaimedEntry(moved, s, claim.ids)), retired)
                }
            }
        } finally {
            settle(retired)
        }
    }

    /** Under the repository lock: no publication; every lease retired into [retired], drained by the caller after that lock. */
    internal fun clear(retired: RetiredLeases) = synchronized(lock) { withdrawAll(retired) }

    internal fun close() {
        guarded { retired ->
            closed = true
            withdrawAll(retired)
        }
        admission.close()
    }

    /**
     * What the drawer shows: the current publication's entries, [] without one. Collecting it attaches a host, so
     * connectivity and own claims reach this authority only while Others are exposed.
     */
    fun shown(online: Flow<Boolean>): Flow<List<OtherEntry>> = channelFlow {
        launch { host(online) }
        publication.collect { send(it?.entries.orEmpty()) }
    }.distinctUntilChanged()

    /**
     * The host loop: run by the drawer while it shows Others ([shown]) and by a shown reader page, in
     * their own coroutines; ends only by cancellation. While attached it answers the port's questions, feeds connectivity
     * and samples own claims on every change of SessionEntity. When the last host leaves, the sample is unknown again.
     */
    internal suspend fun host(connectivity: Flow<Boolean>): Nothing = try {
        synchronized(lock) { hosts++ } // counted from here until every child of this host has ended
        coroutineScope {
            launch(start = CoroutineStart.UNDISPATCHED) { connectivity.collect { onConnectivity(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { db.invalidationTracker.createFlow("SessionEntity").collect { sample() } }
            admission.serve { ref, lease -> decide(ref, lease) }
        }
    } finally {
        synchronized(lock) { if (--hosts == 0) online = null } // after coroutineScope: no child of this host writes after it
    }

    /** A false, replayed or not, retires every lease at once; a true restores nothing (no fresh evidence). */
    private fun onConnectivity(up: Boolean) = guarded { retired ->
        online = up
        if (!up) {
            lossEpoch++
            withdrawAll(retired)
        }
    }

    /**
     * One question: the live lease of [ref], the open graph and an online sample under [lock]; then the current
     * committed own claims checked one id at a time outside it; then the same lease still live. A claim found retires the lease;
     * a read error denies and withdraws every offer until the next successful refresh. A refresh that republished the offer
     * during the read under the same lease (so the same handle, identity and ids) replaced only its entry: the current
     * entry's claims are read again, at most [DECISION_READS] reads in all, and a decision still replaced after the last one
     * is denied without retiring anything.
     */
    private suspend fun decide(ref: OtherRef, lease: OtherLease): Boolean {
        var claim = synchronized(lock) {
            claimed[lease]?.takeIf { !closed && online == true && ref.lease === lease && it.entry.ref === ref }
        } ?: return false
        repeat(DECISION_READS) {
            val read = claim
            val owned = try {
                read.ids.any { id -> db.sessionDao().findByAnyId(id) != null }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                guarded { all -> withdrawAll(all) }
                return false
            }
            val answer = guarded { retired ->
                val current = claimed[lease]
                if (owned) {
                    withdraw(setOf(lease), retired)
                    false
                } else if (closed || online != true || current == null) {
                    false
                } else if (current === read) {
                    true // an own write after its id was checked can cross
                } else {
                    claim = current // republished under this lease: read the current entry's claims
                    null
                }
            }
            if (answer != null) return answer
        }
        return false
    }

    /**
     * One own-claims sample: read again while the publication changed during the read (a stale generation is never
     * applied); retires every offer an own row claims; a failed read withdraws every offer. It never issues or restores one.
     */
    private suspend fun sample() {
        while (true) {
            val started = synchronized(lock) { version }
            val own = try {
                claimsOf(db.sessionDao().all())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                guarded { withdrawAll(it) }
                return
            }
            val applied = guarded { retired ->
                if (version != started) false else {
                    withdraw(claimed.filterValues { c -> c.ids.any(own::contains) }.keys, retired)
                    true
                }
            }
            if (applied) return
        }
    }

    /**
     * Under [lock]: the new publication; every lease not kept is retired into [retired] and kept pending before this returns,
     * and every lease still pending from an earlier call is carried into [retired] too.
     */
    private fun replace(next: Map<OtherLease, ClaimedEntry>, retired: RetiredLeases) {
        retired.carry(pending) // an earlier call's retirements not yet proved settled: this call drains them as well
        for (lease in claimed.keys) if (lease !in next) {
            retired.add(lease)
            pending += lease
        }
        claimed = next
        publication.value = OtherPublication(++version, next.values.map { it.entry })
    }

    /** Under [lock]: these offers withdrawn (an own row claims them), the rest republished. */
    private fun withdraw(leases: Set<OtherLease>, retired: RetiredLeases) {
        if (leases.any { it in claimed }) replace(claimed.filterKeys { it !in leases }, retired)
    }

    /**
     * Under [lock]: no publication, every lease retired into [retired] and kept pending, and every lease still pending from an
     * earlier call carried into [retired] too.
     */
    private fun withdrawAll(retired: RetiredLeases) {
        retired.carry(pending) // an earlier call's retirements not yet proved settled: this call drains them as well
        for (lease in claimed.keys) {
            retired.add(lease)
            pending += lease
        }
        claimed = emptyMap()
        version++
        publication.value = null
    }
}
