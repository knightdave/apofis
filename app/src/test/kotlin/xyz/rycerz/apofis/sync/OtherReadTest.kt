package xyz.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.db.AppDatabase

/** A client whose application interceptor counts, per request ("<METHOD> <path>?<query>"), the body bytes the application reads. */
internal fun countingClient(counts: ConcurrentHashMap<String, AtomicLong>): OkHttpClient =
    HermesApi.defaultClient().newBuilder().addInterceptor { chain ->
        val request = chain.request()
        val target = "${request.method} ${request.url.encodedPath}" + (request.url.encodedQuery?.let { "?$it" } ?: "")
        val response = chain.proceed(request)
        response.newBuilder().body(CountingBody(response.body, counts.computeIfAbsent(target) { AtomicLong() })).build()
    }.build()

/** Counts what the application reads from [delegate]: never what the HTTP stack buffers ahead of it or drains on close. */
private class CountingBody(private val delegate: ResponseBody, private val count: AtomicLong) : ResponseBody() {
    private val counted: BufferedSource by lazy {
        object : ForwardingSource(delegate.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long = super.read(sink, byteCount).also { if (it > 0) count.addAndGet(it) }
        }.buffer()
    }

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = counted
}

@RunWith(RobolectricTestRunner::class)
class OtherReadTest {
    /**
     * One graph shaped as the index's refresh tests build it, over its own client: its server records every request as
     * "<METHOD> <target>" and answers an unrouted one 500; its own in-memory database, index and repository.
     */
    private class ReadGraph(client: OkHttpClient) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
        private val server = MockWebServer()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val open = AtomicBoolean(true)
        val idx = OtherIndex(db)
        val api: HermesApi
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
            api = HermesApi(server.url("/").toString(), "secret-key", client)
            repo = ChatRepository(api, db, now = { 1_000L }, active = open::get, others = idx)
        }

        /** Answers [target] with [body] from now on. */
        fun route(target: String, body: String) {
            routes[target] = { jsonResponse(body) }
        }

        override fun close() {
            db.close()
            server.close()
        }
    }

    private val counts = ConcurrentHashMap<String, AtomicLong>()
    private val graphs = mutableListOf<ReadGraph>()
    private lateinit var g: ReadGraph
    private lateinit var ref: OtherRef
    private lateinit var reads: ApiOtherReads

    private fun graph() = ReadGraph(countingClient(counts)).also { graphs += it }

    @Before
    fun setUp() = runBlocking<Unit> {
        g = graph()
        g.route(L0, page(listOf(listRow("tip-f"))))
        g.repo.refreshSessions()
        ref = withContext(Dispatchers.Default) { entry(g.idx, "tip-f") }.ref
        reads = ApiOtherReads(g.api, g.idx.issuer)
        g.requests.clear()
        counts.clear()
    }

    @After
    fun tearDown() = graphs.forEach { it.close() }

    private fun row(id: Int, content: String = "m$id") = """{"id":$id,"role":"user","content":"$content","timestamp":1.0}"""

    /** A messages page of [n] user rows from [from], answered for [sessionId], with the [pagination] echo when given. */
    private fun messages(n: Int, sessionId: String = "tip-f", pagination: String? = null, from: Int = 1) =
        "{\"session_id\":\"$sessionId\",\"data\":[${(from until from + n).joinToString(",") { row(it) }}]" +
            (pagination?.let { ",\"pagination\":$it" } ?: "") + "}"

    /** A valid page of one row whose content is [content]. */
    private fun onePage(content: String) = "{\"session_id\":\"tip-f\",\"data\":[${row(1, content)}]}"

    /** The reader's GET of tip-f at [offset]. */
    private fun target(offset: Int) = "GET /api/sessions/tip-f/messages?limit=500&offset=$offset&order=oldest&include_compacted=true"

    /** The body bytes the application read for [target]; a request the counter never saw fails, it never counts as zero. */
    private fun read(target: String): Long = counts[target]?.get() ?: throw AssertionError("setup: no byte counter for $target")

    @Test
    fun theTipIsCheckedOnEveryPage() = runBlocking<Unit> {
        g.route(target(0), messages(500))
        g.route(target(500), messages(1, sessionId = "tip-g", from = 501))
        assertEquals("setup: the first page was not accepted", 500, reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES).messages.size)
        val thrown = runCatching { reads.page(ref, ref.lease, 500, READ_BUDGET_BYTES) }.exceptionOrNull()
        assertTrue("a later page for another id was accepted", thrown is OtherReadChanged)
    }

    @Test
    fun aShortFirstPageForAnotherIdIsRefused() = runBlocking<Unit> {
        g.route(target(0), messages(1, sessionId = "tip-g"))
        val thrown = runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES) }.exceptionOrNull()
        assertTrue("a first page for another id was accepted", thrown is OtherReadChanged)
    }

    @Test
    fun thePaginationEchoMustAgree() = runBlocking<Unit> {
        val cases = listOf(
            """{"limit":20,"offset":0,"order":"oldest","returned":3}""" to "limit 20 accepted",
            """{"limit":"500","offset":0,"order":"oldest","returned":3}""" to "a malformed limit accepted",
            """{"limit":500,"offset":0,"order":"latest","returned":3}""" to "order latest accepted",
            """{"limit":500,"offset":0,"order":null,"returned":3}""" to "a null order accepted",
            """{"limit":500,"offset":1,"order":"oldest","returned":3}""" to "another offset accepted",
            """{"limit":500,"offset":0,"order":"oldest","returned":2}""" to "a short returned accepted",
            """{"limit":500,"offset":0,"order":"oldest","returned":null}""" to "a null returned accepted",
        )
        for ((echo, message) in cases) {
            g.route(target(0), messages(3, pagination = echo))
            assertEquals(message, ApiError.Protocol, runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES) }.exceptionOrNull())
        }
        g.route(target(0), messages(501))
        assertEquals("a page of 501 rows accepted", ApiError.Protocol, runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES) }.exceptionOrNull())
    }

    @Test
    fun aPageWithoutPaginationIsAccepted() = runBlocking<Unit> {
        g.route(target(0), messages(3))
        val got = runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES) }
        assertEquals("a page without pagination was refused", 3, got.getOrNull()?.messages?.size)
    }

    @Test
    fun aPageWithAMatchingEchoIsAccepted() = runBlocking<Unit> {
        g.route(target(0), messages(3, pagination = """{"limit":500,"offset":0,"order":"oldest","returned":3}"""))
        val got = runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES) }
        assertEquals("a matching echo was refused", 3, got.getOrNull()?.messages?.size)
    }

    @Test
    fun theByteCapStopsReadingTheBody() = runBlocking<Unit> {
        g.routes[target(0)] = { jsonResponse(onePage("x".repeat(4 * 1024 * 1024))) }
        val thrown = runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull()
        assertEquals("an oversized page was not refused as too large", ApiError.Http(413, null), thrown)
        assertTrue("the reader read past its cap", read(target(0)) <= 65_537 + 8_192)
        assertTrue("the reader did not read the body up to its cap", read(target(0)) >= 65_537)
    }

    @Test
    fun theCapHoldsForAnUnknownLength() = runBlocking<Unit> {
        g.routes[target(0)] = {
            MockResponse.Builder().code(200).chunkedBody(Buffer().writeUtf8(onePage("x".repeat(4 * 1024 * 1024))), 8_192)
                .addHeader("Content-Type", "application/json").build()
        }
        val thrown = runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull()
        assertEquals("an oversized page was not refused as too large", ApiError.Http(413, null), thrown)
        assertTrue("the reader read past its cap", read(target(0)) <= 65_537 + 8_192)
        assertTrue("the reader did not read the body up to its cap", read(target(0)) >= 65_537)
    }

    @Test
    fun theCapHoldsOnTheDecodedBody() = runBlocking<Unit> {
        // 32 KiB of seeded hex digits before 4 MiB of one letter: about 20 KiB compressed, 4 MiB decoded.
        val random = Random(7)
        val noise = CharArray(32_768) { "0123456789abcdef"[random.nextInt(16)] }.concatToString()
        val gzipped = Buffer()
        GzipSink(gzipped).buffer().use { it.writeUtf8(onePage(noise + "x".repeat(4 * 1024 * 1024 - noise.length))) }
        assertTrue("setup: the compressed body is not under the cap", gzipped.size < 65_536)
        g.routes[target(0)] = {
            MockResponse.Builder().code(200).body(gzipped.copy())
                .addHeader("Content-Type", "application/json").addHeader("Content-Encoding", "gzip").build()
        }
        val thrown = runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull()
        assertEquals("an oversized page was not refused as too large", ApiError.Http(413, null), thrown)
        assertTrue("the reader read past its cap", read(target(0)) <= 65_537 + 8_192)
        assertTrue("the reader did not read the body up to its cap", read(target(0)) >= 65_537)
    }

    @Test
    fun aNonOkStatusReadsNoBody() = runBlocking<Unit> {
        g.routes[target(0)] = { MockResponse.Builder().code(500).body("x".repeat(4 * 1024 * 1024)).build() }
        assertEquals("a 500 was not Http 500", ApiError.Http(500, null), runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull())
        assertEquals("the reader read a non-OK body", 0L, read(target(0)))
        counts.clear()
        g.routes[target(0)] = { MockResponse.Builder().code(401).body("x".repeat(4 * 1024 * 1024)).build() }
        assertEquals("a 401 was not Unauthorized", ApiError.Unauthorized, runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull())
        assertEquals("the reader read a 401 body", 0L, read(target(0)))
        counts.clear()
        g.routes[target(0)] = { MockResponse.Builder().code(404).body("x".repeat(4 * 1024 * 1024)).build() }
        assertEquals("a 404 was not NotFound", ApiError.NotFound, runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull())
        assertEquals("the reader read a 404 body", 0L, read(target(0)))
        counts.clear()
        g.routes[target(0)] = { MockResponse.Builder().code(204).build() }
        assertEquals("a 204 was not Http 204", ApiError.Http(204, null), runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull())
        assertEquals("the reader read a non-OK body", 0L, read(target(0)))
    }

    @Test
    fun theRequestIsTheOwnQuery() = runBlocking<Unit> {
        g.route(target(0), messages(3))
        reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES)
        assertEquals(
            "the reader's request is not the own query",
            listOf("GET /api/sessions/tip-f/messages?limit=500&offset=0&order=oldest&include_compacted=true"),
            g.requests.toList(),
        )
    }

    @Test
    fun theTransportRefusesAnUnboundedBudget() = runBlocking<Unit> {
        g.route(target(0), messages(3))
        val raised = runCatching { reads.page(ref, ref.lease, 0, READ_BUDGET_BYTES + 1) }.exceptionOrNull()
        assertTrue("the transport accepted a bound its caller raised", raised is IllegalArgumentException)
        val negative = runCatching { reads.page(ref, ref.lease, 0, -1) }.exceptionOrNull()
        assertTrue("the transport accepted a bound its caller raised", negative is IllegalArgumentException)
        assertEquals("the transport accepted a bound its caller raised", emptyList<String>(), g.requests.toList())
    }

    @Test
    fun anOldHandleMakesNoRequestOnAnotherGraph() = runBlocking<Unit> {
        val b = graph()
        b.route(L0, page(listOf(listRow("tip-f"))))
        b.repo.refreshSessions()
        withContext(Dispatchers.Default) { entry(b.idx, "tip-f") }
        b.requests.clear()
        val thrown = runCatching { ApiOtherReads(b.api, b.idx.issuer).page(ref, ref.lease, 0, 65_536) }.exceptionOrNull()
        assertTrue("an old handle reached another graph", thrown is OtherReadChanged)
        assertEquals("an old handle reached another graph", emptyList<String>(), b.requests.toList())
    }

    @Test
    fun aRetiredLeaseMakesNoRequest() = runBlocking<Unit> {
        g.route(L0, page(emptyList()))
        g.repo.refreshSessions()
        assertTrue("setup: the refresh that omits tip-f left its lease live", ref.lease.retired)
        g.requests.clear()
        g.route(target(0), messages(3))
        val thrown = runCatching { reads.page(ref, ref.lease, 0, 65_536) }.exceptionOrNull()
        assertTrue("a retired lease made a request", thrown is OtherReadChanged)
        assertEquals("a retired lease made a request", emptyList<String>(), g.requests.toList())
    }

    @Test
    fun aForeignLeaseMakesNoRequest() = runBlocking<Unit> {
        g.route(target(0), messages(3))
        val thrown = runCatching { reads.page(ref, OtherLease(g.idx.issuer), 0, 65_536) }.exceptionOrNull()
        assertTrue("a foreign lease made a request", thrown is OtherReadChanged)
        assertEquals("a foreign lease made a request", emptyList<String>(), g.requests.toList())
    }

    @Test
    fun aSupplementaryCharacterIdRoundTrips() = runBlocking<Unit> {
        val id = "tip-\uD83D\uDE00"
        val escaped = "tip-\\uD83D\\uDE00" // the twelve ASCII characters of the two escapes, as the list sends them
        g.route(L0, page(listOf(listRow(id).replace(id, escaped))))
        g.repo.refreshSessions()
        val supplementary = withContext(Dispatchers.Default) { entry(g.idx, id) }.ref
        g.requests.clear()
        val request = "GET /api/sessions/tip-%F0%9F%98%80/messages?limit=500&offset=0&order=oldest&include_compacted=true"
        g.route(request, "{\"session_id\":\"$escaped\",\"data\":[${row(1)},${row(2)},${row(3)}]}")
        val got = runCatching { reads.page(supplementary, supplementary.lease, 0, 65_536) }
        assertEquals("the id was not requested as its UTF-8 path segment", listOf(request), g.requests.toList())
        assertEquals("a supplementary character id's page was refused", 3, got.getOrNull()?.messages?.size)
    }
}
