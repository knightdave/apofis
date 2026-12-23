package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.SessionDto
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity

/** The list reads of a two-page refresh, as a graph's server records them. */
internal const val L0 = "GET /api/sessions?limit=200&offset=0"
internal const val L200 = "GET /api/sessions?limit=200&offset=200"

/** The exact read of [id]. */
internal fun exact(id: String) = "GET /api/sessions/$id"

/** One list row as the server sends it. [child] is the raw JSON of is_internal_child; [child] and [parent] are left out when null. */
internal fun listRow(
    id: String,
    source: String = "cli",
    title: String? = "t $id",
    preview: String? = "p",
    messages: Int = 1,
    pinned: Boolean = false,
    archived: Boolean = false,
    hidden: Boolean = false,
    root: String? = null,
    lineage: List<String> = emptyList(),
    child: String? = null,
    parent: String? = null,
    lastActive: Double? = 2.0,
    startedAt: Double = 1.0,
): String = buildJsonObject {
    put("id", id)
    put("source", source)
    put("title", title)
    put("pinned", pinned)
    put("archived", archived)
    put("hidden", hidden)
    put("started_at", startedAt)
    put("last_active", lastActive)
    put("message_count", messages)
    put("preview", preview)
    if (root != null) put("_lineage_root_id", root)
    putJsonArray("_lineage_ids") { lineage.forEach { add(it) } }
    if (child != null) put("is_internal_child", Json.parseToJsonElement(child))
    if (parent != null) put("parent_session_id", parent)
}.toString()

/** The SessionDto of [listRow], decoded as the app decodes it. */
internal fun listRowDto(
    id: String,
    source: String = "cli",
    title: String? = "t $id",
    preview: String? = "p",
    messages: Int = 1,
    pinned: Boolean = false,
    archived: Boolean = false,
    hidden: Boolean = false,
    root: String? = null,
    lineage: List<String> = emptyList(),
    child: String? = null,
    parent: String? = null,
    lastActive: Double? = 2.0,
    startedAt: Double = 1.0,
): SessionDto = HermesApi.json.decodeFromString<SessionDto>(
    listRow(
        id = id, source = source, title = title, preview = preview, messages = messages, pinned = pinned, archived = archived,
        hidden = hidden, root = root, lineage = lineage, child = child, parent = parent, lastActive = lastActive,
        startedAt = startedAt,
    ),
)

/** A list page. */
internal fun page(rows: List<String>, hasMore: Boolean = false) =
    """{"object":"list","data":[${rows.joinToString(",")}],"has_more":$hasMore}"""

/** An exact read's answer. */
internal fun envelope(row: String) = """{"session":$row}"""

internal fun jsonResponse(body: String): MockResponse =
    MockResponse.Builder().code(200).body(body).addHeader("Content-Type", "application/json").build()

internal fun serverError(): MockResponse = MockResponse.Builder().code(500).build()

/**
 * One graph: its own server (every request recorded as "<METHOD> <target>", an unrouted one answered 500), its own in-memory
 * database, open flag and index (or none), and the real repository over them. With [trace], both Room executors run on
 * its one worker and its callback traces matching queries.
 */
internal class Graph(indexed: Boolean, private val trace: QueryTrace? = null) : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val server = MockWebServer()
    val db: AppDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .apply { trace?.install(this) }
        .build()
    val open = AtomicBoolean(true)
    val idx: OtherIndex? = if (indexed) OtherIndex(db) else null
    val repo: ChatRepository

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = "${request.method} ${request.target}"
                requests.add(target)
                return routes[target]?.invoke(request) ?: serverError()
            }
        }
        server.start()
        repo = ChatRepository(HermesApi(server.url("/").toString(), "secret-key"), db, now = { 1_000L }, active = open::get, others = idx)
    }

    /** Answers [target] with [body] from now on. */
    fun route(target: String, body: String) {
        routes[target] = { jsonResponse(body) }
    }

    override fun close() {
        db.close()
        server.close()
        trace?.close()
    }
}

/** Every graph one test makes, closed after it. */
internal class Graphs : AutoCloseable {
    private val made = mutableListOf<Graph>()

    fun graph(indexed: Boolean = true, trace: QueryTrace? = null): Graph = Graph(indexed, trace).also { made.add(it) }

    override fun close() {
        for (g in made) g.close()
    }
}

private val TABLES = listOf(
    "SessionEntity", "MessageEntity", "PendingSendEntity", "ActiveRunEntity", "ReplyOutcomeEntity",
    "NoticeOutboxEntity", "NoticeStateEntity", "ImageBindingEntity", "AgentFileEntity",
)

/** All nine entity tables, each SELECT * as a sorted list of column strings. */
internal fun dump(db: AppDatabase): Map<String, List<String>> = TABLES.associateWith { table ->
    db.openHelper.readableDatabase.query("SELECT * FROM $table").use { c ->
        val rows = mutableListOf<String>()
        while (c.moveToNext()) rows.add((0 until c.columnCount).joinToString("|") { "${c.getColumnName(it)}=${c.getString(it)}" })
        rows.sorted()
    }
}

/** What one refresh did to its graph, the part the index must never change. */
internal data class Receipt(
    val requests: List<String>,
    val dump: Map<String, List<String>>,
    val onCachedKeys: List<Set<String>>,
    val refreshedDelta: Long,
    val exceptionClassName: String?,
) {
    /** The exception itself, for the scenario's own assertions; twins compare its class name. */
    var error: Throwable? = null
}

/** Runs [block], a refresh given the receipt's onCached, on [g]; its exception is kept. */
internal suspend fun receipt(g: Graph, block: suspend (onCached: (Set<String>) -> Unit) -> Unit): Receipt {
    val keys = CopyOnWriteArrayList<Set<String>>()
    val before = g.repo.refreshed.value
    val error = try {
        block { keys.add(it) }
        null
    } catch (e: Throwable) {
        e
    }
    val r = Receipt(g.requests.toList(), dump(g.db), keys.toList(), g.repo.refreshed.value - before, error?.javaClass?.name)
    r.error = error
    return r
}

/** The receipts of one scenario run with an index and without one. */
internal class Twin(val indexed: Receipt, val plain: Receipt, val graph: Graph, val plainGraph: Graph) {
    val idx: OtherIndex get() = graph.idx!!
}

/** Runs the same seeding and routes ([setup]) and the same [refresh] on a graph with an index and on one without. */
internal suspend fun Graphs.twin(
    setup: suspend Graph.() -> Unit,
    refresh: suspend Graph.(onCached: (Set<String>) -> Unit) -> Unit = { repo.refreshSessions(it) },
): Twin {
    val withIndex = graph(indexed = true)
    withIndex.setup()
    val indexed = receipt(withIndex) { withIndex.refresh(it) }
    val without = graph(indexed = false)
    without.setup()
    val plain = receipt(without) { without.refresh(it) }
    return Twin(indexed, plain, withIndex, without)
}

/** The two receipts equal field by field. */
internal fun assertSameReceipts(t: Twin) {
    val changed = "the own refresh changed with the index attached: "
    assertEquals(changed + "requests", t.plain.requests, t.indexed.requests)
    assertEquals(changed + "dump", t.plain.dump, t.indexed.dump)
    assertEquals(changed + "onCachedKeys", t.plain.onCachedKeys, t.indexed.onCachedKeys)
    assertEquals(changed + "refreshedDelta", t.plain.refreshedDelta, t.indexed.refreshedDelta)
    assertEquals(changed + "exceptionClassName", t.plain.exceptionClassName, t.indexed.exceptionClassName)
}

/** The current publication's entries; collecting shown attaches a host briefly. */
internal suspend fun entries(idx: OtherIndex): List<OtherEntry> = withTimeout(10_000) { idx.shown(flowOf(true)).first() }

/** The listed ids of [entries], in order. */
internal fun idsOf(entries: List<OtherEntry>): List<String> = entries.map { it.ref.requestSegment() }

/** The entry of [id] in the current publication. */
internal suspend fun entry(idx: OtherIndex, id: String): OtherEntry =
    entries(idx).firstOrNull { it.ref.requestSegment() == id } ?: throw AssertionError("setup: $id was not offered")

/** Waits up to 10 s of real time for [condition] to return; false on timeout. */
internal suspend fun within10s(condition: suspend () -> Unit): Boolean =
    withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { condition(); true } } == true

internal suspend fun joinWithin10s(job: Job): Boolean = within10s { job.join() }

/** The named quiet wait of a negative: 300 ms of real time, never a test dispatcher. */
internal suspend fun quiet300ms() = withContext(Dispatchers.Default) { delay(300) }

/** Cancels [job] and waits up to 10 s for it to end. */
internal suspend fun stop(job: Job, what: String) {
    job.cancel()
    assertTrue("setup: $what did not end", joinWithin10s(job))
}

/** A real host of [idx] in its own coroutine, as the drawer attaches one. */
internal fun CoroutineScope.attachHost(idx: OtherIndex, online: Flow<Boolean> = MutableStateFlow(true)): Job =
    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { idx.host(online) }

/** A held route: [answer] holds its request until [release], at most 10 s of real time, with entered and finished signals. */
internal class Hold {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    private val expired = AtomicBoolean(false)

    fun answer(response: () -> MockResponse): (RecordedRequest) -> MockResponse = {
        try {
            entered.countDown()
            if (!released.await(10, SECONDS)) expired.set(true)
            response()
        } finally {
            finished.countDown()
        }
    }

    suspend fun awaitEntered(): Boolean = withContext(Dispatchers.IO) { entered.await(10, SECONDS) }

    fun release() = released.countDown()

    /** After [release]: the held request was answered and its wait did not time out. */
    suspend fun assertFinished() {
        assertTrue("setup: a held route never finished", withContext(Dispatchers.IO) { finished.await(10, SECONDS) })
        assertFalse("setup: a held route timed out", expired.get())
    }
}

/** Runs [body], then [cleanup]; a failure of [cleanup] after one of [body] is added to it as suppressed, never replacing it. */
internal inline fun <T> withCleanup(body: () -> T, cleanup: () -> Unit): T {
    var failure: Throwable? = null
    try {
        return body()
    } catch (t: Throwable) {
        failure = t
        throw t
    } finally {
        try {
            cleanup()
        } catch (c: Throwable) {
            if (failure == null) throw c
            failure.addSuppressed(c)
        }
    }
}

/** A plain worker thread that keeps the throwable it ends with. */
private class TestThread(name: String, body: () -> Unit) {
    @Volatile var error: Throwable? = null
    val thread: Thread = kotlin.concurrent.thread(name = name, isDaemon = true) {
        try {
            body()
        } catch (t: Throwable) {
            error = t
        }
    }
}

/** Joins every thread, each within 10 s; none may still run or have ended with a throwable. */
private fun joinAll(threads: List<TestThread>) {
    for (t in threads) t.thread.join(10_000)
    for (t in threads) assertFalse("setup: a worker did not end", t.thread.isAlive)
    for (t in threads) t.error?.let { throw AssertionError("setup: a worker failed", it) }
}

/** A worker inside [lease]'s commit section, held there until [release] (at most 10 s), then writing its excerpt. */
private class HeldHandoff(lease: OtherLease) {
    val writes: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val inside = CountDownLatch(1)
    private val released = CountDownLatch(1)
    @Volatile var holdStart = 0L
    @Volatile var holdEnded = false
    @Volatile var holdExpired = false
    val result = AtomicReference<Boolean?>(null)
    val worker = TestThread("handoff") {
        result.set(
            lease.commit({ true }) {
                holdStart = System.nanoTime()
                inside.countDown()
                val held = released.await(10, SECONDS)
                if (!held) holdExpired = true
                holdEnded = true
                writes.add("o_1 excerpt")
                events.add("handoff")
            },
        )
    }

    /** What remains of the hold's 10 s budget. */
    fun holdLeft() = holdStart + SECONDS.toNanos(10) - System.nanoTime()

    fun release() = released.countDown()

    /** Immediately before an observation made while the handoff is held. */
    fun beforeObservation() = assertTrue("fixture: less than 2 s of the hold left for the observation", holdLeft() >= SECONDS.toNanos(2))

    /** After that observation, before its named assertion. */
    fun afterObservation() = assertFalse("fixture: the hold ended during the observation", holdEnded)
}

/** A call on a thread of its own whose completion is fetched with a 1 s deadline while a handoff is held. */
private class LockProbe(call: () -> Unit) {
    private val started = CountDownLatch(1)
    private val done = CountDownLatch(1)
    val worker = TestThread("probe") {
        started.countDown()
        call()
        done.countDown()
    }

    /** True when the call completed within 1 s, observed under [handoff]'s budget. */
    fun observe(handoff: HeldHandoff): Boolean {
        assertTrue("setup: the lock probe never started", started.await(10, SECONDS))
        handoff.beforeObservation()
        val acquired = done.await(1, SECONDS)
        handoff.afterObservation()
        return acquired
    }
}

@RunWith(RobolectricTestRunner::class)
class OtherIndexRefreshTest {
    private val graphs = Graphs()

    @After
    fun tearDown() = graphs.close()

    private fun ownRow(key: String, archived: Boolean = false, hidden: Boolean = false, existsOnServer: Boolean = true) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = "t $key", pinned = false, archived = archived, startedAt = 1.0,
        lastActiveAt = 2.0, messageCount = 1, preview = "p", stale = false, existsOnServer = existsOnServer, hidden = hidden,
    )

    /** An own local row that claims [lineage] beside its key. */
    private fun localRow(key: String, lineage: String) = SessionEntity(
        key = key, currentId = key, lineageIds = lineage, title = null, pinned = false, archived = false, startedAt = 1.0,
        lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false, hidden = false,
        createStarted = false,
    )

    private fun message(key: String) = MessageEntity(
        sessionKey = key, position = 0, id = 1, role = "user", displayKind = null, content = "m1", reasoning = null,
        toolCallsJson = null, toolCallId = null, toolName = null, timestamp = 1.0, finishReason = null,
    )

    private fun queuedSend(key: String) = PendingSendEntity(
        idempotencyKey = "send-$key", sessionKey = key, text = "unsent", requestBody = "{}", createdAt = 5L, state = "queued",
        runId = null, error = null,
    )

    private fun firstPage() = page(
        listOf(listRow("apofis-a", source = "api_server")) + (0 until 199).map { listRow("cli_$it") } +
            listRow("pin_1", pinned = true) + listRow("dup_1", pinned = true, root = "R1"),
        hasMore = true,
    )

    private fun secondPage() = page(
        listOf(
            listRow("20261201_101010_ab12", title = "Backup notes"),
            listRow("pin_1", pinned = true, lastActive = 3.0),
            listRow("dup_1", pinned = true, root = "R2"),
            listRow("h_1", hidden = true),
            listRow("stub_1", messages = 0, title = null, preview = null),
            listRow("apofis-push-9"),
        ),
    )

    /** 200 foreign pins on one page, the one at [hiddenAt] hidden. */
    private fun pins(hiddenAt: Int? = null) = page((0 until 200).map { listRow("p$it", pinned = true, hidden = it == hiddenAt) })

    /** Own apofis-a with a cached message and local apofis-l; with [archivedAndRetained], archived apofis-arch and hidden apofis-h holding a queued send. */
    private suspend fun Graph.seedOwnRows(archivedAndRetained: Boolean = true) {
        db.sessionDao().upsert(ownRow("apofis-a"))
        db.messageDao().insertAll(listOf(message("apofis-a")))
        if (archivedAndRetained) {
            db.sessionDao().upsert(ownRow("apofis-arch", archived = true))
            db.sessionDao().upsert(ownRow("apofis-h", hidden = true))
            db.pendingSendDao().upsert(queuedSend("apofis-h"))
        }
        db.sessionDao().upsert(ownRow("apofis-l", existsOnServer = false))
    }

    private fun Graph.routeFirstScenario(second: (RecordedRequest) -> MockResponse = { jsonResponse(secondPage()) }) {
        route(L0, firstPage())
        routes[L200] = second
        route(exact("apofis-arch"), envelope(listRow("apofis-arch", source = "api_server", archived = true, title = "Archived plans")))
        route(exact("apofis-h"), envelope(listRow("apofis-h", source = "api_server", hidden = true)))
    }

    /** A refresh that offers o_1 and o_2. */
    private suspend fun offerTwo(g: Graph) {
        g.route(L0, page(listOf(listRow("o_1"), listRow("o_2"))))
        g.repo.refreshSessions()
    }

    /** Lists [rows] and refreshes. */
    private suspend fun listOnly(g: Graph, vararg rows: String) {
        g.route(L0, page(rows.toList()))
        g.repo.refreshSessions()
    }

    /** A first refresh that offers o_1 and o_2 over two pages; o_1's handle. */
    private suspend fun publishedOverTwoPages(g: Graph): OtherRef {
        g.route(L0, page(listOf(listRow("o_1"), listRow("o_2")), hasMore = true))
        g.route(L200, page(listOf(listRow("o_3"))))
        g.repo.refreshSessions()
        val ref = entry(g.idx!!, "o_1").ref
        assertFalse("setup: the first refresh left no live lease", ref.lease.retired)
        return ref
    }

    @Test
    fun observationPrecedesTheIdCollapse() = runBlocking<Unit> {
        val g = graphs.graph()
        g.route(L0, firstPage())
        g.route(L200, secondPage())
        g.repo.refreshSessions()
        val shown = entries(g.idx!!)
        val ids = idsOf(shown)
        assertFalse("an id disputed across pages was offered", "dup_1" in ids)
        val pin = shown.filter { it.ref.requestSegment() == "pin_1" }
        assertTrue("a repeated pin did not show its newest sighting", pin.size == 1 && pin.single().lastActive == 3.0)
        val expected = (0 until 199).map { "cli_$it" }.toSet() + "pin_1" + "20261201_101010_ab12"
        assertEquals("the offered set", expected, ids.toSet())
        assertEquals("the offered set", "Backup notes", shown.single { it.ref.requestSegment() == "20261201_101010_ab12" }.label)
        assertEquals("the requests", listOf(L0, L200), g.requests.toList())
    }

    @Test
    fun theRepeatedWindowIsObserved() = runBlocking<Unit> {
        val g = graphs.graph()
        g.route(L0, pins())
        g.route(L200, pins(hiddenAt = 7))
        g.repo.refreshSessions()
        assertEquals("setup: the pager did not end at the repeated window", listOf(L0, L200), g.requests.toList())
        assertEquals(
            "a sighting of the terminal repeated window was not observed",
            (0 until 200).filter { it != 7 }.map { "p$it" }.toSet(),
            idsOf(entries(g.idx!!)).toSet(),
        )
    }

    @Test
    fun noInterferenceOnSuccess() = runBlocking<Unit> {
        val t = graphs.twin(setup = { seedOwnRows(); routeFirstScenario() })
        val r = t.indexed
        assertNull("the scenario's exception", r.error)
        assertEquals("the scenario's list reads", listOf(L0, L200), r.requests.take(2))
        assertEquals("the scenario's exact reads", setOf(exact("apofis-arch"), exact("apofis-h")), r.requests.drop(2).toSet())
        assertEquals("the scenario's request count", 4, r.requests.size)
        assertEquals("the scenario's onCached calls", listOf(setOf("apofis-a", "apofis-arch", "apofis-h", "apofis-l")), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 1L, r.refreshedDelta)
        assertSameReceipts(t)
    }

    @Test
    fun noInterferenceOnAFailedPage() = runBlocking<Unit> {
        val t = graphs.twin(setup = { seedOwnRows(); routeFirstScenario { serverError() } })
        val r = t.indexed
        val e = r.error
        assertTrue("the scenario's exception", e is ApiError.Http && e.status == 500)
        assertEquals("the scenario's requests", listOf(L0, L200), r.requests)
        assertEquals("the scenario's onCached calls", emptyList<Set<String>>(), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 0L, r.refreshedDelta)
        assertSameReceipts(t)
    }

    @Test
    fun noInterferenceOnClose() = runBlocking<Unit> {
        val t = graphs.twin(setup = {
            seedOwnRows()
            routeFirstScenario {
                open.set(false)
                jsonResponse(secondPage())
            }
        })
        val r = t.indexed
        assertNull("the scenario's exception", r.error)
        assertEquals("the scenario's requests", listOf(L0, L200), r.requests)
        assertEquals("the scenario's onCached calls", emptyList<Set<String>>(), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 0L, r.refreshedDelta)
        assertSameReceipts(t)
    }

    @Test
    fun noInterferenceOnCancellation() = runBlocking<Unit> {
        val holds = HashMap<Graph, Hold>()
        val t = graphs.twin(setup = {
            val hold = Hold()
            holds[this] = hold
            seedOwnRows()
            routeFirstScenario(hold.answer { jsonResponse(secondPage()) })
        }) { onCached ->
            val hold = holds.getValue(this)
            coroutineScope {
                var caught: Throwable? = null
                val job = launch {
                    try {
                        repo.refreshSessions(onCached)
                    } catch (e: Throwable) {
                        caught = e
                        throw e
                    }
                }
                withCleanup({
                    assertTrue("setup: page 2 was never requested", hold.awaitEntered())
                    job.cancel()
                    assertTrue("setup: the cancelled refresh did not end", joinWithin10s(job))
                }) { hold.release() }
                caught?.let { throw it }
            }
        }
        val r = t.indexed
        assertTrue("the scenario's exception", r.error is CancellationException)
        assertEquals("the scenario's requests", listOf(L0, L200), r.requests)
        assertEquals("the scenario's onCached calls", emptyList<Set<String>>(), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 0L, r.refreshedDelta)
        quiet300ms()
        assertEquals("the servers saw different requests after the job ended", listOf(L0, L200), t.graph.requests.toList())
        assertEquals("the servers saw different requests after the job ended", listOf(L0, L200), t.plainGraph.requests.toList())
        for (hold in holds.values) hold.assertFinished()
        assertSameReceipts(t)
    }

    @Test
    fun noInterferenceOnTheNoProgressExit() = runBlocking<Unit> {
        val t = graphs.twin(setup = {
            seedOwnRows(archivedAndRetained = false)
            route(L0, pins())
            route(L200, pins(hiddenAt = 7))
        })
        val r = t.indexed
        assertNull("the scenario's exception", r.error)
        assertEquals("the scenario's requests", listOf(L0, L200), r.requests)
        assertEquals("the scenario's onCached calls", listOf(setOf("apofis-a", "apofis-l")), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 1L, r.refreshedDelta)
        assertSameReceipts(t)
    }

    @Test
    fun aFailedRefreshClearsTheSnapshot() = runBlocking<Unit> {
        val g = graphs.graph()
        val ref = publishedOverTwoPages(g)
        g.routes[L200] = { serverError() }
        val failure = runCatching { g.repo.refreshSessions() }.exceptionOrNull()
        assertTrue("setup: the second refresh did not fail at page 2", failure is ApiError.Http)
        assertTrue("a failed refresh left a live lease", ref.lease.retired)
        assertEquals("a failed refresh left a publication", emptyList<OtherEntry>(), entries(g.idx!!))
    }

    @Test
    fun aCancelledRefreshClearsTheSnapshot() = runBlocking<Unit> {
        val g = graphs.graph()
        val ref = publishedOverTwoPages(g)
        val hold = Hold()
        g.routes[L200] = hold.answer { jsonResponse(page(listOf(listRow("o_3")))) }
        val job = launch { g.repo.refreshSessions() }
        withCleanup({
            assertTrue("setup: page 2 of the second refresh was never requested", hold.awaitEntered())
            job.cancel()
            assertTrue("setup: the cancelled refresh did not end", joinWithin10s(job))
            assertTrue("a cancelled refresh left a live lease", ref.lease.retired)
            assertEquals("a cancelled refresh left a publication", emptyList<OtherEntry>(), entries(g.idx!!))
        }) {
            hold.release()
            hold.assertFinished()
        }
    }

    @Test
    fun aCloseDuringPagingPublishesNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        g.route(L0, page(listOf(listRow("o_1"), listRow("o_2")), hasMore = true))
        g.routes[L200] = {
            g.open.set(false)
            jsonResponse(page(listOf(listRow("o_3"))))
        }
        g.repo.refreshSessions()
        assertEquals("setup: the refresh did not reach page 2", listOf(L0, L200), g.requests.toList())
        assertEquals("a refresh closed during paging published", emptyList<OtherEntry>(), entries(idx))
        idx.close()
        assertFalse(
            "the index published after close",
            idx.publish(Sightings().apply { observe(listOf(listRowDto("late"))) }, idx.begin(), { true }, RetiredLeases()),
        )
        assertEquals("the publication changed after close", emptyList<OtherEntry>(), entries(idx))
    }

    @Test
    fun theNoProgressExitKeepsNoUnseenOther() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("old_1"))
        assertEquals("setup: the first refresh did not offer old_1", listOf("old_1"), idsOf(entries(idx)))
        g.route(L0, pins())
        g.route(L200, pins(hiddenAt = 7))
        g.repo.refreshSessions()
        assertEquals("setup: the second refresh did not end at the repeated window", listOf(L0, L0, L200), g.requests.toList())
        assertFalse("a no-progress exit kept an Other this refresh did not see", "old_1" in idsOf(entries(idx)))
    }

    @Test
    fun anOlderRefreshCannotReintroduceOrClearANewer() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        val hold = Hold()
        val held = hold.answer { jsonResponse(page(listOf(listRow("a_1")))) }
        val calls = AtomicInteger()
        g.routes[L0] = { request -> if (calls.incrementAndGet() == 1) held(request) else jsonResponse(page(listOf(listRow("b_1")))) }
        val record = CopyOnWriteArrayList<List<String>>()
        // Unconfined: each publication is recorded while it is set, so the record is the publication order.
        val collector = launch(Dispatchers.Unconfined) { idx.shown(flowOf(true)).collect { record.add(idsOf(it)) } }
        val a = launch(Dispatchers.Default) { g.repo.refreshSessions() }
        var b: Job? = null
        withCleanup({
            assertTrue("setup: refresh A never asked for its page", hold.awaitEntered())
            // Undispatched: B runs up to its wait for the repository lock A holds before launch returns.
            val queued = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { g.repo.refreshSessions() }
            b = queued
            hold.release()
            assertTrue("setup: refresh A did not end", joinWithin10s(a))
            assertTrue("setup: refresh B did not end", joinWithin10s(queued))
            assertEquals("publications did not follow the lock order", listOf("b_1"), record.last())
            assertTrue("publications did not follow the lock order", record.indexOf(listOf("a_1")) in 0 until record.lastIndex)
        }) {
            hold.release()
            b?.let { stop(it, "refresh B") }
            stop(a, "refresh A")
            stop(collector, "the collector")
            hold.assertFinished()
        }
    }

    @Test
    fun aRefreshCancelledWhileWaitingForTheLockClearsNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("a_1"))
        val ref = entry(idx, "a_1").ref
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val expired = AtomicBoolean(false)
        val holder = launch(Dispatchers.Default) {
            withRepositoryLock {
                held.countDown()
                if (!release.await(10, SECONDS)) expired.set(true)
            }
        }
        withCleanup({
            assertTrue("setup: the third call never held the lock", withContext(Dispatchers.IO) { held.await(10, SECONDS) })
            // Undispatched: B runs up to its wait for the lock before launch returns.
            val b = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { g.repo.refreshSessions() }
            b.cancel()
            assertTrue("setup: refresh B did not end", joinWithin10s(b))
        }) {
            release.countDown()
            assertTrue("setup: the lock holder did not end", joinWithin10s(holder))
            assertFalse("setup: the lock holder timed out", expired.get())
        }
        assertEquals("a refresh cancelled while waiting for the lock changed the publication", listOf("a_1"), idsOf(entries(idx)))
        assertFalse("a refresh cancelled while waiting for the lock retired a lease", ref.lease.retired)
    }

    @Test
    fun anEvictedOwnRowStillVetoesItsRefresh() = runBlocking<Unit> {
        val t = graphs.twin(setup = {
            db.sessionDao().upsert(ownRow("apofis-e"))
            route(L0, page(listOf(listRow("f_e", root = "apofis-e"))))
        })
        val r = t.indexed
        assertNull("the scenario's exception", r.error)
        assertEquals("the scenario's requests", listOf(L0), r.requests)
        assertEquals("the scenario's onCached calls", listOf(emptySet<String>()), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 1L, r.refreshedDelta)
        assertNull("the own row was not evicted as at the base", t.graph.db.sessionDao().get("apofis-e"))
        assertFalse("an evicted own row did not veto its refresh", "f_e" in idsOf(entries(t.idx)))
        assertSameReceipts(t)
    }

    @Test
    fun exactOnlyForeignNeverMints() = runBlocking<Unit> {
        val g = graphs.graph()
        g.db.sessionDao().upsert(ownRow("apofis-arch", archived = true))
        g.route(L0, page(listOf(listRow("f_z", root = "zz_root"))))
        g.route(exact("apofis-arch"), envelope(listRow("apofis-arch", source = "cli", root = "zz_root", archived = true)))
        g.repo.refreshSessions()
        assertEquals("setup: the archived own row was not read by id", listOf(L0, exact("apofis-arch")), g.requests.toList())
        val shown = idsOf(entries(g.idx!!))
        assertFalse("an exact reply minted an entry", "apofis-arch" in shown)
        assertFalse("an exact reply did not veto a listed claimant of its root", "f_z" in shown)
    }

    @Test
    fun ownRowsChangedSinceTheSnapshotAreIntersected() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val first = entry(idx, "o_1").ref
        val probe = attachHost(idx)
        withCleanup({ assertTrue("setup: an unclaimed Other is admitted", answered(idx, first)) }) { stop(probe, "the probe host") }
        val drawer = ShownRecord(this, idx)
        withCleanup({
            val (ref, ref2) = drawer.bothOffered()
            assertSame("setup: the drawer did not show the admitted handle", first, ref)
            assertFalse("setup: an initial lease was retired", ref.lease.retired || ref2.lease.retired)
            g.db.sessionDao().upsert(localRow("apofis-c9", "o_1"))
            assertTrue(
                "the drawer still shows an Other an own row claims",
                drawer.await { l -> idsOf(l) == listOf("o_2") && l.single().ref === ref2 } != null,
            )
            g.db.sessionDao().upsert(localRow("apofis-c8", "o_2"))
            assertTrue("the drawer still shows an Other an own row claims", drawer.await { it.isEmpty() } != null)
            assertEquals(
                "the drawer did not record two successive removals on one subscription",
                listOf(listOf("o_1", "o_2"), listOf("o_2"), emptyList()),
                drawer.history.map(::idsOf),
            )
            assertTrue("the reader still watches an Other an own row claims", within10s { idx.admission.watch(ref).first { it == null } })
            assertFalse("confirmed after the claim", answered(idx, ref))
            assertTrue("the claimed offer kept its lease", ref.lease.retired)
            assertTrue("the claimed offer kept its lease", ref2.lease.retired)
        }) { stop(drawer.job, "the drawer") }
    }

    @Test
    fun anUnclaimedEntryStaysAdmitted() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val drawer = ShownRecord(this, idx)
        withCleanup({
            val (ref, ref2) = drawer.bothOffered()
            g.db.sessionDao().upsert(localRow("apofis-x9", "x_9"))
            g.db.sessionDao().upsert(localRow("apofis-o2", "o_2"))
            val after = drawer.await { l -> "o_2" !in idsOf(l) && l.none { it.ref === ref2 } }
            assertTrue("setup: the claimed o_2 did not leave the drawer", after != null)
            assertTrue("an unclaimed Other lost its admission", after!!.any { it.ref === ref })
            assertTrue("an unclaimed Other lost its admission", answered(idx, ref))
        }) { stop(drawer.job, "the drawer") }
    }

    @Test
    fun theIndexWritesAndRequestsNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val requests = g.requests.toList()
        val rows = dump(g.db)
        val host = attachHost(idx)
        withCleanup({
            val ref = idx.shown(flowOf(true)).first().first().ref
            repeat(20) { assertTrue("setup: an unclaimed Other was denied", idx.admission.confirm(ref, ref.lease)) }
        }) { stop(host, "the host") }
        assertEquals("the index made a request", requests, g.requests.toList())
        assertEquals("the index wrote a row", rows, dump(g.db))
    }

    @Test
    fun aHandleNamesNoIndex() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val ref = entry(idx, "o_1").ref
        assertEquals("a handle's text is not neutral", "OtherRef", ref.toString())
        assertEquals("a lease's text is not neutral", "OtherLease", ref.lease.toString())
        assertTrue("the lazy key carries the id", Regex("other:[0-9a-f]{32}").matches(ref.key))
        assertFalse("the lazy key carries the id", "o_1" in ref.key)
        assertEquals("the key is not the digest of the id", otherKey("o_1"), ref.key)
        val idx2 = OtherIndex(g.db)
        assertTrue(
            "setup: the second index did not publish",
            idx2.publish(Sightings().apply { observe(listOf(listRowDto("o_1"))) }, idx2.begin(), { true }, RetiredLeases()),
        )
        val ref2 = entry(idx2, "o_1").ref
        assertNotEquals("handles of two indexes are equal", ref, ref2)
        val host = attachHost(idx)
        withCleanup({
            assertTrue("setup: the index denied its own handle", idx.admission.confirm(ref, ref.lease))
            assertFalse("one index admitted another's lease", idx.admission.confirm(ref2, ref2.lease))
        }) { stop(host, "the host") }
    }

    @Test
    fun aChangedIdentityGetsANewHandle() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("tip-f"))
        val ref1 = entry(idx, "tip-f").ref
        listOnly(g, listRow("tip-f", source = "tui"))
        val ref2 = entry(idx, "tip-f").ref
        assertNotSame("an incompatible offer kept its lease", ref1, ref2)
        assertTrue("an incompatible offer kept its lease", ref1.lease.retired)
    }

    @Test
    fun aMetadataOnlyChangeKeepsTheHandle() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("tip-f"))
        val ref1 = entry(idx, "tip-f").ref
        listOnly(g, listRow("tip-f", title = "Renamed", lastActive = 9.0, messages = 7))
        val e = entry(idx, "tip-f")
        assertSame("a metadata change retired the lease", ref1, e.ref)
        assertEquals("a metadata change retired the lease", "Renamed", e.label)
        assertFalse("a metadata change retired the lease", ref1.lease.retired)
    }

    @Test
    fun anOmittedThenReofferedIdentityGetsANewHandle() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("tip-f"))
        val ref1 = entry(idx, "tip-f").ref
        listOnly(g)
        assertFalse("setup: the omitting refresh still offered tip-f", "tip-f" in idsOf(entries(idx)))
        listOnly(g, listRow("tip-f"))
        val ref3 = entry(idx, "tip-f").ref
        assertNotSame("a reoffer revived a retired lease", ref1, ref3)
        assertTrue("a reoffer revived a retired lease", ref1.lease.retired)
    }

    @Test
    fun cancellationAtTheLastCallbackPublishesNothing() = runBlocking<Unit> {
        val t = graphs.twin(setup = {
            db.sessionDao().upsert(ownRow("apofis-a"))
            route(L0, page(listOf(listRow("apofis-a", source = "api_server", title = "Own renamed"), listRow("o_1"), listRow("o_2"))))
        }) { onCached ->
            coroutineScope {
                lateinit var job: Job
                var caught: Throwable? = null
                job = launch {
                    try {
                        repo.refreshSessions { keys ->
                            onCached(keys)
                            job.cancel()
                        }
                    } catch (e: Throwable) {
                        caught = e
                        throw e
                    }
                }
                assertTrue("setup: the cancelled refresh did not end", joinWithin10s(job))
                caught?.let { throw it }
            }
        }
        val r = t.indexed
        assertTrue("the cancelled refresh did not end by cancellation", r.error is CancellationException)
        assertEquals("the last callback did not run once", 1, r.onCachedKeys.size)
        assertEquals("a cancelled refresh counted itself", 0L, r.refreshedDelta)
        assertEquals("a cancelled refresh published", emptyList<OtherEntry>(), entries(t.idx))
        assertEquals("the cancelled refresh did not make exactly the list request", listOf(L0), r.requests)
        assertEquals("the cancelled refresh's one callback did not get exactly the own key", listOf(setOf("apofis-a")), r.onCachedKeys)
        assertEquals("the cancelled refresh lost its committed own write", "Own renamed", t.graph.db.sessionDao().get("apofis-a")?.title)
        assertSameReceipts(t)
    }

    private val ownListed = listRow("apofis-a", source = "api_server")
    private val pinQ = listRow("q", pinned = true, title = "Pinned notes")

    private fun cli(range: IntRange) = range.map { listRow("cli_$it") }

    /** Own apofis-a cached; a full first window of 200 unpinned rows plus pins, then a short second one. */
    private fun ownRootedPin(first: List<String>, second: List<String>, tip: String) = runBlocking<Unit> {
        val t = graphs.twin(setup = {
            db.sessionDao().upsert(ownRow("apofis-a"))
            route(L0, page(first, hasMore = true))
            route(L200, page(second))
        })
        val r = t.indexed
        assertEquals("the pager did not page twice", listOf(L0, L200), r.requests)
        assertTrue("the refresh did not commit", r.error == null && r.refreshedDelta == 1L)
        assertEquals("the refresh did not report its own key once", listOf(setOf("apofis-a")), r.onCachedKeys)
        val shown = entries(t.idx)
        assertFalse("a contested pin was offered", shown.any { it.ref.requestSegment() == "p" })
        assertTrue("the disjoint pin is missing", shown.any { it.ref.requestSegment() == "q" && it.label == "Pinned notes" })
        assertEquals("the own tip is not the base's for this input", tip, t.graph.db.sessionDao().get("apofis-a")?.currentId)
        assertSameReceipts(t)
    }

    @Test
    fun ownRootedPinCases() {
        ownRootedPin( // A1
            listOf(ownListed) + cli(0..198) + listRow("p", pinned = true) + pinQ,
            cli(199..199) + listRow("p", pinned = true, root = "apofis-a") + pinQ,
            tip = "apofis-a",
        )
        ownRootedPin( // A1Reversed
            listOf(ownListed) + cli(0..198) + listRow("p", pinned = true, root = "apofis-a") + pinQ,
            cli(199..199) + listRow("p", pinned = true) + pinQ,
            tip = "apofis-a",
        )
        ownRootedPin( // A2
            listOf(ownListed) + cli(0..198) + listRow("p", pinned = true) + pinQ,
            cli(199..199) + listRow("p", source = "api_server", pinned = true, root = "apofis-a") + pinQ,
            tip = "apofis-a",
        )
        ownRootedPin( // A2Reversed
            cli(0..199) + listRow("p", source = "api_server", pinned = true, root = "apofis-a") + pinQ,
            listOf(ownListed) + listRow("p", pinned = true) + pinQ,
            tip = "p",
        )
    }

    /** Refreshes from a list of [rows]; the offered ids, and whether each is archived. */
    private suspend fun Graph.offered(vararg rows: String): Map<String, Boolean> {
        route(L0, page(rows.toList()))
        repo.refreshSessions()
        return entries(idx!!).associate { it.ref.requestSegment() to it.archived }
    }

    /** The server lists no archived chat, so the phone keeps the one it archived, until it is unarchived here or elsewhere. */
    @Test
    fun anOtherArchivedHereStaysUnderArchived() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        val both = arrayOf(listRow("o_1", title = "Backup notes"), listRow("o_2"))
        val patched = mutableListOf<String>()
        assertEquals("setup: the offers", mapOf("o_1" to false, "o_2" to false), g.offered(*both))
        val listed = entry(idx, "o_1").ref
        idx.setArchived(listed, true) { patched += it }
        val moved = entry(idx, "o_1")
        assertTrue("the archived chat kept its place or its handle", moved.archived && moved.ref !== listed && listed.lease.retired)
        assertEquals("the archived chat is gone after a refresh", mapOf("o_1" to true, "o_2" to false), g.offered(listRow("o_2")))
        assertTrue("its name or its handle did not outlive the refresh", entry(idx, "o_1").let { it.label == "Backup notes" && it.ref === moved.ref })
        idx.setArchived(moved.ref, false) { patched += it }
        val back = entry(idx, "o_1")
        assertFalse("the unarchived chat stayed under Archived", back.archived)
        assertEquals("the unarchived chat is not listed once", mapOf("o_1" to false, "o_2" to false), g.offered(*both))
        assertTrue("a page opened right after Unarchive was closed by the refresh", entry(idx, "o_1").ref === back.ref)
        assertEquals("the unarchived chat is still kept", mapOf("o_2" to false), g.offered(listRow("o_2")))
        g.offered(*both)
        idx.setArchived(entry(idx, "o_1").ref, true) { patched += it }
        assertEquals("a chat unarchived elsewhere stayed under Archived", mapOf("o_1" to false, "o_2" to false), g.offered(*both))
        assertEquals("a chat unarchived elsewhere is still kept", mapOf("o_2" to false), g.offered(listRow("o_2")))
        assertEquals("another chat was changed", listOf("o_1", "o_1", "o_1"), patched)
    }

    /** Compression gives a chat a new id and keeps its root, which is all the list says about the ids before. */
    @Test
    fun anArchivedChatThatWasCompressedElsewhereIsListedOnce() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        g.offered(listRow("o_1"))
        idx.setArchived(entry(idx, "o_1").ref, true) { }
        assertEquals("unarchived and compressed: not exactly the new id is listed", mapOf("tip_1" to false), g.offered(listRow("tip_1", root = "o_1")))
        idx.setArchived(entry(idx, "tip_1").ref, true) { }
        assertEquals("compressed again", mapOf("tip_2" to false), g.offered(listRow("tip_2", root = "o_1")))
        idx.setArchived(entry(idx, "tip_2").ref, true) { }
        assertEquals("a pinned one the server lists as archived", mapOf("tip_3" to true), g.offered(listRow("tip_3", root = "o_1", pinned = true, archived = true)))
        idx.setArchived(entry(idx, "tip_3").ref, false) { }
        assertEquals("a record outlived Unarchive", 0, g.db.archivedOtherDao().all().size)
        idx.setArchived(entry(idx, "tip_3").ref, true) { }
        assertEquals("archived again here, then unpinned elsewhere", mapOf("tip_3" to true), g.offered())
    }

    @Test
    fun aFailedArchiveLosesNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        val both = arrayOf(listRow("o_1"), listRow("o_2"))
        g.offered(*both)
        val ref = entry(idx, "o_1").ref
        suspend fun failure(answer: ApiError?): Throwable? = runCatching { idx.setArchived(ref, true) { answer?.let { throw it } } }.exceptionOrNull()
        assertTrue("setup: no failure", failure(ApiError.Unavailable(null)) is ApiError.Unavailable)
        assertTrue("a chat moved although the server did not answer", entry(idx, "o_1").let { !it.archived && it.ref === ref })
        assertEquals("a chat the server still lists became archived", mapOf("o_1" to false, "o_2" to false), g.offered(*both))
        assertEquals("a chat that was not archived is kept", mapOf("o_2" to false), g.offered(listRow("o_2")))
        assertEquals("a withdrawn chat was changed", ApiError.NotFound, failure(null))
        g.offered(*both)
        val gone = runCatching { idx.setArchived(entry(idx, "o_1").ref, true) { throw ApiError.NotFound } }.exceptionOrNull()
        assertEquals("a deleted chat gave another failure", ApiError.NotFound, gone)
        assertEquals("a deleted chat is still offered or kept", listOf("o_2") to mapOf("o_2" to false), idsOf(entries(idx)) to g.offered(listRow("o_2")))
    }

    /** An own row claiming [lineage], apofis-c, committed raw. */
    private fun Graph.claimRaw(lineage: String) {
        // One raw write through the open helper commits outside Room's own transactions: no invalidation refresh starts.
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO SessionEntity ([key], currentId, lineageIds, title, pinned, archived, startedAt, lastActiveAt, " +
                "messageCount, preview, stale, existsOnServer, hidden, createStarted) " +
                "VALUES ('apofis-c', 'apofis-c', '$lineage', NULL, 0, 0, 1.0, NULL, 0, NULL, 0, 0, 0, 0)",
        )
    }

    /** The handle of [id] in [latest]'s value, or a later one's, waited for up to 10 s of real time. */
    private suspend fun handleIn(latest: MutableStateFlow<List<OtherEntry>>, id: String): OtherRef =
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { latest.first { l -> l.any { it.ref.requestSegment() == id } } } }
            ?.single { it.ref.requestSegment() == id }?.ref ?: throw AssertionError("setup: the collector never held the offer")

    /**
     * A refresh offers o_1 on a traced graph; a host and a collector of the latest drawer value attached, each marked, and the
     * first own-claims read of each ended; then an own row claiming [lineage] committed raw. No own-claims read may begin
     * after that write, through [then]'s last observation.
     */
    private fun parkedClaim(lineage: String, then: suspend (OtherIndex, OtherRef) -> Unit) = runBlocking<Unit> {
        val trace = QueryTrace()
        val g = graphs.graph(trace = trace)
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        val host = launch(trace.mark(HOST), start = CoroutineStart.UNDISPATCHED) { idx.host(MutableStateFlow(true)) }
        val collector = launch(trace.mark(DRAWER), start = CoroutineStart.UNDISPATCHED) { idx.shown(flowOf(true)).collect { latest.value = it } }
        withCleanup({
            // The handle as the collector holds it: entry() would attach and detach a third host.
            val ref = handleIn(latest, "o_1")
            assertTrue("setup: the offer was not admitted before the claim", answered(idx, ref))
            assertTrue("setup: the collector never held the offer", latest.value.any { it.ref === ref })
            val readsBefore = trace.afterFirstReads(HOST, DRAWER)
            // Both hosts return to this event loop. Order their initial applications after the worker barrier.
            val applied = launch { }
            assertTrue("setup: the initial samples did not settle", joinWithin10s(applied))
            assertEquals("setup: an extra sample ran before the write", readsBefore, trace.ownReads.get())
            g.claimRaw(lineage)
            quiet300ms()
            assertTrue("setup: the notification was parked", latest.value.any { it.ref === ref } && !ref.lease.retired)
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, trace.ownReads.get())
            val observed = withTimeoutOrNull(10_000) { runCatching { then(idx, ref) } }
                ?: throw AssertionError("setup: the parked question timed out")
            observed.getOrThrow()
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, trace.ownReads.get())
        }) {
            withCleanup({ stop(collector, "the collector") }) { stop(host, "the host") }
        }
    }

    @Test
    fun aClaimCommittedBeforeTheTapIsDeniedWithItsNotificationParked() = parkedClaim("o_1") { idx, ref ->
        assertFalse("a claim committed before the tap was admitted", idx.admission.confirm(ref, ref.lease))
        assertTrue("the denied offer kept its lease", ref.lease.retired)
    }

    @Test
    fun aDisjointCommitStillAdmits() = parkedClaim("x_9") { idx, ref ->
        assertTrue("a disjoint own row denied an Other", idx.admission.confirm(ref, ref.lease))
    }

    @Test
    fun aLaterCleanSampleCannotReinstateAnOffer() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val drawer = ShownRecord(this, idx)
        withCleanup({
            val (ref, ref2) = drawer.bothOffered()
            g.db.sessionDao().upsert(localRow("apofis-c1", "o_1"))
            assertTrue(
                "setup: the claimed o_1 did not leave the drawer",
                drawer.await { l -> idsOf(l) == listOf("o_2") && l.single().ref === ref2 } != null,
            )
            g.route(L0, page(listOf(listRow("o_1"), listRow("o_2", title = "Renamed"))))
            g.repo.refreshSessions()
            val refreshed = drawer.await { l -> l.map { it.ref.requestSegment() to it.label } == listOf("o_2" to "Renamed") }
            assertTrue("setup: the second refresh did not veto o_1 by its own claim", refreshed != null)
            assertSame("setup: the second refresh did not keep o_2's handle", ref2, refreshed!!.single().ref)
            g.db.sessionDao().delete("apofis-c1")
            g.db.sessionDao().upsert(localRow("apofis-c2", "o_2"))
            assertTrue(
                "setup: the claimed o_2 did not leave the drawer",
                drawer.await { l -> "o_2" !in idsOf(l) && l.none { it.ref === ref2 } } != null,
            )
            assertFalse(
                "a later clean sample reinstated an offer",
                drawer.history.dropWhile { "o_1" in idsOf(it) }.any { "o_1" in idsOf(it) },
            )
            assertFalse("a later clean sample reinstated an offer", answered(idx, ref))
            g.repo.refreshSessions()
            assertNotSame("a retired lease came back", ref, entry(idx, "o_1").ref)
        }) { stop(drawer.job, "the drawer") }
    }

    @Test
    fun aKnownLossWithdrawsEveryOfferUntilAFreshRefresh() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        g.route(L0, page(listOf(listRow("o_1"))))
        val online = MutableStateFlow(true)
        val host = attachHost(idx, online)
        withCleanup({
            g.repo.refreshSessions()
            val ref = entry(idx, "o_1").ref
            online.value = false
            // The publication changes after the lease is retired, in the same section of the index.
            assertTrue("an Other was offered after a known loss", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("an Other was offered after a known loss", ref.lease.retired)
            assertTrue("an Other was offered after a known loss", within10s { idx.shown(flowOf(true)).first { it.isEmpty() } })
            online.value = true
            quiet300ms()
            assertEquals("a reconnect restored Others without a refresh", emptyList<OtherEntry>(), entries(idx))
            g.repo.refreshSessions()
            assertNotSame("a refresh begun after the loss kept the old handle", ref, entry(idx, "o_1").ref)
        }) { stop(host, "the host") }
    }

    @Test
    fun aRefreshBegunBeforeALossPublishesNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        val hold = Hold()
        val held = hold.answer { jsonResponse(page(listOf(listRow("o_1")))) }
        val calls = AtomicInteger()
        g.routes[L0] = { request -> if (calls.incrementAndGet() == 1) jsonResponse(page(listOf(listRow("o_1")))) else held(request) }
        val online = MutableStateFlow(true)
        val host = attachHost(idx, online)
        var second: Job? = null
        var refresh: Job? = null
        withCleanup({
            g.repo.refreshSessions()
            val ref = entry(idx, "o_1").ref
            val failure = AtomicReference<Throwable?>(null)
            val begun = launch(Dispatchers.Default) {
                try {
                    g.repo.refreshSessions()
                } catch (e: Throwable) {
                    failure.set(e)
                    throw e
                }
            }
            refresh = begun
            assertTrue("setup: refresh 2 never asked for its page", hold.awaitEntered())
            online.value = false
            assertTrue("setup: the loss was not observed", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("setup: the loss was not observed", ref.lease.retired)
            online.value = true
            second = attachHost(idx, flowOf(true)) // applies true before it returns: the sample is online at the publication
            hold.release()
            assertTrue("setup: refresh 2 did not end", joinWithin10s(begun))
            assertNull("the refresh begun before the loss failed", failure.get())
            assertEquals("a refresh begun before the loss published", emptyList<OtherEntry>(), entries(idx))
        }) {
            hold.release()
            refresh?.let { stop(it, "refresh 2") }
            second?.let { stop(it, "the second host") }
            stop(host, "the host")
            hold.assertFinished()
        }
    }

    @Test
    fun noHostMeansNoAdmission() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val ref = entry(idx, "o_1").ref
        assertFalse("setup: the offer's lease was retired", ref.lease.retired)
        assertFalse("a question was answered without a host", idx.admission.confirm(ref, ref.lease))
    }

    /** A refresh offers o_1 and o_2; the next refresh lists o_2 only. The graph, o_1's handle and o_2's. */
    private suspend fun handoffGraph(): Triple<Graph, OtherRef, OtherRef> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val ref = entry(idx, "o_1").ref
        val ref2 = entry(idx, "o_2").ref
        g.route(L0, page(listOf(listRow("o_2"))))
        return Triple(g, ref, ref2)
    }

    @Test
    fun aRetirementBeforeTheCommitLetsNothingThrough() = runBlocking<Unit> {
        val (g, ref, _) = handoffGraph()
        val writes: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val sink = AtomicReference("SENTINEL=kept")
        val extracted = CountDownLatch(1)
        val go = CountDownLatch(1)
        val done = CountDownLatch(1)
        val goExpired = AtomicBoolean(false)
        val result = AtomicReference<Boolean?>(null)
        val worker = TestThread("effect") {
            val excerpt = "o_1 excerpt" // the extraction
            extracted.countDown()
            if (!go.await(10, SECONDS)) goExpired.set(true)
            result.set(
                ref.lease.commit({ true }) {
                    sink.set(excerpt)
                    writes.add(excerpt)
                },
            )
            done.countDown()
        }
        withCleanup({
            assertTrue("setup: the effect never extracted", extracted.await(10, SECONDS))
            g.repo.refreshSessions()
            assertTrue("setup: the refresh did not retire the lease", ref.lease.retired)
            go.countDown()
            assertTrue("setup: the effect never finished", done.await(10, SECONDS))
            assertEquals(
                "a handoff paused after extraction wrote after the retirement",
                "SENTINEL=kept" to emptyList<String>(),
                sink.get() to writes.toList(),
            )
            assertEquals("a refused commit reported a handoff", false, result.get())
        }) {
            go.countDown()
            joinAll(listOf(worker))
            assertFalse("setup: the effect's wait timed out", goExpired.get())
        }
    }

    @Test
    fun anAdmittedHandoffEndsBeforeTheRefreshThatRetiresItReturns() = runBlocking<Unit> {
        val (g, ref, _) = handoffGraph()
        val idx = g.idx!!
        val h = HeldHandoff(ref.lease)
        val threads = mutableListOf(h.worker)
        withCleanup({
            assertTrue("setup: the effect never entered its section", h.inside.await(10, SECONDS))
            val refresher = TestThread("refresher") {
                runBlocking { g.repo.refreshSessions() }
                h.events.add("returned")
            }
            threads.add(refresher)
            // The publication changes after the lease is retired, in the same section of the index.
            assertTrue("setup: the refresh did not withdraw the offer", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("setup: the lease was not retired", ref.lease.retired)
            h.beforeObservation()
            refresher.thread.join(300)
            h.afterObservation()
            assertTrue("a refresh returned while an admitted handoff was in its section", refresher.thread.isAlive)
            val probe = LockProbe { runBlocking { withRepositoryLock { } } }
            threads.add(probe.worker)
            assertTrue("the repository lock was held while a retirement waited for a handoff", probe.observe(h))
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
            assertEquals("the admitted handoff did not complete", true to listOf("o_1 excerpt"), h.result.get() to h.writes.toList())
            assertEquals("the retirement returned before the admitted handoff", listOf("handoff", "returned"), h.events.toList())
            assertEquals(
                "a handoff entered after the retirement",
                false to listOf("o_1 excerpt"),
                ref.lease.commit({ true }) { h.writes.add("late") } to h.writes.toList(),
            )
        }) {
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
        }
    }

    @Test
    fun anAdmittedHandoffEndsBeforeCloseReturns() = runBlocking<Unit> {
        val (g, ref, _) = handoffGraph()
        val idx = g.idx!!
        val h = HeldHandoff(ref.lease)
        val threads = mutableListOf(h.worker)
        withCleanup({
            assertTrue("setup: the effect never entered its section", h.inside.await(10, SECONDS))
            val closer = TestThread("closer") {
                idx.close()
                h.events.add("returned")
            }
            threads.add(closer)
            assertTrue("setup: close did not withdraw the offer", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("setup: the lease was not retired", ref.lease.retired)
            h.beforeObservation()
            closer.thread.join(300)
            h.afterObservation()
            assertTrue("close returned while an admitted handoff was in its section", closer.thread.isAlive)
            val probe = LockProbe { idx.begin() }
            threads.add(probe.worker)
            assertTrue("the index guard was held while a retirement waited for a handoff", probe.observe(h))
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
            assertEquals("the admitted handoff did not complete", true to listOf("o_1 excerpt"), h.result.get() to h.writes.toList())
            assertEquals("close returned before the admitted handoff", listOf("handoff", "returned"), h.events.toList())
            assertEquals(
                "a handoff entered after the retirement",
                false to listOf("o_1 excerpt"),
                ref.lease.commit({ true }) { h.writes.add("late") } to h.writes.toList(),
            )
        }) {
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
        }
    }

    @Test
    fun closeDrainsAnOfferAlreadyWithdrawnByARefresh() = runBlocking<Unit> {
        val (g, ref, ref2) = handoffGraph()
        val idx = g.idx!!
        val h = HeldHandoff(ref.lease)
        val closeReturned = CountDownLatch(1)
        val threads = mutableListOf(h.worker)
        withCleanup({
            assertTrue("setup: the effect never entered its section", h.inside.await(10, SECONDS))
            threads.add(
                TestThread("refresher") {
                    runBlocking { g.repo.refreshSessions() }
                    h.events.add("refresh returned")
                },
            )
            assertTrue("setup: the refresh did not withdraw o_1", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("setup: o_1's lease was not retired", ref.lease.retired)
            assertFalse("setup: the refresh retired the offer it kept", ref2.lease.retired)
            threads.add(
                TestThread("closer") {
                    idx.close()
                    h.events.add("close returned")
                    closeReturned.countDown()
                },
            )
            assertTrue("setup: close did not clear the publication", within10s { idx.admission.watch(ref2).first { it == null } })
            assertTrue("setup: close did not retire o_2", ref2.lease.retired)
            h.beforeObservation()
            val returnedEarly = closeReturned.await(300, MILLISECONDS)
            h.afterObservation()
            assertFalse("close returned before an earlier withdrawal's handoff ended", returnedEarly)
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
            assertEquals("the admitted handoff did not complete", true to listOf("o_1 excerpt"), h.result.get() to h.writes.toList())
            assertEquals(
                "the handoff did not end exactly once before both retirements returned",
                listOf("handoff", "refresh returned", "close returned").sorted() to "handoff",
                h.events.sorted() to h.events.first(),
            )
            assertEquals(
                "a handoff entered after the retirement",
                false to listOf("o_1 excerpt"),
                ref.lease.commit({ true }) { h.writes.add("late") } to h.writes.toList(),
            )
        }) {
            h.release()
            joinAll(threads)
            assertFalse("setup: the held handoff timed out", h.holdExpired)
        }
    }

    @Test
    fun aCallerCancelledAtThePublicationPublishesNothing() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        offerTwo(g)
        val before = entries(idx)
        assertTrue("setup: nothing was published first", before.isNotEmpty())
        val sightings = Sightings().apply { observe(listOf(listRowDto("late"))) }
        val ticket = idx.begin()
        val outcome = AtomicReference<Result<Boolean>?>(null)
        val child = launch {
            coroutineContext.job.cancel()
            outcome.set(runCatching { idx.publish(sightings, ticket, { true }, RetiredLeases()) })
        }
        assertTrue("setup: the cancelled child did not end", joinWithin10s(child))
        val result = outcome.get() ?: throw AssertionError("setup: the child never called publish")
        assertNull("the caller's own cancellation escaped the publication", result.exceptionOrNull())
        assertEquals("a cancelled caller published", false, result.getOrNull())
        assertEquals("a cancelled caller changed the publication", before, entries(idx))
    }

    @Test
    fun aQuestionHandedToACancelledHostIsDenied() = runBlocking<Unit> {
        val rig = PortRig { _, _ -> true }
        withCleanup({
            rig.live()
            val asked = rig.ask()
            val receipt = rig.receipt()
            rig.host.cancel()
            receipt.run()
            rig.hostQ.runAll()
            assertTrue("setup: the cancelled host did not end", rig.host.isCompleted)
            assertTrue("setup: the cancelled host did not join", joinWithin10s(rig.host))
            assertEquals("a question handed to a cancelled host was not denied", false, rig.answer(asked))
        }) { rig.end() }
    }

    @Test
    fun closeDeniesAQuestionHandedToAParkedHost() = runBlocking<Unit> {
        val rig = PortRig { _, _ -> true }
        var receipt: Runnable? = null
        withCleanup({
            rig.live()
            val asked = rig.ask()
            receipt = rig.receipt()
            rig.port.close()
            assertEquals("close did not deny a question handed to a parked host", false, rig.answer(asked))
        }) { withCleanup({ receipt?.run() }) { rig.end() } }
    }

    @Test
    fun closeDeniesAQuestionItsHostIsDeciding() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val rig = PortRig { _, _ -> if (calls.incrementAndGet() == 2) withContext(Dispatchers.Default) { withTimeout(10_000) { gate.await() } }; true }
        withCleanup({
            rig.live()
            val asked = rig.ask()
            rig.receipt().run()
            rig.hostQ.runAll()
            assertEquals("setup: the host did not start deciding", 2, calls.get())
            rig.port.close()
            assertEquals("close did not deny a question its host was deciding", false, rig.answer(asked))
        }) {
            gate.complete(Unit)
            rig.end()
        }
    }

    @Test
    fun aLossDeliveredAsTheLastHostLeavesDoesNotOutliveIt() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        g.route(L0, page(listOf(listRow("o_1"))))
        val hostQ = QueuedDispatcher()
        val scope = CoroutineScope(Job())
        val loss = LateLoss(early = true, late = false)
        val host = scope.launch(hostQ) { idx.host(loss) }
        withCleanup({
            hostQ.runAll()
            loss.lose.complete(Unit)
            hostQ.runAll()
            assertTrue("setup: the loss was never parked", loss.parked.await(10, SECONDS))
            host.cancel()
            hostQ.runAll() // the serving loop exits here
            assertFalse("setup: the host ended before its last connectivity delivery", host.isCompleted)
            loss.deliver()
            assertTrue("setup: the departed host did not end", hostQ.runUntilComplete(host))
            assertTrue("setup: the departed host did not join", joinWithin10s(host))
            loss.finish()
            assertTrue("setup: the parked loss was never delivered", loss.delivered.get())
            g.repo.refreshSessions() // with no host attached
            assertEquals(
                "a refresh after the last host left was refused by the loss it delivered while leaving",
                listOf("o_1"),
                idsOf(entries(idx)),
            )
            val ref = entry(idx, "o_1").ref
            assertFalse("setup: the published offer's lease was retired", ref.lease.retired)
            assertFalse("a question was answered without a serving host", answered(idx, ref))
        }) {
            scope.cancel()
            loss.deliver()
            withCleanup({
                assertTrue("setup: the departing host did not end in cleanup", hostQ.runUntilComplete(host))
            }) { loss.finish() }
        }
    }

    @Test
    fun aLateOnlineValueOfTheLastHostAdmitsNothingLater() = runBlocking<Unit> {
        val g = graphs.graph()
        val idx = g.idx!!
        g.route(L0, page(listOf(listRow("o_1"))))
        g.repo.refreshSessions()
        // Taken before the departing host starts: a later entry would attach and detach a host of its own, whose last-host
        // reset could hide the departed host's value.
        val ref = entry(idx, "o_1").ref
        val hostQ = QueuedDispatcher()
        val scope = CoroutineScope(Job())
        val late = LateLoss(early = null, late = true)
        val host = scope.launch(hostQ) { idx.host(late) }
        withCleanup({
            hostQ.runAll()
            late.lose.complete(Unit)
            hostQ.runAll()
            assertTrue("setup: the late value was never parked", late.parked.await(10, SECONDS))
            host.cancel()
            hostQ.runAll() // the serving loop exits here
            assertFalse("setup: the host ended before its last connectivity delivery", host.isCompleted)
            late.deliver()
            assertTrue("setup: the departed host did not end", hostQ.runUntilComplete(host))
            assertTrue("setup: the departed host did not join", joinWithin10s(host))
            late.finish()
            assertTrue("setup: the parked value was never delivered", late.delivered.get())
            assertFalse("setup: the published offer's lease was retired", ref.lease.retired)
            val silent = attachHost(idx, MutableSharedFlow()) // a host whose connectivity never emits
            withCleanup({
                assertTrue("setup: the silent host did not start", silent.isActive)
                assertFalse("a connectivity value delivered as the last host left admitted a later question", answered(idx, ref))
            }) { stop(silent, "the silent host") }
        }) {
            scope.cancel()
            late.deliver()
            withCleanup({
                assertTrue("setup: the departing host did not end in cleanup", hostQ.runUntilComplete(host))
            }) { late.finish() }
        }
    }

    @Test
    fun aDelayedFirstSampleHoldsBackTheParkedClaim() = runBlocking<Unit> {
        val trace = QueryTrace()
        val g = graphs.graph(trace = trace)
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val latest = MutableStateFlow<List<OtherEntry>>(emptyList())
        // Both started only once the write is waiting: their first own-claims reads are delayed on purpose.
        val host = launch(Dispatchers.Default + trace.mark(HOST), start = CoroutineStart.LAZY) { idx.host(MutableStateFlow(true)) }
        val collector = launch(Dispatchers.Default + trace.mark(DRAWER), start = CoroutineStart.LAZY) { idx.shown(flowOf(true)).collect { latest.value = it } }
        val waiting = CountDownLatch(1)
        val write = async(Dispatchers.Default) {
            val readsBefore = trace.afterFirstReads(HOST, DRAWER, waiting = waiting)
            g.claimRaw("o_1")
            readsBefore
        }
        withCleanup({
            assertTrue("setup: the write did not reach the first sample wait", withContext(Dispatchers.IO) { waiting.await(10, SECONDS) })
            val rows = dump(g.db)
            host.start()
            assertTrue("setup: the host never read the own claims", within10s { trace.firstRead(HOST).await() })
            trace.queuedReads() // the callback has finished signalling, even if it signalled the wrong host too
            assertFalse("the host released the collector's first sample signal", trace.firstRead(DRAWER).isCompleted)
            quiet300ms()
            assertFalse("the raw write ran before the collector's first sample", write.isCompleted)
            assertEquals("the raw write ran before the collector's first sample", rows, dump(g.db))
            collector.start()
            var readsBefore = -1
            assertTrue("setup: the write behind the first samples never ran", within10s { readsBefore = write.await() })
            val ref = handleIn(latest, "o_1")
            quiet300ms()
            assertTrue("a delayed first sample read the raw write", latest.value.any { it.ref === ref } && !ref.lease.retired)
            assertEquals("setup: an own-claims read ran after the raw write", readsBefore, trace.ownReads.get())
            assertTrue("the raw write did not commit", dump(g.db).getValue("SessionEntity").any { "key=apofis-c" in it })
            assertEquals("a read off the query thread was counted", readsBefore, trace.ownReads.get())
        }) {
            withCleanup({ stop(write, "the pending write") }) { withCleanup({ stop(collector, "the collector") }) { stop(host, "the host") } }
        }
    }

    @Test
    fun anOwnClaimsReadAfterTheParkedClaimIsCounted() = runBlocking<Unit> {
        val trace = QueryTrace()
        val g = graphs.graph(trace = trace)
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val ref = withContext(trace.mark(TEMPORARY)) { entry(idx, "o_1") }.ref
        val temporary = trace.reads(TEMPORARY)
        val readsBefore = trace.queuedReads()
        g.claimRaw("o_1")
        // Attached only after the write: its first own-claims read comes after it, as a late sample would.
        val host = launch(Dispatchers.Default + trace.mark(HOST), start = CoroutineStart.UNDISPATCHED) { idx.host(MutableStateFlow(true)) }
        withCleanup({
            val traced = trace.afterFirstReads(HOST)
            assertTrue("setup: the late first sample did not withdraw the claimed offer", within10s { idx.admission.watch(ref).first { it == null } })
            assertTrue("setup: the late sample left the lease live", ref.lease.retired)
            assertTrue("an own-claims read after the raw write was not counted", traced > readsBefore)
            assertEquals("setup: the temporary host read after it returned", temporary, trace.reads(TEMPORARY))
        }) { stop(host, "the host") }
    }

    /** Lists [rows] while a question is held: a real refresh, on the worker the held decision does not occupy. */
    private suspend fun Held.refresh(vararg rows: String) =
        assertTrue("setup: a refresh did not end while a question was held", within10s { listOnly(g, *rows) })

    /** Lists [row] as the only Other while a question is held: the refresh must keep o_1's handle and lease. */
    private suspend fun Held.republish(row: String) {
        refresh(row)
        assertSame("setup: the refresh did not keep o_1's handle", ref, idx.admission.watch(ref).first()?.ref)
        assertFalse("setup: the refresh retired o_1's lease", ref.lease.retired)
    }

    /**
     * A refresh offers o_1 (one id: one statement per decision read) on a traced graph; one marked host runs on a queue only
     * this test drives, and its first own-claims sample has applied. One question about o_1 is taken by that host: for each
     * of its first [held] passes the host suspends before the query is submitted to the worker. After the worker marker
     * the decision stays queued until [during] returns. [then] gets the answer and statement count.
     * No sample of the held host may begin from the first held read through [then]'s last
     * observation.
     */
    private fun heldQuestion(
        held: Int,
        during: suspend Held.(n: Int) -> Unit,
        then: suspend Held.(allowed: Boolean, reads: Int) -> Unit,
    ) = runBlocking<Unit> {
        val trace = QueryTrace()
        val g = graphs.graph(trace = trace)
        val idx = g.idx!!
        listOnly(g, listRow("o_1"))
        val ref = withContext(trace.mark(TEMPORARY)) { entry(idx, "o_1") }.ref // before the host attaches; its temporary host is marked, so a later read of it is counted
        val hostQ = QueuedDispatcher()
        val scope = CoroutineScope(Job())
        val host = scope.launch(hostQ + trace.mark(HOST)) { idx.host(MutableStateFlow(true)) }
        withCleanup({
            assertTrue("setup: the host never read the own claims", hostQ.runUntilComplete(trace.firstRead(HOST)))
            trace.queuedReads()
            hostQ.runAll() // the first sample applies
            val temporary = trace.reads(TEMPORARY)
            assertFalse("setup: the first sample retired the offer", ref.lease.retired)
            val h = Held(g, trace, ref, hostQ)
            val start = trace.decisions.get()
            val samples = trace.reads(HOST)
            val question = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                idx.admission.confirm(ref, ref.lease)
            }
            for (n in 1..held) {
                val read = trace.decision(start + n)
                assertFalse("setup: the decision read already began", read.isCompleted)
                val began = System.nanoTime()
                val submitted = trace.submitAfter { hostQ.runAll() }
                if (n > 1 && submitted == 0) {
                    assertTrue("setup: no recheck and no reply", joinWithin10s(question))
                    assertFalse("setup: the question granted without a recheck", question.await())
                    assertTrue("a replaced claim was not read again", read.isCompleted)
                }
                assertEquals("setup: expected one query from the host", 1, submitted)
                val finished = withTimeoutOrNull(10_000) {
                    trace.queuedReads()
                    assertTrue("setup: the question never read the own claims", read.isCompleted)
                    assertEquals("setup: unexpected decision statement count", start + n, trace.decisions.get())
                    assertFalse("setup: a held question was answered", question.isCompleted)
                    h.during(n)
                    true
                }
                assertTrue("setup: the held read timed out", finished == true && System.nanoTime() - began < SECONDS.toNanos(10))
            }
            hostQ.runAll() // resume even if close has already answered the caller
            assertTrue("setup: the held question was never answered", hostQ.runUntilComplete(question))
            val allowed = question.await()
            assertEquals("setup: the host sampled while a question was held", samples, trace.reads(HOST))
            assertEquals("setup: the temporary host read after it returned", temporary, trace.reads(TEMPORARY))
            h.then(allowed, trace.decisions.get() - start)
            assertEquals("setup: the host sampled while a question was held", samples, trace.reads(HOST))
            assertEquals("setup: the temporary host read after it returned", temporary, trace.reads(TEMPORARY))
        }) {
            scope.cancel()
            assertTrue("setup: the host did not end", hostQ.runUntilComplete(host))
        }
    }

    @Test
    fun aHeldQuestionWithoutARefreshIsAdmitted() = heldQuestion(1, during = {}) { allowed, reads ->
        assertTrue("a held question without a refresh was denied", allowed)
        assertEquals("a question read the own claims again without a refresh", 1, reads)
    }

    @Test
    fun anUnchangedRefreshDuringAQuestionKeepsItAdmitted() = heldQuestion(1, during = { republish(listRow("o_1")) }) { allowed, reads ->
        assertTrue("an unchanged refresh during a question denied a live offer", allowed)
        assertEquals("a question admitted across a refresh did not read the own claims again", 2, reads)
        assertFalse("an unchanged refresh during a question retired the lease", ref.lease.retired)
    }

    @Test
    fun aMetadataOnlyRefreshDuringAQuestionKeepsItAdmitted() = heldQuestion(1, during = {
        republish(listRow("o_1", title = "Renamed", pinned = true, messages = 7, lastActive = 9.0))
        assertEquals("setup: the refresh did not show the new label", "Renamed", idx.admission.watch(ref).first()?.label)
    }) { allowed, reads ->
        assertTrue("a metadata-only refresh during a question denied a live offer", allowed)
        assertEquals("a question admitted across a refresh did not read the own claims again", 2, reads)
        assertEquals("a metadata-only refresh during a question lost its label", "Renamed", idx.admission.watch(ref).first()?.label)
    }

    @Test
    fun aQuestionRepublishedAtTwoReadsIsAdmitted() = heldQuestion(2, during = { republish(listRow("o_1")) }) { allowed, reads ->
        assertTrue("a question republished at two reads was not admitted", allowed)
        assertEquals("a question republished at two reads did not read three times", 3, reads)
    }

    @Test
    fun aQuestionRepublishedAtEveryReadIsDenied() = heldQuestion(3, during = { republish(listRow("o_1")) }) { allowed, reads ->
        assertFalse("a question republished at every read was admitted", allowed)
        assertEquals("a question republished at every read did not stop at three reads", 3, reads)
        assertFalse("a question denied at its last read retired the lease", ref.lease.retired)
        assertTrue("an offer denied at its last read was not admitted again", ask())
    }

    @Test
    fun anOwnClaimCommittedWhileAQuestionIsHeldIsDenied() {
        var total = -1
        heldQuestion(1, during = {
            republish(listRow("o_1"))
            total = trace.queuedReads() // order the worker tasks already queued before the write
            g.claimRaw("o_1")
            assertFalse("setup: the claim was sampled before the answer", ref.lease.retired)
        }) { allowed, reads ->
            assertFalse("an own claim committed while a question was held was admitted", allowed)
            assertTrue("the claim the recheck found kept its lease", ref.lease.retired)
            assertEquals("an own claim committed while a question was held was not read again", 2, reads)
            assertNull("the claimed offer stayed published", idx.admission.watch(ref).first())
            assertEquals("setup: an own-claims read ran after the raw write", total, trace.ownReads.get())
        }
    }

    @Test
    fun anIncompatibleIdentityDuringAQuestionIsDenied() = heldQuestion(1, during = { refresh(listRow("o_1", source = "tui")) }) { allowed, reads ->
        assertFalse("a question held across an incompatible identity was admitted", allowed)
        assertEquals("a question held across an incompatible identity read the own claims again", 1, reads)
        assertTrue("an incompatible offer during a question kept its lease", ref.lease.retired)
        assertNull("an incompatible offer during a question kept its handle", idx.admission.watch(ref).first())
    }

    @Test
    fun anAddedAliasDuringAQuestionIsDenied() = heldQuestion(1, during = { refresh(listRow("o_1", lineage = listOf("o_9"))) }) { allowed, reads ->
        assertFalse("a question held across a changed id set was admitted", allowed)
        assertEquals("a question held across a changed id set read the own claims again", 1, reads)
        assertTrue("an offer with another id set during a question kept its lease", ref.lease.retired)
    }

    @Test
    fun anOmissionAndReofferDuringAQuestionIsDenied() = heldQuestion(1, during = {
        refresh()
        assertTrue("setup: the omitting refresh left o_1's lease live", ref.lease.retired)
        refresh(listRow("o_1"))
    }) { allowed, reads ->
        assertFalse("a question held across an omission and a reoffer was admitted", allowed)
        assertEquals("a question held across an omission and a reoffer read the own claims again", 1, reads)
        assertNull("a reoffer during a question revived the old handle", idx.admission.watch(ref).first())
    }

    @Test
    fun aLossDuringTheRecheckIsDenied() = heldQuestion(2, during = { n ->
        if (n == 1) {
            republish(listRow("o_1"))
        } else {
            // A second host delivers the loss at once: the held host's own connectivity would queue behind its decision.
            coroutineScope { stop(attachHost(idx, flowOf(false)), "the losing host") }
            assertTrue("setup: the loss left o_1's lease live", ref.lease.retired)
        }
    }) { allowed, _ ->
        assertFalse("a question held across a loss was admitted", allowed)
    }

    @Test
    fun aCloseDuringTheRecheckIsDenied() = heldQuestion(2, during = { n ->
        if (n == 1) {
            republish(listRow("o_1"))
        } else {
            idx.close()
            assertTrue("setup: close left o_1's lease live", ref.lease.retired)
        }
    }) { allowed, _ ->
        assertFalse("a question held across a close was admitted", allowed)
    }
}

/** A dispatcher that runs nothing by itself: each task waits until the test runs it on the test's own thread. */
private class QueuedDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    /** The next queued task, taken out and not run; waited for up to 10 s of real time; null on timeout. */
    fun awaitTask(): Runnable? = queue.poll(10, SECONDS)

    fun runAll() {
        val end = System.nanoTime() + SECONDS.toNanos(2)
        repeat(10_000) {
            val task = queue.poll() ?: return
            assertTrue("setup: the queue did not drain in time", end - System.nanoTime() > 0)
            task.run()
        }
        throw AssertionError("setup: the queue did not drain")
    }

    fun runUntilComplete(job: Job, seconds: Long = 10L): Boolean {
        val end = System.nanoTime() + SECONDS.toNanos(seconds)
        repeat((seconds * 20).toInt()) {
            if (job.isCompleted) return true
            val left = end - System.nanoTime()
            if (left <= 0) return false
            queue.poll(minOf(left, MILLISECONDS.toNanos(50)), NANOSECONDS)?.run()
        }
        return job.isCompleted
    }
}

/** A question port with one host on [hostQ] that answers by [decide], its callers on [callerQ]; nothing runs unless the test runs it. */
private class PortRig(decide: suspend (OtherRef, OtherLease) -> Boolean) {
    val hostQ = QueuedDispatcher()
    val callerQ = QueuedDispatcher()
    val scope = CoroutineScope(Job())
    val port = OtherAdmission(MutableStateFlow<OtherPublication?>(null))
    val lease = OtherLease(Any())
    val ref = OtherRef("o_1", lease, otherKey("o_1"))
    val host: Job = scope.launch(hostQ) { port.serve(decide) }

    init {
        hostQ.runAll() // the host now waits for its first question
    }

    /** A question, run until its caller waits for the answer; the host's receipt of it is queued, not run. */
    fun ask(): Deferred<Boolean> = scope.async(callerQ) { port.confirm(ref, lease) }.also {
        callerQ.runAll()
        assertTrue("setup: the caller was not waiting for a reply", it.isActive)
    }

    /** The host's receipt of the latest question: the queued task that resumes the host. */
    fun receipt(): Runnable = hostQ.awaitTask() ?: throw AssertionError("setup: the host never took a question")

    /** A missing answer is a failed assertion, never a denial. */
    suspend fun answer(asked: Deferred<Boolean>): Boolean? =
        if (callerQ.runUntilComplete(asked, 1L)) asked.await() else null

    /** The positive control: a question taken and answered by a live host. */
    suspend fun live() {
        val asked = ask()
        receipt().run()
        hostQ.runAll()
        assertEquals("setup: a live host did not answer a question handed to it", true, answer(asked))
    }

    /** Ends whatever still runs, by cancellation, and runs what that queues. */
    fun end() {
        scope.cancel()
        port.close()
        assertTrue("setup: the port host did not end", hostQ.runUntilComplete(host))
        callerQ.runAll()
        assertTrue("setup: the port workers did not end", scope.coroutineContext.job.isCompleted)
    }
}

private class LateLoss(private val early: Boolean?, private val late: Boolean) : Flow<Boolean> {
    val lose = CompletableDeferred<Unit>()
    val parked = CountDownLatch(1)
    val delivered = AtomicBoolean(false)
    private val release = CountDownLatch(1)
    private val expired = AtomicBoolean(false)
    private var relay: TestThread? = null

    override suspend fun collect(collector: FlowCollector<Boolean>) {
        early?.let { collector.emit(it) }
        lose.await()
        suspendCoroutine<Unit> { continuation ->
            relay = TestThread("delivery") {
                try {
                    if (!release.await(10, SECONDS)) expired.set(true)
                } finally {
                    continuation.resume(Unit)
                }
            }
            parked.countDown()
        }
        collector.emit(late)
        delivered.set(true)
    }

    fun deliver() = release.countDown()

    fun finish() {
        relay?.let { joinAll(listOf(it)) }
        assertFalse("setup: the delivery hold expired", expired.get())
    }
}

/** One drawer subscription of [idx] (it attaches its own host), kept for the whole test: every value it received, in order. */
private class ShownRecord(scope: CoroutineScope, idx: OtherIndex) {
    val history = CopyOnWriteArrayList<List<OtherEntry>>()
    private val latest = MutableStateFlow<List<OtherEntry>?>(null)
    val job: Job = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        idx.shown(flowOf(true)).collect {
            history.add(it)
            latest.value = it
        }
    }

    /** The latest received value, or a later one, that satisfies [p]; waited for up to 10 s of real time; null on timeout. */
    suspend fun await(p: (List<OtherEntry>) -> Boolean): List<OtherEntry>? =
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { latest.first { it != null && p(it) } } }

    /** The handles of o_1 and o_2 in a received value that shows both. */
    suspend fun bothOffered(): Pair<OtherRef, OtherRef> {
        val l = await { idsOf(it).containsAll(listOf("o_1", "o_2")) } ?: throw AssertionError("setup: the drawer never showed o_1 and o_2")
        return l.single { it.ref.requestSegment() == "o_1" }.ref to l.single { it.ref.requestSegment() == "o_2" }.ref
    }
}

private suspend fun answered(idx: OtherIndex, ref: OtherRef): Boolean =
    withContext(Dispatchers.Default) {
        withTimeoutOrNull(10_000) { idx.admission.confirm(ref, ref.lease) }
    } ?: throw AssertionError("setup: the question timed out")

/** The marks of a traced graph's hosts, also the names in its setup messages. */
private const val HOST = "host"
private const val DRAWER = "collector's host"
private const val TEMPORARY = "temporary host"

/**
 * One worker thread for both Room executors of a graph, one task at a time in the order queued, and a synchronous query
 * callback: each own-claims read (SELECT * FROM SessionEntity) begun on the worker is counted, in all and per marked host,
 * and each marked host's first one is signalled; each decision read (findByAnyId) a marked host begins there is numbered
 * and signalled. Direct open-helper operations run on their callers and are not counted.
 */
internal class QueryTrace {
    @Volatile private var worker: Thread? = null
    private val queries = ThreadPoolExecutor(1, 1, 0L, MILLISECONDS, LinkedBlockingQueue<Runnable>()) { task ->
        Thread(task, "graph-queries").apply { isDaemon = true }.also { worker = it }
    }
    private val mark = ThreadLocal<String?>()
    private val first = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val marked = ConcurrentHashMap<String, AtomicInteger>()
    private val begun = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    private val pendingQueries = ThreadLocal<MutableList<Runnable>>()

    /** Let this turn suspend before any query it submits can finish and return inline. */
    fun submitAfter(turn: () -> Unit): Int {
        val batch = mutableListOf<Runnable>()
        check(pendingQueries.get() == null)
        pendingQueries.set(batch)
        try {
            turn()
        } finally {
            pendingQueries.remove()
            for (task in batch) queries.execute(task)
        }
        return batch.size
    }

    /** Own-claims reads begun on the worker, whoever asked. */
    val ownReads = AtomicInteger()

    /** Decision reads begun on the worker by a marked host. */
    val decisions = AtomicInteger()

    fun install(builder: RoomDatabase.Builder<AppDatabase>) {
        builder.setQueryExecutor(Executor { task ->
            val batch = pendingQueries.get()
            if (batch == null) queries.execute(task) else batch.add(task)
        })
            .setTransactionExecutor(queries)
            .setQueryCallback(Executor { it.run() }.asCoroutineDispatcher(), RoomDatabase.QueryCallback { sql, _ ->
                // Called on the thread that runs the statement, just before it. Thread objects: debugging renames threads.
                val onWorker = Thread.currentThread() === worker
                val host = mark.get()
                if (onWorker && sql.trim() == "SELECT * FROM SessionEntity") {
                    ownReads.incrementAndGet()
                    if (host != null) {
                        marked.getValue(host).incrementAndGet()
                        first.getValue(host).complete(Unit)
                    }
                } else if (onWorker && host != null && "instr(',' || lineageIds || ','" in sql) {
                    decision(decisions.incrementAndGet()).complete(Unit)
                }
            })
    }

    /** The mark of one host's coroutines: carried down to the worker, where that host's reads are told apart. */
    fun mark(host: String): CoroutineContext {
        first.putIfAbsent(host, CompletableDeferred())
        marked.putIfAbsent(host, AtomicInteger())
        return mark.asContextElement(host)
    }

    /** Complete once [host] has begun its first own-claims read on the worker. */
    fun firstRead(host: String): CompletableDeferred<Unit> = first.getValue(host)

    /** Own-claims reads [host] began on the worker. */
    fun reads(host: String): Int = marked.getValue(host).get()

    /** Complete once the [n]th decision read of a marked host, counted from 1, has begun on the worker. */
    fun decision(n: Int): CompletableDeferred<Unit> = begun.computeIfAbsent(n) { CompletableDeferred() }

    /** Runs one task on the worker behind every task queued there so far; returns the own-claims reads counted inside it. */
    suspend fun queuedReads(): Int {
        val behind = queries.submit(Callable { ownReads.get() })
        return withContext(Dispatchers.IO) {
            try {
                behind.get(10, SECONDS)
            } catch (e: TimeoutException) {
                throw AssertionError("setup: the query thread did not drain", e)
            }
        }
    }

    /**
     * Waits up to 10 s of real time for each of [hosts] to begin its first own-claims read on the worker, then [queuedReads]:
     * those reads have ended, and so has every task queued before them.
     */
    suspend fun afterFirstReads(vararg hosts: String, waiting: CountDownLatch? = null): Int {
        waiting?.countDown()
        for (host in hosts) {
            val started = withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { firstRead(host).await() } } != null
            assertTrue("setup: the $host never read the own claims", started)
        }
        return queuedReads()
    }

    fun close() = queries.shutdown()
}

/** What the steps of a held question see: its graph and trace, o_1's handle and the queue its one host runs on. */
private class Held(val g: Graph, val trace: QueryTrace, val ref: OtherRef, private val hostQ: QueuedDispatcher) {
    val idx: OtherIndex get() = g.idx!!

    /** A further question about o_1, taken and answered by that host while the test runs its queue. */
    suspend fun ask(): Boolean = coroutineScope {
        val asked = async(Dispatchers.Default) { idx.admission.confirm(ref, ref.lease) }
        assertTrue("setup: a further question was not answered", hostQ.runUntilComplete(asked))
        asked.await()
    }
}
