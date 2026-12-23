package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.NoticeSink
import pl.rycerz.apofis.run.RunFollower

private const val HOUR = 3600.0

/**
 * What other programs do in the server's chats, from their rows to the notice. A fake server holds the chats and answers the
 * short list, the whole list and the newest rows; the repository, the tables and the follower are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
class NewsTest {
    private class Chat(val rows: List<String>, var active: Double, val pinned: Boolean = false, var archived: Boolean = false, var readable: Boolean = true, val source: String = "api_server")

    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
    private val server = MockWebServer()
    private val chats = ConcurrentHashMap<String, Chat>()
    private val requests = CopyOnWriteArrayList<String>()
    private val told = CopyOnWriteArrayList<Pair<String, Notice>>()
    private val sink = NoticeSink { key, _, _, notice, _, _, _ -> told += key to notice }
    @Volatile private var open = true
    @Volatile private var wholeList = true // false: the server fails to give the whole list
    @Volatile private var now = 10 * HOUR // the phone's clock, in the server's seconds
    @Volatile private var beforeOne: () -> Unit = {} // before an exact GET is answered
    @Volatile private var beforeEnd: () -> Unit = {} // before the newest rows of a chat are answered
    private lateinit var api: HermesApi
    private lateinit var repo: ChatRepository
    private lateinit var news: News

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.target
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(answer(request) ?: return MockResponse.Builder().code(500).build()).build()
            }
        }
        server.start()
        api = HermesApi(server.url("/").toString(), "key")
        repo = ChatRepository(api, db, active = { open })
        news = News(api, db, sink, generation = 3, active = { open }, now = { (now * 1000).toLong() })
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    private fun answer(request: RecordedRequest): String? {
        val url = request.url
        val id = url.pathSegments.getOrNull(2)
        if (id == null) {
            val limit = url.queryParameter("limit")!!.toInt()
            if (limit == 200 && !wholeList) return null
            val source = url.queryParameter("source")
            val byActivity = chats.entries.filter { !it.value.archived && (source == null || it.value.source == source) }.sortedByDescending { it.value.active }
            val page = if (source == null) byActivity else byActivity.take(limit) + byActivity.drop(limit).filter { it.value.pinned }
            return """{"data":[${page.joinToString(",") { row(it.key, it.value) }}],"has_more":false}"""
        }
        val chat = chats.getValue(id)
        if (url.pathSegments.size == 3) return """{"session":${row(id, chat, listed = false)}}""".also { beforeOne() }
        if (!chat.readable) return null
        if (url.queryParameter("order") == "latest") beforeEnd()
        val limit = url.queryParameter("limit")!!.toInt()
        return """{"session_id":"$id","data":[${(if (url.queryParameter("order") == "latest") chat.rows.takeLast(limit) else chat.rows).joinToString(",")}]}"""
    }

    /** As the server sends it: only a [listed] row tells the last activity. */
    private fun row(id: String, c: Chat, listed: Boolean = true) = """{"id":"$id","source":"${c.source}","title":"Chat $id","pinned":${c.pinned},"archived":${c.archived},""" +
        """"hidden":false,"started_at":1.0,${if (listed) """"last_active":${c.active},"preview":"p",""" else ""}"message_count":${c.rows.size}}"""

    // The rows a turn leaves, as a private server showed them on 2026-12-23.
    private fun asked(id: Long, at: Double) = """{"id":$id,"role":"user","display_kind":"internal_notification","content":"question","timestamp":$at}"""
    private fun calls(id: Long, at: Double) = """{"id":$id,"role":"assistant","content":"","finish_reason":"tool_calls","tool_calls":[{"id":"c","function":{"name":"terminal","arguments":"{}"}}],"timestamp":$at}"""
    private fun result(id: Long, at: Double) = """{"id":$id,"role":"tool","tool_call_id":"c","tool_name":"terminal","content":"{}","timestamp":$at}"""
    private fun said(id: Long, at: Double, finish: String? = "stop") = """{"id":$id,"role":"assistant","content":"answer","finish_reason":${finish?.let { "\"$it\"" }},"tool_calls":null,"timestamp":$at}"""
    private fun kind(id: Long, at: Double, kind: String, text: String) = """{"id":$id,"role":"assistant","display_kind":"$kind","content":"$text","timestamp":$at}"""
    private fun meta(id: Long, at: Double) = """{"id":$id,"role":"session_meta","content":null,"timestamp":$at}"""

    /** The chat [id] as a finished turn left it at [at]; ids grow with time, as the server's do. */
    private fun finished(id: String, at: Double) {
        chats[id] = Chat(listOf(asked((at * 10).toLong(), at - 5), said((at * 10).toLong() + 1, at), meta((at * 10).toLong() + 2, at + 0.2)), at + 0.2)
    }

    private fun session(key: String) = SessionEntity(
        key, key, "", "Chat $key", pinned = false, archived = false, startedAt = 1.0, lastActiveAt = null, messageCount = 3, preview = null, stale = false, existsOnServer = true,
    )

    /** One look, as Connected.look takes it. */
    private suspend fun look(): Boolean {
        if (!repo.refreshNewest()) repo.refreshSessions()
        return news.tell()
    }

    private fun news(): List<Pair<String, Notice>> = told.toList().also { told.clear() }

    @Test
    fun aReplyOfAnotherProgramIsToldOnceWhenItEnds() = runTest {
        finished("a", 100.0)
        finished("b", 200.0)
        assertFalse(look())
        assertEquals("what is there at the first look is not new", emptyList<Any>(), news())

        chats["a"] = Chat(chats["a"]!!.rows + asked(9001, now - 60) + calls(9002, now - 50), now - 10) // a heartbeat, later than the rows
        assertTrue("a reply goes on: look again soon", look())
        requests.clear()
        assertTrue(look())
        assertEquals("only the list: the chat did not move since its end was read", 1, requests.size)
        now += 2 * HOUR
        assertFalse("a turn without a sign of life is not waited for", look())
        assertEquals(emptyList<Any>(), news())

        db.sessionDao().upsert(db.sessionDao().get("a")!!.copy(stale = false)) // its rows are on the phone
        chats["a"] = Chat(chats["a"]!!.rows + result(9003, now - 6) + said(9004, now - 5), now - 5)
        assertFalse(look())
        assertEquals(listOf("a" to Notice.FINISHED), news())
        assertEquals("kept until the notifier has posted it", listOf("msg:9004"), db.noticeOutboxDao().all(3).map { it.eventId })
        assertTrue("the open chat fetches the new rows", db.sessionDao().get("a")!!.stale)

        chats["a"] = Chat(chats["a"]!!.rows + meta(9005, now - 4), now - 4) // the bookkeeping row that follows
        assertFalse(look())
        assertEquals("nothing new was said", emptyList<Any>(), news())
    }

    @Test
    fun howAReplyEndedDecidesWhatIsTold() = runTest {
        listOf("failed", "refused", "stopped", "stopped-in-a-tool", "long", "checking").forEachIndexed { i, id -> finished(id, 100.0 + i) }
        look()
        fun ends(id: String, vararg rows: String) { chats[id] = Chat(chats[id]!!.rows + rows, 5000.5) }
        ends("failed", asked(1, 4990.0), kind(2, 5000.0, "failed_turn", "Your request was not processed."), meta(3, 5000.5))
        ends("refused", """{"id":4,"role":"user","display_kind":"content_refused","content":"question","timestamp":5000.0}""")
        ends("stopped", asked(5, 4990.0), said(6, 5000.0, finish = "interrupted"), meta(7, 5000.5))
        ends("stopped-in-a-tool", asked(8, 4980.0), calls(9, 4990.0), result(10, 4999.0), kind(11, 5000.0, "hidden", ""), meta(12, 5000.5))
        ends("long", asked(13, 4990.0), said(14, 5000.0, finish = "length"), """{"id":15,"role":"user","display_kind":"process_complete","content":"done","timestamp":5000.5}""")
        ends("checking", asked(19, 4990.0), said(20, 5000.0, finish = "verification_required")) // an interim answer: the turn goes on
        chats["post"] = Chat(listOf(said(16, 5000.5, finish = null)), 5000.5) // the scheduler's: a new chat, nobody asked
        chats["new"] = Chat(listOf(asked(17, 4990.0), said(18, 5000.0)), 5000.0)
        now = 5010.0
        look()
        assertEquals(
            setOf("failed" to Notice.FAILED, "refused" to Notice.FAILED, "long" to Notice.FINISHED, "post" to Notice.MESSAGE, "new" to Notice.FINISHED),
            news().toSet(),
        )
        look()
        assertEquals("each only once", emptyList<Any>(), news())
    }

    /** Archived before the app told anything, or never seen by this phone: back on the list, they are old, not new. */
    @Test
    fun anOldChatThatComesBackIsNotNew() = runTest {
        finished("a", 100.0)
        finished("mine", 50.0)
        finished("theirs", 60.0)
        chats["mine"]!!.archived = true
        chats["theirs"]!!.archived = true
        db.sessionDao().upsert(session("mine").copy(archived = true)) // archived on this phone, by an earlier version
        look()
        chats["mine"]!!.archived = false
        chats["theirs"]!!.archived = false
        chats["post"] = Chat(listOf(said(1, 101.0, finish = null)), 101.0)
        repo.refreshSessions()
        look()
        assertEquals(listOf("post" to Notice.MESSAGE), news())
        chats["post"]!!.archived = true // by another program, and back at once: it was the newest chat, and its row is gone meanwhile
        repo.refreshSessions()
        assertNull("stimulus", db.sessionDao().get("post"))
        chats["post"]!!.archived = false
        look()
        assertEquals("told before", emptyList<Any>(), news())
        finished("mine", 5000.0)
        finished("theirs", 5001.0)
        look()
        assertEquals("from now on they are told", listOf("mine" to Notice.FINISHED, "theirs" to Notice.FINISHED), news())
    }

    /** Written while the pages of the list were being fetched: it is older than the read-only chat's last word, and still new. */
    @Test
    fun aReadOnlyChatsActivityHidesNoNewChat() = runTest {
        finished("a", 100.0)
        chats["tg"] = Chat(listOf(said(1, 500.0)), 500.0, source = "telegram")
        look()
        chats["post"] = Chat(listOf(said(2, 300.0, finish = null)), 300.0)
        look()
        assertEquals(listOf("post" to Notice.MESSAGE), news())
    }

    @Test
    fun aRunOfThisPhoneTellsItsOwnEnd() = runTest {
        finished("a", 100.0)
        look()
        db.activeRunDao().upsert(ActiveRunEntity("run_1", "a", null, "running", 1L))
        finished("a", 5000.0)
        now = 5010.0
        look()
        assertEquals("left to the run", emptyList<Any>(), news())
        assertEquals("its row too: the screen follows the run", 100.2, db.sessionDao().get("a")!!.lastActiveAt!!, 0.0)
        repo.refreshSessions() // the whole list stores the row all the same
        requests.clear()
        news.tell()
        assertEquals("its end is not even read", 0, requests.size)

        val scope = CoroutineScope(Dispatchers.Default)
        server.dispatcher.let { chatsOnly ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = if (request.target != "/v1/runs/run_1") chatsOnly.dispatch(request) else
                    MockResponse.Builder().code(200).body("""{"run_id":"run_1","status":"completed","session_id":"a","output":"","error":null}""").build()
            }
        }
        RunFollower(api, db, repo, scope, onNotice = sink, generation = { 3 }).settle("run_1")
        assertEquals(listOf("a" to Notice.FINISHED), news())
        look()
        assertEquals("the look has nothing to add", emptyList<Any>(), news())

        // It ended, but its messages could not be read: its end is told all the same, and by nobody else later.
        db.activeRunDao().upsert(ActiveRunEntity("run_1", "a", null, "running", 1L))
        finished("a", 5500.0)
        chats["a"]!!.readable = false
        RunFollower(api, db, repo, scope, onNotice = sink, generation = { 3 }).settle("run_1")
        assertEquals(listOf("a" to Notice.FINISHED), news())
        chats["a"]!!.readable = true
        look()
        assertEquals("told by its run", emptyList<Any>(), news())
        scope.cancel()

        finished("a", 6000.0) // another program's; a run of this phone begins while its end is read
        beforeEnd = { runBlocking { db.activeRunDao().upsert(ActiveRunEntity("run_2", "a", null, "running", 2L)) } }
        look()
        assertEquals("left to the run that began meanwhile", emptyList<Any>(), news())
    }

    /** A night without a look: more chats moved than the short list holds, a pinned one among them, and the whole list fails once. */
    @Test
    fun manyChatsAtOnceAreAllToldAndABrokenOneHoldsNobodyBack() = runTest {
        fun all(from: Double) = (1..14).forEach { finished("c$it", from + it) }
        all(100.0)
        look()
        all(5000.0)
        chats["c13"] = chats["c13"]!!.let { Chat(it.rows, it.active, pinned = true) }
        chats["c1"]!!.readable = false
        now = 5030.0
        wholeList = false
        assertTrue("stimulus: the whole list was asked for and failed", runCatching { look() }.isFailure)
        wholeList = true
        assertTrue("some are left for the next look", look())
        assertEquals(7, told.size) // eight ends read, one of them not readable
        look()
        look()
        assertEquals((2..14).map { "c$it" to Notice.FINISHED }.toSet(), news().toSet())
        requests.clear()
        chats["c1"]!!.readable = true
        look()
        assertEquals(listOf("c1" to Notice.FINISHED), news())
        assertFalse("one moved chat needs no whole list", requests.any { it.contains("limit=200") })
    }

    @Test
    fun aClosedConnectionTellsNothing() = runTest {
        finished("a", 100.0)
        look()
        finished("a", 5000.0)
        repo.refreshNewest()
        open = false
        news.tell()
        assertEquals(emptyList<Any>(), news())
        assertEquals("nor is it marked as told", 100.2, db.sessionDao().get("a")!!.toldAt!!, 0.0)
    }

    /** The whole list takes seconds; a look meanwhile tells a reply. The list's older copy of the row must not bring it back. */
    @Test
    fun aSlowWholeListDoesNotForgetWhatWasTold() = runTest {
        finished("a", 100.0)
        finished("old", 50.0)
        look()
        chats["old"]!!.archived = true
        db.sessionDao().upsert(db.sessionDao().get("old")!!.copy(archived = true)) // read by its id, after the list read the rows
        finished("a", 5000.0)
        repo.refreshNewest()
        val asked = CountDownLatch(1)
        val held = CountDownLatch(1)
        beforeOne = { asked.countDown(); held.await(10, TimeUnit.SECONDS) }
        withContext(Dispatchers.Default) {
            val list = async { repo.refreshSessions() }
            assertTrue("stimulus: the list waits for the archived chat", asked.await(10, TimeUnit.SECONDS))
            news.tell()
            held.countDown()
            list.await()
        }
        assertEquals(listOf("a" to Notice.FINISHED), news())
        news.tell()
        assertEquals("told again after the list", emptyList<Any>(), news())
    }
}
