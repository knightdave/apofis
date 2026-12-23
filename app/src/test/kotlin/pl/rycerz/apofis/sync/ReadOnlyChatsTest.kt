package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.AppDatabase

/** Chats of other sources (Telegram, the command line, a scheduled job) are stored and shown like all others, but only read and archived. */
@RunWith(RobolectricTestRunner::class)
class ReadOnlyChatsTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private var list = listOf(row("tg", "telegram"), row("own", "api_server"))
    private lateinit var repo: ChatRepository

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.url.encodedPath}"
                val body = when {
                    request.url.encodedPath.endsWith("/messages") -> """{"session_id":"tg","data":[{"id":1,"role":"user","content":"hello","timestamp":1.0}]}"""
                    request.url.encodedPath == "/api/sessions" -> """{"data":[${list.joinToString(",")}],"has_more":false}"""
                    else -> """{"session":${row("tg", "telegram", archived = true)}}"""
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
        val api = HermesApi(server.url("/").toString(), "key")
        repo = ChatRepository(api, db, sendQueue = SendQueue(api, db, { _, _ -> }, { 1_000L }))
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    private fun row(id: String, source: String, archived: Boolean = false, title: String = "Chat $id", messages: Int = 2) =
        """{"id":"$id","source":"$source","title":"$title","pinned":false,"archived":$archived,"hidden":false,"started_at":1.0,"last_active":2.0,"message_count":$messages,"preview":null}"""

    private suspend fun keys(archived: Boolean = false) = repo.sessions(archived).first().map { it.key to it.readOnly }.toSet()

    @Test
    fun aChatOfAnotherSourceIsReadLikeAnyOtherAndTakesNoMessage() = runTest {
        list += row("empty", "cron", title = "", messages = 0)
        repo.refreshSessions()
        assertEquals(setOf("tg" to true, "own" to false), keys())

        repo.syncMessages("tg")
        assertEquals("hello", (repo.transcript("tg").first().single() as UserMessage).text)

        assertTrue(runCatching { repo.send("tg", "hi") }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(emptyList<Any>(), db.pendingSendDao().rows("tg"))
        assertEquals("what it says is told by its own program", listOf("own"), db.sessionDao().run { all().forEach { upsert(it.copy(toldAt = 1.0)) }; untold() }.map { it.key })
    }

    @Test
    fun anArchivedOneStaysUnderArchivedUntilTheServerListsItAgain() = runTest {
        repo.refreshSessions()
        repo.setArchived("tg", true)
        list = listOf(row("own", "api_server")) // the server never lists an archived chat
        requests.clear()
        repo.refreshSessions()
        assertEquals(setOf("tg" to true), keys(archived = true))
        assertEquals("nothing is asked about it", listOf("GET /api/sessions"), requests.toList())

        list += row("tg", "telegram") // another program took it out
        repo.refreshSessions()
        assertEquals(setOf("tg" to true, "own" to false), keys())
    }
}
