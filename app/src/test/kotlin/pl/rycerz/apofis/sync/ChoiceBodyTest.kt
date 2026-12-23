package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.HoldingQueue
import pl.rycerz.apofis.api.buildRunBody
import pl.rycerz.apofis.api.fixture
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.db.choice

private const val KEY = "apofis-a"

/** The chat's model choice: stored on this phone and frozen into each run body when the message is stored. */
@RunWith(RobolectricTestRunner::class)
class ChoiceBodyTest {
    private val server = MockWebServer()
    private val holding = HoldingQueue()
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private lateinit var queue: SendQueue
    private lateinit var repo: ChatRepository

    @Before
    fun setUp() {
        server.dispatcher = holding
        server.start()
        val api = HermesApi(server.url("/").toString(), "secret-key")
        queue = SendQueue(api, db, { _, _ -> }, { 1_000L })
        repo = ChatRepository(api, db, { 1_000L }, queue)
    }

    @After
    fun tearDown() {
        db.close()
        holding.closeAndVerify(server)
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private suspend fun addSession(onServer: Boolean = true, model: String? = "model-a") = db.sessionDao().upsert(
        SessionEntity(
            key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
            lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = onServer,
            model = model, provider = model?.let { "p" },
        ),
    )

    private suspend fun body() = db.pendingSendDao().rows(KEY).single().requestBody

    @Test
    fun aPickSurvivesARefreshAndGoesIntoTheNextMessage() = runTest {
        addSession(model = null)
        val choice = ChatModel("alpha-large", "alpha", "low", true)
        repo.changeChoice(KEY) { choice }
        server.enqueue(
            json("""{"object":"list","data":[{"id":"$KEY","source":"api_server","title":"Plans","pinned":false,"archived":false,"hidden":false,"started_at":1.0,"message_count":4}],"has_more":false}"""),
        )
        repo.refreshSessions() // the row is rewritten from the server
        assertEquals(4, db.sessionDao().get(KEY)!!.messageCount)

        db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L)) // the message is stored, not sent
        repo.queue(KEY, "hi")

        assertEquals(buildRunBody(KEY, "hi", choice = choice), body())
    }

    @Test
    fun aNewChatSendsNoModelFields() = runTest {
        val key = repo.reuseOrCreate { true }
        queue.enqueue(key, "hi")
        assertEquals(buildRunBody(key, "hi"), db.pendingSendDao().rows(key).single().requestBody) // no choice
    }

    @Test
    fun aSendStartedRightAfterAPickCarriesIt() = runTest {
        addSession()
        db.activeRunDao().upsert(ActiveRunEntity("run_1", KEY, null, "running", 1L))
        val free = CompletableDeferred<Unit>()
        val busy = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) { db.withTransaction { busy.complete(Unit); free.await() } } // the pick is slow to write
        busy.await()
        val pick = launch(start = CoroutineStart.UNDISPATCHED) { repo.changeChoice(KEY) { ChatModel("model-b", "p") } }
        val send = launch(start = CoroutineStart.UNDISPATCHED) { repo.queue(KEY, "hi") }
        free.complete(Unit)
        listOf(holder, pick, send).forEach { it.join() }

        assertEquals(buildRunBody(KEY, "hi", choice = ChatModel("model-b", "p")), body())
    }

    @Test
    fun aPickWhileTheFirstMessageCreatesTheChatIsStoredAtOnceAndStays() = runTest {
        addSession(onServer = false)
        val release = holding.hold(json(fixture("session_create.json"), 201))
        server.enqueue(json(fixture("run_start.json"), 202))
        val send = launch(Dispatchers.Default) { repo.send(KEY, "hi") }
        withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS)!! }

        withContext(Dispatchers.Default) { withTimeout(10_000) { repo.changeChoice(KEY) { ChatModel("model-b", "p") } } }
        release.countDown()
        send.join()

        assertEquals("the message keeps the model it was sent with", buildRunBody(KEY, "hi", choice = ChatModel("model-a", "p")), body())
        assertEquals(ChatModel("model-b", "p"), db.sessionDao().get(KEY)!!.choice())
    }
}
