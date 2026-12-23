package pl.rycerz.apofis.sync

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.api.SessionDto
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.chat.parseUserContent
import pl.rycerz.apofis.chat.startsTurn
import pl.rycerz.apofis.chat.userKey
import pl.rycerz.apofis.chat.fittingToolCalls
import pl.rycerz.apofis.chat.storedToolCalls
import pl.rycerz.apofis.chat.storedToolResult
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.ImageBindingEntity
import pl.rycerz.apofis.db.LISTING_TABLES
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.ReplyOutcomeEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.db.SessionListing
import pl.rycerz.apofis.db.choice

private const val SESSION_PAGE = 200
private const val NEWEST = 10 // chats of one short list: more than other programs change between two looks
private const val MESSAGE_PAGE = 500
private const val MAX_PAGES = 100
private const val MAX_CHOICE_CHARS = 256

// Process-wide: the app has a single database, so every repository instance must share one lock.
private val lock = Mutex()

// Chats a delete is in progress for: the send queue starts no run for them until the delete ends. In memory only, and
// process-wide like the lock: a delete never outlives the process, and a killed one leaves nothing to clear.
private val deleting: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

/** For the send pipeline, under the repository lock: true while a delete of [sessionKey] is in progress. */
internal fun isBeingDeleted(sessionKey: String): Boolean = sessionKey in deleting

internal data class Holds(val keys: Set<String> = emptySet(), val generation: Long = 0)

// Fresh chats a share step is still deciding (insert, claim, fill, or the compensation of a lost claim): no destination
// lookup of any drawer, of any graph, may open one. In memory and process-wide, like [deleting]; replaced whole,
// under [holdsLock], so a reader sees one consistent value.
@Volatile private var holds = Holds()
private val holdsLock = Any()

/**
 * The drawer's share step, before its insert: holds [key] for this caller alone. False, with nothing changed, when [key]
 * is already held: registration is ownership, not `+=`, so a loser can never release a winner's hold.
 */
internal fun tryHoldProvisional(key: String): Boolean = synchronized(holdsLock) {
    if (key in holds.keys) return false
    holds = Holds(holds.keys + key, holds.generation + 1)
    true
}

/** Ends a hold this caller acquired with [tryHoldProvisional]; its owner calls it on every outcome of the share step. */
internal fun settleProvisional(key: String): Unit = synchronized(holdsLock) {
    if (key in holds.keys) holds = Holds(holds.keys - key, holds.generation + 1)
}

/** True while a share step holds [key]. */
internal fun isProvisional(key: String): Boolean = key in holds.keys

/** The holds now: a lookup takes them before its authoritative read and compares the generation after it. */
internal fun provisionalHolds(): Holds = holds

// Orders everything that decides about blank chats, across every drawer of this cache: choosing or making one, the toggle to a
// temporary one, local deletes and the delete marks. Never held across a request, unlike [lock]: a new chat waits for no server.
private val decision = Mutex()
private val MINTED_KEY = Regex("apofis-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private class Ineligible : Exception()

/** For the send pipeline: runs [block] under the repository lock (taken after SendQueue's own lock, never before). */
internal suspend fun <T> withRepositoryLock(block: suspend () -> T): T = lock.withLock { block() }

/** One read of the drawer's list: [rows] as SessionDao.listing gave them; [stamp] was taken just before the read began. */
data class ListRead(val stamp: Long, val rows: List<SessionListing>)

/**
 * The only data source of the UI. The server transcript is the truth; Room caches it next to the user's unsent
 * messages. Sync calls fetch everything first and write once, so an [ApiError] leaves the cache untouched.
 * Every mutating call holds one lock across its fetch and write, so a slow call never undoes a later one. What needs no
 * server (a new chat, a chat's choice, any change of a never-sent chat) does not take it: one transaction each.
 * [sendQueue] is needed only by [send], [cancelSend] and [retrySend].
 * [active] turns false when the app switches servers: mutating calls then throw IllegalStateException("closed") and
 * sync calls return without touching rows, each checked inside the lock before every request and first write.
 * [afterDelete] runs after each [delete] that removed the chat's rows, outside the lock, and must return at once.
 * [others] receives every list sighting and exact reply as observations and is published after each committed refresh; it
 * never changes what this class requests or writes.
 */
class ChatRepository(
    private val api: HermesApi,
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val sendQueue: SendQueue? = null,
    private val active: () -> Boolean = { true },
    private val afterDelete: () -> Unit = {},
    private val others: OtherIndex? = null,
) {
    private val sessionDao = db.sessionDao()

    // Orders choice changes among themselves and before later sends; one per connection, as the repository is.
    private val choiceChanges = Mutex()

    private val refreshes = MutableStateFlow(0L)

    /** Counts the session list refreshes that completed and were stored; a shown chat checks itself again on each. */
    val refreshed: StateFlow<Long> = refreshes.asStateFlow()

    private val looks = MutableStateFlow(0L)

    /** Counts the short lists that were stored ([refreshNewest]): the server is there, so a fetch that failed can be tried again. */
    val looked: StateFlow<Long> = looks.asStateFlow()

    /** Test-only: runs in the plain [syncMessages] after its fetch has returned, right before its write. */
    internal var beforeSyncWrite: suspend () -> Unit = {}

    fun sessions(archived: Boolean = false): Flow<List<SessionEntity>> = sessionDao.observe(archived)

    /** One chat's row, or null once it is gone. */
    fun session(sessionKey: String): Flow<SessionEntity?> = sessionDao.observeOne(sessionKey).distinctUntilChanged()

    /**
     * The drawer's list: SessionDao.listing read at start, after every change of a table it reads (LISTING_TABLES)
     * and after each value of [again]. One read at a time; changes during a read give one more read after it. Each read
     * carries [stamp], taken just before it began: a larger stamp is a read that began later (the drawer orders reads by it).
     */
    fun listReads(again: Flow<Unit>, stamp: () -> Long): Flow<ListRead> =
        merge(db.invalidationTracker.createFlow(*LISTING_TABLES), again).conflate().map {
            val s = stamp()
            ListRead(s, sessionDao.listing())
        }

    /**
     * Server rows (photos only through their bindings), then pending sends (oldest first) as unsent [UserMessage]s, with
     * reply outcomes attached.
     */
    fun transcript(sessionKey: String): Flow<List<ChatItem>> {
        requireAppKey(sessionKey)
        return flow {
            var lastSource: Pair<List<MessageEntity>, List<ImageBindingEntity>>? = null
            var mapped: Pair<Map<Long, Int>, List<ChatItem>> = emptyMap<Long, Int>() to emptyList()
            var shown: List<UserMessage> = emptyList()
            db.invalidationTracker.createFlow("MessageEntity", "PendingSendEntity", "ReplyOutcomeEntity", "ImageBindingEntity").collect {
                // One read transaction for all four tables: a send moving from pending to the transcript is never in neither,
                // and a row is never read without the binding written with it.
                var bindings: List<ImageBindingEntity> = emptyList()
                val (rows, outcomes, pending) = db.withTransaction {
                    bindings = db.imageBindingDao().forSession(sessionKey)
                    Triple(db.messageDao().rows(sessionKey), db.replyOutcomeDao().rows(sessionKey), db.pendingSendDao().rows(sessionKey))
                }
                // Mapped once per change of the message rows or bindings, then reused when only pending sends or outcomes change.
                if (rows to bindings != lastSource) {
                    lastSource = rows to bindings
                    val bound = bindings.associate { it.messageId to it.digests.digestList() }
                    val cuts = rows.map { it.droppedToolCalls to it.shortened }
                    mapped = rows.withIndex().associate { (i, row) -> row.id to i } to buildTranscript(rows.map { it.toDto() }, bound, cuts)
                    shown = mapped.second.filterIsInstance<UserMessage>()
                }
                // A started send the stored rows already show (synced while its run goes on) is not shown twice;
                // the row showing it carries its run id instead, so the screen knows where that run's turn starts.
                val used = HashSet<String>()
                val started = HashMap<String, String>() // bubble key to run id
                val unsent = pending.filter { p ->
                    val bubble = matchIn(p, shown, used)
                    if (bubble != null && p.state == PendingState.SENDING && p.runId != null) started[bubble.key] = p.runId
                    bubble == null
                }
                var items = withOutcomes(mapped.first, mapped.second, outcomes)
                if (started.isNotEmpty()) items = items.map { if (it is UserMessage && it.key in started) it.copy(runId = started[it.key]) else it }
                emit(items + unsent.map { it.toItem() })
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default) // mapped off the collector's (main) thread
    }

    /**
     * [onCached] gets every cached chat's key once the list is stored, still under the lock and in the same Room transaction
     * as the read of those keys: [deleteNeverSent] replaces a chat without the lock, so the composer must prune exactly the
     * keys that were read, never a snapshot older than a replacement. [others] gets every list sighting before the first-wins
     * map and every exact reply as a veto; it is published after the transaction while the connection is open, and any other
     * end of the refresh clears it. Every lease the refresh retired or found still pending is drained after the lock is
     * released.
     */
    suspend fun refreshSessions(onCached: (Set<String>) -> Unit = {}) {
        val retired = RetiredLeases() // what this refresh retires or carries under the lock, drained once the lock is released
        try {
            lock.withLock {
                val sightings = others?.let { Sightings() }
                val ticket = others?.begin() ?: 0L // a known loss of connectivity after this point lets this refresh publish nothing
                var published = false
                try {
                    val listed = LinkedHashMap<String, SessionDto>() // the first answer for each id seen in this refresh
                    var offset = 0
                    var evict = true
                    for (pages in 1..MAX_PAGES + 1) {
                        if (pages > MAX_PAGES) throw ApiError.Protocol
                        if (!active()) return@withLock
                        val page = api.listSessions(SESSION_PAGE, offset)
                        if (page.hasMore && page.data.isEmpty()) throw ApiError.Protocol // the rest of the list would be lost
                        sightings?.observe(page.data) // before getOrPut keeps only the first; the repeated last window too
                        val seen = listed.size
                        page.data.forEach { listed.getOrPut(it.id) { it } }
                        // A full page of ids already seen (200 or more pins fill every page): stop, and keep every unlisted chat.
                        if (page.data.size >= SESSION_PAGE && listed.size == seen) {
                            evict = false
                            break
                        }
                        // Hermes pages a recency window of SESSION_PAGE rows and appends the pinned chats outside it to every page,
                        // and its has_more ignores pins inside the window. So step by the window, and stop only at a page that
                        // cannot have been a full window (fewer rows, pins included): a list stopped early would evict real chats.
                        if (!page.hasMore && page.data.size < SESSION_PAGE) break
                        offset += SESSION_PAGE
                    }
                    val cached = sessionDao.all()
                    val index = CachedRows(cached)
                    val since = if (refreshes.value > 0 || cached.any { it.toldAt != null }) newestActivity(cached) else null

                    val visible = mutableListOf<SessionEntity>()
                    val hidden = mutableListOf<SessionEntity>()
                    fun take(dto: SessionDto, row: SessionEntity?) {
                        if (isAppSession(dto)) {
                            visible += dto.toEntity(row, since)
                        } else if (row != null && dto.hidden && isAppSession(dto.copy(hidden = false))) {
                            hidden += dto.toEntity(row, since).copy(hidden = true)
                        }
                    }
                    listed.values.forEach { take(it, index.of(it)) }
                    val listedKeys = (visible + hidden).mapTo(HashSet()) { it.key }
                    val unlisted = cached.filter { it.existsOnServer && it.key !in listedKeys }
                    // The list never returns archived chats, so each one known locally is read by id. A chat the DAO keeps
                    // for unsent work is read too, since the list also omits hidden chats.
                    // No cap: only chats with a pending send or an active run are retained, and those are few by nature.
                    val retained = sessionDao.retainedKeys().toHashSet()
                    for (row in unlisted.filter { it.archived || it.key in retained }) {
                        if (!active()) return@withLock
                        val dto = try {
                            api.getSession(row.currentId)
                        } catch (_: ApiError.NotFound) {
                            hidden += row.copy(hidden = true) // gone from the server: written only if the DAO keeps it
                            continue
                        }
                        sightings?.veto(dto) // an exact reply only vetoes; it never mints an entry or gives a label
                        take(dto.copy(preview = dto.preview ?: row.preview), row) // an exact reply has none, and it can name the chat
                    }
                    db.withTransaction {
                        if (!active()) return@withTransaction
                        val now = sessionDao.all().associateBy { it.key } // [changeChoice] and News take no lock: newer than [cached]
                        fun SessionEntity.kept() = now[key]?.let { with(it.choice()).copy(toldAt = it.toldAt ?: toldAt) } ?: this
                        val rows = visible.distinctBy { it.key }.map { it.kept() }
                        if (evict) sessionDao.replaceServerSessions(rows) else sessionDao.upsertAll(rows)
                        // A hidden chat survives only while the DAO keeps it for unsent work; its transcript goes at once.
                        for (row in hidden) {
                            if (sessionDao.get(row.key) == null) continue
                            sessionDao.upsert(row.kept())
                            sessionDao.deleteMessages(row.key)
                            sessionDao.deleteReplyOutcomes(row.key)
                        }
                    }
                    if (active()) {
                        // One transaction: [deleteNeverSent] inserts a replacement without the lock, and a key set read apart from
                        // the pruning could drop the revision of a replacement the chat screen has drawn already (its first edit
                        // would be dropped as stale). [onCached] only prunes in memory, so nothing waits while the write lock is
                        // held.
                        var after: List<SessionEntity>? = null
                        db.withTransaction {
                            if (active()) {
                                val rows = sessionDao.all() // the one read, inside the transaction the base has here
                                onCached(rows.mapTo(HashSet()) { it.key })
                                after = rows
                            }
                        }
                        refreshes.update { it + 1 }
                        // after the commit, still under the lock, while open; own claims before and after it (an evicted row too)
                        val sample = after
                        if (sample != null && others != null && sightings != null) {
                            sightings.claimOwn(cached, sample)
                            others.recall(listed.values, sightings)
                            published = others.publish(sightings, ticket, active, retired)
                        }
                    }
                } finally {
                    if (!published) others?.clear(retired) // failed, cancelled, closed, overflowed or unpublished: no Other to open
                }
            }
        } finally {
            others?.settle(retired) // outside the repository lock: returns once no reader handoff of these leases is running
        }
    }

    /**
     * The [NEWEST] API chats alone, cheap enough to ask for every few seconds: what changed in them is stored as
     * [refreshSessions] stores it, and nothing is evicted. A chat this phone has a run in is left to that run's end. False, with
     * nothing stored, when only the whole list can tell: none is stored yet, or all of these moved, so an older one may have
     * moved too.
     */
    suspend fun refreshNewest(): Boolean = lock.withLock {
        if (!active()) return true
        if (refreshes.value == 0L && !sessionDao.listed()) return false
        val page = api.newestSessions(NEWEST).data
        val stored = db.withTransaction {
            if (!active()) return@withTransaction true
            val cached = sessionDao.all()
            val index = CachedRows(cached)
            // By activity, then the pinned chats past the limit: behind a chat that did not move, none did.
            val window = page.take(NEWEST)
            if (window.size == NEWEST && window.none { dto -> index.of(dto)?.run { lastActiveAt == dto.lastActive } == true }) return@withTransaction false
            val busy = sessionDao.busyKeys().toHashSet()
            val since = newestActivity(cached)
            for (dto in page.filter(::isAppSession)) {
                val row = index.of(dto)
                if (row != null && row.key in busy) continue
                val next = dto.toEntity(row, since)
                if (next != row) sessionDao.upsert(next)
            }
            true
        }
        if (stored) looks.update { it + 1 }
        stored
    }

    private var newest = 0.0 // under the lock

    /** The newest activity a list had so far, chats gone since included: an older one that turns up now came back, it is not new. */
    private fun newestActivity(rows: List<SessionEntity>): Double =
        maxOf(newest, rows.maxOfOrNull { it.lastActiveAt ?: 0.0 } ?: 0.0).also { newest = it }

    /** True when server rows of this chat are cached on the phone. */
    suspend fun hasCachedMessages(sessionKey: String): Boolean = db.messageDao().hasRows(sessionKey)

    /**
     * True when the transcript was fetched: a request was made and the server accepted it. [onResponse] runs as each
     * page request returns successfully, before any mapping or database work.
     */
    suspend fun syncMessages(sessionKey: String, onResponse: () -> Unit = {}): Boolean {
        requireAppKey(sessionKey)
        return lock.withLock {
            val (tip, rows) = fetchRows(sessionKey, onResponse) ?: return@withLock false
            beforeSyncWrite()
            db.withTransaction { replaceRows(sessionKey, tip, rows) }
            true
        }
    }

    /**
     * Like [syncMessages], and runs [afterReplace] with the fetched rows inside the transaction that writes them, so
     * no observer sees a state between the two. Only the fetch is cancellable: from the write on, through
     * [afterCommit] (run after the lock is released, only when the transaction committed with the block run), the
     * call completes even if the caller is cancelled. [onResponse] runs as each page request returns successfully,
     * before any mapping or database work. True when the transcript was fetched.
     */
    suspend fun syncMessages(
        sessionKey: String,
        onResponse: () -> Unit = {},
        afterCommit: suspend () -> Unit = {},
        afterReplace: suspend (List<MessageDto>) -> Unit,
    ): Boolean {
        requireAppKey(sessionKey)
        lock.lock()
        val fetched = try {
            fetchRows(sessionKey, onResponse)
        } catch (e: Throwable) {
            lock.unlock()
            throw e
        }
        if (fetched == null) {
            lock.unlock()
            return false
        }
        val (tip, rows) = fetched
        withContext(NonCancellable) {
            val written = try {
                db.withTransaction {
                    // The fetched rows, uncut: a row stored cut to the bound never decides delivery.
                    replaceRows(sessionKey, tip, rows).also { if (it) afterReplace(rows) }
                }
            } finally {
                lock.unlock()
            }
            if (written) afterCommit()
        }
        return true
    }

    /** Under the lock: the server transcript, or null when the chat has no server copy (no request made). */
    private suspend fun fetchRows(sessionKey: String, onResponse: () -> Unit): Pair<String, List<MessageDto>>? {
        val session = sessionDao.get(sessionKey) ?: return null
        if (!session.existsOnServer || session.hidden || !active()) return null
        return fetchMessages(session.currentId, onResponse)
    }

    /**
     * In a transaction: false when the chat went away or got hidden since the fetch. Binds first, on the fetched rows,
     * so each row is stored (cut to the bound if it must be) knowing the binding written in this same sync.
     */
    private suspend fun replaceRows(sessionKey: String, tip: String, messages: List<MessageDto>): Boolean {
        if (!active()) return false
        val current = sessionDao.get(sessionKey) ?: return false
        if (current.hidden) return false
        bindImages(sessionKey, messages)
        val bound = db.imageBindingDao().forSession(sessionKey).associate { it.messageId to it.digests.digestList() }
        db.messageDao().replaceSession(sessionKey, messages.mapIndexed { i, m -> m.toEntity(sessionKey, i, bound[m.id]) })
        sessionDao.upsert(current.movedTo(tip).copy(stale = false))
        return true
    }

    /**
     * In the sync transaction, on the fetched rows, before a run end settles anything. First drops every
     * binding no fetched row with its id still supports (a turn's user row whose own hints are exactly the bound digests'
     * first 32 hex); a repeated id keeps it while any of its rows does, whatever their order. Then binds each image send
     * the rows confirm to its row, only when that match is unambiguous. A binding is never rebuilt from anything else.
     */
    private suspend fun bindImages(sessionKey: String, rows: List<MessageDto>) {
        val dao = db.imageBindingDao()
        val kept = dao.forSession(sessionKey)
        if (kept.isNotEmpty()) {
            val byId = rows.groupBy { it.id }
            for (b in kept) {
                val hints = b.digests.digestList().map { it.take(32) }
                val holds = byId[b.messageId].orEmpty().any {
                    it.startsTurn() && parseUserContent(it.content).images == hints
                }
                if (!holds) dao.delete(sessionKey, b.messageId)
            }
        }
        val sending = db.pendingSendDao().rows(sessionKey).filter { it.state == PendingState.SENDING }
        if (sending.none { it.images.isNotEmpty() }) return
        val shown = buildTranscript(rows).filterIsInstance<UserMessage>()
        val ids = rows.associateBy({ userKey(it.id) }, { it.id }) // a repeated id gives one key, so either row's key finds it
        val bound = dao.forSession(sessionKey).associate { it.messageId to it.digests }
        val used = HashSet<String>()
        for (p in sending) { // in the transcript's order, so the row bound is the row that hides the bubble
            val m = matchIn(p, shown, used) ?: continue
            if (p.images.isEmpty()) continue
            val id = ids.getValue(m.key)
            // The matched row's own hints are the evidence: on display a row with the same id but other hints shows none.
            val unambiguous = parseUserContent(m.raw).images == p.images.digestList().map { it.take(32) } &&
                shown.none { it !== m && delivers(p, it) } &&
                sending.none { it !== p && delivers(it, m) } &&
                (bound[id] ?: p.images) == p.images // after the check, only a binding whose digests share these prefixes
            if (unambiguous) dao.upsert(ImageBindingEntity(sessionKey, id, p.images))
        }
    }

    suspend fun createLocalSession(): String = createLocalSession(newSessionId())

    /** On this phone alone, like [reuseOrCreate], so it waits for no request; closed before its commit, it leaves nothing. */
    internal suspend fun createLocalSession(id: String): String = decision.withLock {
        db.withTransaction {
            ensureOpen()
            require(MINTED_KEY.matches(id)) { "not a minted chat key" }
            sessionDao.insertNew(freshSession(id))
            ensureOpen()
            id
        }
    }

    /**
     * The blank chat a drawer opens: the newest one that nothing holds and [skip] lets through, else a new one. On this phone
     * alone: it takes [decision] and never the repository lock, which a slow or silent server can hold for minutes. Every
     * other writer of these rows reads them inside its own transaction, and a refresh writes server rows only.
     */
    suspend fun reuseOrCreate(skip: (String) -> Boolean): String = decision.withLock {
        ensureOpen()
        val held = provisionalHolds().keys // before the read: a key held when it began is never taken from it
        sessionDao.pristineKeys().filter { k -> k !in held && !isProvisional(k) && !isBeingDeleted(k) && !skip(k) }
            .firstOrNull { reuse(it, skip) }
            ?: db.withTransaction {
                ensureOpen()
                mintBlank(skip).also { ensureOpen() }
            }
    }

    private suspend fun reuse(k: String, skip: (String) -> Boolean): Boolean = try {
        db.withTransaction {
            ensureOpen()
            if (isProvisional(k) || isBeingDeleted(k) || skip(k)) return@withTransaction false
            if (sessionDao.restamp(k, now() / 1000.0) != 1) return@withTransaction false
            ensureOpen()
            if (isProvisional(k) || isBeingDeleted(k) || skip(k)) throw Ineligible()
            true
        }
    } catch (_: Ineligible) {
        false
    }

    private suspend fun mintBlank(skip: (String) -> Boolean): String {
        val key = newSessionId()
        check(!isProvisional(key) && !isBeingDeleted(key) && !skip(key))
        sessionDao.insertNew(freshSession(key))
        return key
    }

    /** The row of a new ordinary chat: nothing sent, nothing chosen, not on the server. */
    private fun freshSession(id: String) = SessionEntity(
        key = id, currentId = id, lineageIds = "", title = null, pinned = false, archived = false,
        startedAt = now() / 1000.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
    )

    /**
     * Replaces the never-created, empty local chat [key] by the same row under [newKey] (its model choice, title, pin and
     * start kept), in one transaction, so it waits for no request; a pending send is stored in a transaction too. False,
     * with nothing changed, when [key] may exist on the server or holds messages, pending sends or a delete in progress.
     */
    suspend fun replaceEmptyLocal(key: String, newKey: String): Boolean {
        requireAppKey(key)
        return decision.withLock {
            db.withTransaction {
                ensureOpen()
                val row = sessionDao.get(key)
                if (row == null || row.existsOnServer || row.createStarted || isBeingDeleted(key) || db.messageDao().hasRows(key) ||
                    db.pendingSendDao().rows(key).isNotEmpty()
                ) {
                    return@withTransaction false
                }
                sessionDao.delete(key)
                sessionDao.upsert(row.copy(key = newKey, currentId = newKey))
                ensureOpen()
                true
            }
        }
    }

    suspend fun rename(sessionKey: String, title: String) =
        update(sessionKey, { api.patchSession(it, title = title) }) { it.copy(title = title) }

    suspend fun setPinned(sessionKey: String, pinned: Boolean) =
        update(sessionKey, { api.patchSession(it, pinned = pinned) }) { it.copy(pinned = pinned) }

    suspend fun setArchived(sessionKey: String, archived: Boolean) =
        update(sessionKey, { api.patchSession(it, archived = archived) }) { it.copy(archived = archived) }

    /**
     * Marks [sessionKey] as being deleted: from now until [endDelete] the send queue starts no run for it (queued sends
     * stay queued). Both mark transitions take the repository lock before the decision mutex, ordering them with
     * run starts and local blank selection.
     */
    suspend fun beginDelete(sessionKey: String) = lock.withLock {
        decision.withLock {
            ensureOpen()
            deleting += sessionKey
        }
    }

    /** Ends [beginDelete]; after a failed delete the chat can send again (drain the queue to send what waited). */
    suspend fun endDelete(sessionKey: String) = lock.withLock {
        decision.withLock { deleting -= sessionKey }
    }

    /**
     * Deletes a never-sent chat under the decision mutex in one short Room transaction. The repository lock can
     * remain held by an unrelated request throughout. [sessionKey] goes with everything of it (`SessionDao.delete`)
     * when its row, read in that transaction, is still a never-created chat holding nothing: neither
     * [SessionEntity.existsOnServer] nor [SessionEntity.createStarted], no message, pending send or run. With
     * [replacement], a fresh ordinary chat (the row [createLocalSession] makes) is inserted in the same transaction, so
     * the chat shown in its place is never missing. [replacement] must be another key. Its own is refused before
     * anything changes (IllegalArgumentException). A key that is taken already is refused by the insert itself, which
     * aborts (`SessionDao.insertNew`, a SQLiteConstraintException): the transaction rolls back, so the deletion of this
     * chat is undone with it and both chats are as they were. That failure is never a `false`: false says that this
     * chat is none such, and the caller would then delete it the server-first way. True when the chat was deleted;
     * false, with nothing changed, when its row is gone or is not such a chat: the caller then takes the server-first
     * [delete].
     *
     * The decision mutex orders it with the choice of a blank chat. The Room transaction orders deletion against the
     * other writers of the row and of its pending sends, each of which reads inside a transaction or writes one row
     * (SQLite runs one writer at a time). A send being stored ([SendQueue.store]) is committed before and is a pending row seen here, or
     * its transaction finds the chat gone and stores nothing. A chat being created on the server has
     * [SessionEntity.createStarted] written first, under the lock and before its request, so it is never taken for one
     * that was never sent, after a restart as before. [update], [changeChoice] and [replaceEmptyLocal] read the row
     * inside a transaction, so no stale copy of it is written back over the deletion; a refresh writes server rows only.
     * [afterDelete] runs once the chat's rows are gone, also when the caller is cancelled.
     */
    suspend fun deleteNeverSent(sessionKey: String, replacement: String? = null): Boolean {
        return deleteNeverSent(sessionKey, replacement, skip = null) != null
    }

    internal suspend fun deleteNeverSentAndLand(key: String, skip: (String) -> Boolean): String? =
        deleteNeverSent(key, replacement = null, skip = skip)

    /** Returns the committed landing, or the victim for delete-only. Null is an admission refusal. */
    private suspend fun deleteNeverSent(sessionKey: String, replacement: String?, skip: ((String) -> Boolean)?): String? {
        requireAppKey(sessionKey)
        require(replacement != sessionKey) { "the replacement is the deleted chat" }
        var committed: String? = null
        try {
            decision.withLock {
                withContext(NonCancellable) {
                    committed = db.withTransaction {
                        ensureOpen()
                        val row = sessionDao.get(sessionKey) ?: return@withTransaction null
                        if (row.existsOnServer || row.createStarted || db.messageDao().hasRows(sessionKey) ||
                            db.pendingSendDao().rows(sessionKey).isNotEmpty() || db.activeRunDao().allForSession(sessionKey).isNotEmpty()
                        ) return@withTransaction null
                        sessionDao.delete(sessionKey)
                        val destination = when {
                            replacement != null -> replacement.also { sessionDao.insertNew(freshSession(it)) }
                            skip != null -> localLanding(sessionKey, skip)
                            else -> sessionKey
                        }
                        ensureOpen()
                        destination
                    }
                }
            }
        } finally {
            // Room's transaction coroutine can end after this block: withContext then throws to a cancelled caller, after the commit.
            if (committed != null) afterDelete()
        }
        return committed
    }

    /** Inside the victim's writer transaction. Later memory protection must leave a rejected row exactly as it was. */
    private suspend fun localLanding(victim: String, skip: (String) -> Boolean): String {
        val held = provisionalHolds().keys
        for (k in sessionDao.pristineKeys()) {
            ensureOpen()
            if (k == victim || k in held || isProvisional(k) || isBeingDeleted(k) || skip(k)) continue
            val prior = checkNotNull(sessionDao.get(k)).startedAt
            if (sessionDao.restamp(k, now() / 1000.0) != 1) continue
            ensureOpen()
            if (!isProvisional(k) && !isBeingDeleted(k) && !skip(k)) return k
            check(sessionDao.restamp(k, prior) == 1) { "could not restore the rejected blank" }
        }
        return mintBlank { it == victim || skip(it) }
    }

    /**
     * Server first: one DELETE per recorded server id ([deleteTargets]); local rows, unsent messages included, go only
     * once every one confirmed. The first failure ends the Delete with nothing local touched.
     */
    suspend fun delete(sessionKey: String) {
        requireAppKey(sessionKey)
        lock.withLock {
            ensureOpen()
            val session = sessionDao.get(sessionKey) ?: return
            if (session.existsOnServer || session.createStarted) for (id in deleteTargets(session)) { ensureOpen(); api.deleteSession(id) }
            ensureOpen()
            sessionDao.delete(sessionKey)
        }
        afterDelete()
    }

    /**
     * Steers the session's running run, else queues [text] and tries to start it at once; with [images] (digests) it is
     * always queued. The message is stored before any request; [onStored] runs once it is (before any request), with the
     * stored row's idempotency key. A hidden
     * chat fails locally; an unknown one throws IllegalArgumentException; see [SendQueue.submit] for the other refusals.
     * Every choice change started before this call ([changeChoice]), in any chat of this connection, finishes before the
     * message is handed to the queue. The queue freezes the choice stored at the moment it stores the message, which can
     * include a change made after the call. [steerRun] and [steerOnly]: see [SendQueue.submit].
     */
    suspend fun send(
        sessionKey: String,
        text: String,
        images: List<String> = emptyList(),
        steerRun: String? = null,
        steerOnly: Boolean = false,
        onStored: (key: String) -> Unit = {}, // last: callers pass it as a trailing lambda
    ) {
        requireAppKey(sessionKey)
        choiceChanges.withLock {}
        queue().submit(sessionKey, text, onStored, images, steerRun, steerOnly)
    }

    /** /queue: like [send], but always queued, never a steer; it starts after the running reply, or at once. */
    suspend fun queue(sessionKey: String, text: String, images: List<String> = emptyList(), onStored: (key: String) -> Unit = {}) {
        requireAppKey(sessionKey)
        choiceChanges.withLock {}
        queue().submit(sessionKey, text, onStored, images, steer = false)
    }

    /**
     * Stores the chat's model choice on this phone only; see [changeChoice], whose order it shares. A name over
     * [MAX_CHOICE_CHARS] is refused (IllegalArgumentException) before any lock, whether or not the chat exists.
     */
    suspend fun setChoice(sessionKey: String, choice: ChatModel) {
        requireAppKey(sessionKey)
        requireShortNames(choice)
        changeChoice(sessionKey) { choice }
    }

    /**
     * Applies [change] to the chat's stored model choice on this phone only (no server call); sends stored from now on
     * carry it, and a [send] started after this call waits for it. The read and the write are one Room transaction, so two
     * changes never undo each other, whoever makes them, and a chat deleted meanwhile is not written back. It waits for no
     * request: what writes a chat's row after one ([refreshSessions], the send that creates the chat) keeps the choice of then.
     * A name over [MAX_CHOICE_CHARS] is refused (IllegalArgumentException): the size margins of a send assume it. A
     * missing chat is left alone.
     */
    suspend fun changeChoice(sessionKey: String, change: (ChatModel) -> ChatModel) {
        requireAppKey(sessionKey)
        choiceChanges.withLock {
            db.withTransaction {
                ensureOpen()
                val session = sessionDao.get(sessionKey) ?: return@withTransaction
                val choice = change(session.choice())
                requireShortNames(choice)
                sessionDao.upsert(session.with(choice))
                ensureOpen()
            }
        }
    }

    /** See [SendQueue.cancel]. */
    suspend fun cancelSend(idempotencyKey: String, mayHaveSentShown: Boolean = true): CancelResult =
        queue().cancel(idempotencyKey, mayHaveSentShown)

    /** See [SendQueue.retry]; a send queued again is started at once when possible. */
    suspend fun retrySend(idempotencyKey: String, confirmedDuplicateRisk: Boolean = false): RetryResult =
        queue().retry(idempotencyKey, confirmedDuplicateRisk).also { if (it == RetryResult.STARTED) queue().drain() }

    private fun queue() = checkNotNull(sendQueue) { "no send queue" }

    suspend fun resolveKey(serverSessionId: String): String? =
        if (isReservedId(serverSessionId)) null else sessionDao.findByAnyId(serverSessionId)?.key

    /**
     * All pages of the transcript and the tip id that answered. If the tip changes between pages the read
     * starts over once; a second change, a reserved tip or endless paging is [ApiError.Protocol].
     * Null when the repository was closed before a request.
     */
    private suspend fun fetchMessages(id: String, onResponse: () -> Unit): Pair<String, List<MessageDto>>? {
        repeat(2) {
            if (!active()) return null
            val first = api.messages(id, MESSAGE_PAGE, 0).also { onResponse() }
            val tip = first.sessionId
            if (isReservedId(tip)) throw ApiError.Protocol
            val all = first.messages.toMutableList()
            var last = first.messages
            var pages = 1
            while (last.size >= MESSAGE_PAGE) {
                if (++pages > MAX_PAGES) throw ApiError.Protocol
                if (!active()) return null
                val page = api.messages(tip, MESSAGE_PAGE, all.size).also { onResponse() }
                if (isReservedId(page.sessionId)) throw ApiError.Protocol
                if (page.sessionId != tip) break
                all += page.messages
                last = page.messages
            }
            if (last.size < MESSAGE_PAGE) return tip to all
        }
        throw ApiError.Protocol
    }

    /**
     * Patches the server (only for server-backed chats), then applies [change] to the freshly read local row, reading
     * it and writing it in one Room transaction: a chat deleted meanwhile (the local [deleteNeverSent] takes no lock)
     * is not written back. A chat the server does not know, with no message on its way there, waits for no request.
     */
    private suspend fun update(sessionKey: String, patch: suspend (String) -> Unit, change: (SessionEntity) -> SessionEntity) {
        requireAppKey(sessionKey)
        val done = db.withTransaction {
            ensureOpen()
            val session = sessionDao.get(sessionKey) ?: return@withTransaction true
            // A pending message can be creating the chat right now, with the title and flags read before.
            if (session.existsOnServer || session.createStarted || db.pendingSendDao().rows(sessionKey).isNotEmpty()) return@withTransaction false
            sessionDao.upsert(change(session))
            ensureOpen()
            true
        }
        if (done) return
        lock.withLock {
            ensureOpen()
            val session = sessionDao.get(sessionKey) ?: return
            if (session.existsOnServer) patch(session.currentId)
            ensureOpen()
            db.withTransaction { sessionDao.upsert(change(sessionDao.get(sessionKey) ?: return@withTransaction)) }
        }
    }

    private fun ensureOpen() = check(active()) { "closed" }

    private fun requireShortNames(choice: ChatModel) =
        require(listOfNotNull(choice.model, choice.provider, choice.reasoning).all { it.length <= MAX_CHOICE_CHARS }) { "choice too long" }
}

private const val DELIVERY_WINDOW_S = 60.0

/**
 * True when [shown] (the user bubbles of the stored transcript) contains the started send [p]. Used both to hide a
 * delivered pending bubble and by the run follower to confirm sends at run end. Server rows carry no run id or
 * idempotency key, so this is evidence, not identity: for a run send the bubble's stored content ([UserMessage.raw],
 * never the shown text) equals its trimmed text, or for a send with images ends with a complete block of as many
 * images with equal trimmed text before it and every known hint a prefix of the digest at its place (contained in a
 * merged steer bubble for a steer), on a row from at most a minute before the send was created. Two equal messages
 * sent within a minute can therefore confirm each other; this match never grants a photo. A [UserMessage.shortened]
 * bubble (only [ChatRepository.transcript] shows stored cuts) matches when its stored content is a prefix of the
 * trimmed text, with no image check; a blank one matches nothing. [used] keeps one bubble from confirming two run
 * sends. Rows in any other state are never confirmed.
 */
internal fun deliveredIn(p: PendingSendEntity, shown: List<UserMessage>, used: MutableSet<String>): Boolean = matchIn(p, shown, used) != null

/** [deliveredIn], giving the bubble that shows [p]. */
internal fun matchIn(p: PendingSendEntity, shown: List<UserMessage>, used: MutableSet<String>): UserMessage? {
    val since = p.createdAt / 1000.0 - DELIVERY_WINDOW_S
    return when (p.state) {
        PendingState.SENDING -> shown.firstOrNull { it.key !in used && delivers(p, it) }?.also { used += it.key }
        PendingState.STEERED -> shown.firstOrNull { it.steered && it.timestamp >= since && it.text.contains(p.text.trim()) }
        else -> null
    }
}

/** The run send match of [matchIn] for one bubble, whether or not another send already took it. */
private fun delivers(p: PendingSendEntity, m: UserMessage): Boolean {
    if (m.steered || m.timestamp < p.createdAt / 1000.0 - DELIVERY_WINDOW_S) return false
    if (m.shortened) return m.raw.isNotBlank() && p.text.trim().startsWith(m.raw.trim())
    val digests = p.images.digestList()
    if (digests.isEmpty()) return m.raw.trim() == p.text.trim()
    if (m.images.size != digests.size) return false // also keeps out steer rows, whose image block is never parsed
    val content = parseUserContent(m.raw)
    return content.images.size == digests.size && content.text.trim() == p.text.trim() &&
        content.images.withIndex().all { (i, prefix) -> prefix == null || digests[i].startsWith(prefix) }
}

private fun String.digestList(): List<String> = split(',').filter { it.isNotEmpty() }

private fun requireAppKey(sessionKey: String) = require(!isReservedId(sessionKey)) { "reserved session id" }

private fun SessionEntity.with(choice: ChatModel): SessionEntity =
    copy(model = choice.model, provider = choice.provider, reasoning = choice.reasoning, fast = choice.fast)

private fun SessionEntity.lineage(): List<String> = lineageIds.split(',').filter { it.isNotEmpty() }

/** Every server id of [row] to delete: the current one, the lineage newest first, the key (the lineage root) once and last. */
internal fun deleteTargets(row: SessionEntity): List<String> =
    (listOf(row.currentId) + row.lineage().asReversed()).filter { it != row.key }.distinct() + row.key

/**
 * This row under server id [id], the previous current id kept in the lineage so old ids still resolve. An id with a
 * comma is left out: the stored list is comma separated, and a split fragment could name (and delete) another chat.
 */
private fun SessionEntity.movedTo(id: String, extra: List<String> = emptyList()): SessionEntity =
    copy(currentId = id, lineageIds = (lineage() + currentId + extra).distinct().filter { it != id && ',' !in it }.joinToString(","))

/** Cached rows by every server id they are known under. */
private class CachedRows(rows: List<SessionEntity>) {
    private val index = HashMap<String, SessionEntity>().apply {
        rows.forEach { row -> (row.lineage() + row.currentId + row.key).forEach { put(it, row) } }
    }

    fun of(dto: SessionDto): SessionEntity? = (listOf(sessionKeyOf(dto), dto.id) + dto.lineageIds).firstNotNullOfOrNull { index[it] }
}

/** [since]: the newest activity before this list, from which on a chat without a row is told; null: the first list, none of it is new. */
private fun SessionDto.toEntity(cached: SessionEntity?, since: Double?): SessionEntity {
    val base = cached?.movedTo(id, lineageIds) ?: SessionEntity(
        key = sessionKeyOf(this), currentId = id, lineageIds = lineageIds.filter { it != id && ',' !in it }.joinToString(","),
        title = null, pinned = false, archived = false, startedAt = startedAt, lastActiveAt = null, messageCount = 0,
        preview = null, stale = true, existsOnServer = true,
    )
    val changed = cached != null && (cached.currentId != id || cached.messageCount != messageCount || cached.lastActiveAt != lastActive)
    return base.copy(
        title = label().ifEmpty { null }, // the server titles a chat only after its first reply
        pinned = pinned, archived = archived, startedAt = startedAt, lastActiveAt = lastActive,
        messageCount = messageCount, preview = preview, stale = base.stale || changed, existsOnServer = true, hidden = false,
        toldAt = cached?.toldAt ?: since.takeIf { cached == null } ?: lastActive, // null for an exact read, which tells no activity
    )
}

private const val STORED_ROW_CHARS = 400_000 // content + reasoning + calls of one stored row, in UTF-16 characters

/**
 * The row as stored: per-field cuts first, then the bound on content, reasoning and calls together. Over it, content
 * is kept first, then reasoning, then whole calls while they fit. A turn's user row whose own hints are exactly its
 * [bound] digests' first 32 hex stores its parsed text (the photos show through the binding); any other row is cut
 * from its tail. The cut is recorded in [MessageEntity.shortened] and [MessageEntity.droppedToolCalls].
 */
private fun MessageDto.toEntity(sessionKey: String, position: Int, bound: List<String>?): MessageEntity {
    val content = if (role == "tool") storedToolResult(content) else content
    val calls = storedToolCalls(toolCallsJson)
    val row = MessageEntity(
        sessionKey = sessionKey, position = position, id = id, role = role, displayKind = displayKind,
        content = content, reasoning = reasoning, toolCallsJson = calls, toolCallId = toolCallId, toolName = toolName,
        timestamp = timestamp, finishReason = finishReason,
    )
    if (content.length.toLong() + (reasoning?.length ?: 0) + (calls?.length ?: 0) <= STORED_ROW_CHARS) return row
    val parsed = if (startsTurn() && bound != null) parseUserContent(content) else null
    val text = if (parsed != null && parsed.images == bound?.map { it.take(32) }) parsed.text else content
    val keptContent = text.cutTo(STORED_ROW_CHARS)
    val keptReasoning = reasoning?.cutTo(STORED_ROW_CHARS - keptContent.length)
    val (keptCalls, dropped) = fittingToolCalls(calls, STORED_ROW_CHARS - keptContent.length - (keptReasoning?.length ?: 0))
    return row.copy(
        content = keptContent, reasoning = keptReasoning, toolCallsJson = keptCalls, droppedToolCalls = dropped,
        shortened = keptContent.length < content.length || keptReasoning != reasoning,
    )
}

/** At most [n] characters, never ending on a high surrogate, so the stored text stays valid UTF-16. */
private fun String.cutTo(n: Int): String =
    if (length <= n) this else substring(0, if (n > 0 && this[n - 1].isHighSurrogate()) n - 1 else n)

private fun MessageEntity.toDto() = MessageDto(
    id = id, role = role, displayKind = displayKind, content = content, reasoning = reasoning,
    toolCallsJson = toolCallsJson, toolCallId = toolCallId, toolName = toolName, timestamp = timestamp,
    finishReason = finishReason,
)

private fun PendingSendEntity.toItem() = UserMessage(
    key = "p$idempotencyKey", text = text, steered = state == PendingState.STEERING || state == PendingState.STEERED,
    timestamp = createdAt / 1000.0,
    state = when (state) {
        PendingState.STEERING -> SendState.SENDING // the steer request is still in flight
        PendingState.SENDING, PendingState.STEERED -> SendState.SENT // its run was admitted, or it reached the run
        PendingState.FAILED -> SendState.FAILED
        else -> SendState.QUEUED
    },
    idempotencyKey = idempotencyKey,
    error = error,
    attempted = attempted,
    runId = runId.takeIf { state == PendingState.SENDING }, // a steer's run id is the run it joined, not one it started
    images = images.digestList(),
)

/**
 * Each outcome goes to the reply that owns its message row, or else to the last reply whose first row sits before
 * that row's position (a late tool result does not move a reply) ([positions]: message id to transcript position). An unknown row means the last reply.
 */
private fun withOutcomes(positions: Map<Long, Int>, items: List<ChatItem>, outcomes: List<ReplyOutcomeEntity>): List<ChatItem> {
    if (outcomes.isEmpty()) return items
    val replies = items.indices.filter { items[it] is AssistantReply }
    val result = items.toMutableList()
    for (o in outcomes) {
        val outcome = ReplyOutcome.entries.firstOrNull { it.name.equals(o.outcome, ignoreCase = true) } ?: continue
        val at = positions[o.afterMessageId]
        val target = replies.firstOrNull { o.afterMessageId in (items[it] as AssistantReply).rowIds }
            ?: if (at == null) {
                replies.lastOrNull()
            } else {
                replies.lastOrNull { r -> ((items[r] as AssistantReply).rowIds.firstOrNull()?.let(positions::get) ?: Int.MAX_VALUE) < at }
            }
            ?: continue
        result[target] = (result[target] as AssistantReply).copy(outcome = outcome)
    }
    return result
}
