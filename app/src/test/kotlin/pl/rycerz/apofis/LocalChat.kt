package pl.rycerz.apofis

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.rules.ExternalResource
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.images.Encoded
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.speech.ReadAloud
import pl.rycerz.apofis.speech.Speech
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatViewModel
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The stored row of a chat titled Plans. */
fun plansChat(key: String, onServer: Boolean = false, stale: Boolean = false) = SessionEntity(
    key = key, currentId = key, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
    lastActiveAt = null, messageCount = 0, preview = null, stale = stale, existsOnServer = onServer,
)

/** The screen's Send, for the run it shows. */
fun ChatViewModel.send() = onSendClick(state.value.live?.runId, state.value.answer?.question)

/** The chat screen bound to [vm], as AppNav hosts it. */
fun ComposeContentTestRule.hostChat(vm: ChatViewModel) = setContent {
    ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
        val state by vm.state.collectAsState()
        ChatScreen(state, vm, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY)
    }
}

/**
 * A connection over a local server, with the app's own queue, repository and follower. The server answers from [routes], keyed
 * by path or by "METHOD path", and anything else with 500. At the end of a test everything stops in order: the send locks are
 * process-wide, so no coroutine may outlive its test. As a second rule of a compose test it needs `order = 0`, to end first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalChat(
    private val images: ImageStore? = null,
    private val speech: ((Composer) -> Speech)? = null,
    private val readAloud: (() -> ReadAloud)? = null,
    private val convert: suspend (Uri) -> Encoded = { error("no converter") },
) : ExternalResource() {
    lateinit var server: MockWebServer
    lateinit var db: AppDatabase
    lateinit var connected: Connected
    lateinit var follower: RunFollower
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val open = AtomicBoolean(true)
    private val latches = CopyOnWriteArrayList<CountDownLatch>()
    private val stores = CopyOnWriteArrayList<ViewModelStore>()
    private val models = CopyOnWriteArrayList<ViewModel>()
    @Volatile private var storeGate: CompletableDeferred<Unit>? = null

    /** Holds a response; the end of the test opens all of them. */
    fun latch() = CountDownLatch(1).also { latches += it }

    /** From now on a send waits, before anything is stored, until the returned value is completed. */
    fun holdStore() = CompletableDeferred<Unit>().also { storeGate = it }

    fun <T : ViewModel> model(type: KClass<T>, make: () -> T): T {
        val store = ViewModelStore().also { stores += it }
        return ViewModelProvider.create(store, viewModelFactory { addInitializer(type) { make() } })[type].also { models += it }
    }

    /** The view models made so far are cleared, as when their screen is left. */
    fun leave() = stores.forEach { it.clear() }

    override fun before() {
        Dispatchers.setMain(UnconfinedTestDispatcher()) // view model work runs at once
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.target.substringBefore('?')
                return (routes["${request.method} $path"] ?: routes[path])?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        val url = server.url("/").toString()
        val api = HermesApi(url, "secret-key")
        val queue = SendQueue(
            api, db, { s, r -> follower.onRunStarted(s, r) }, System::currentTimeMillis, instructions = { storeGate?.await(); null },
            readImage = { if (images == null) ByteArray(10) else images.read(it) }, imageSize = { if (images == null) 10L else images.size(it) },
        )
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        follower = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        // The composer has a scope of its own under this one: settle() waits for every job of its scope.
        val composer = Composer(CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.IO))
        connected = Connected(Credentials(url, "secret-key"), api, db, repo, queue, follower, open, scope, composer, 0, images, convert, speech = speech?.invoke(composer), readAloud = readAloud?.invoke())
    }

    override fun after() {
        try {
            latches.forEach { it.countDown() }
            storeGate?.complete(Unit)
            val jobs = models.map { it.viewModelScope.coroutineContext.job }
            leave()
            runBlocking { withTimeout(60_000) { jobs.joinAll() } }
            follower.pauseAll()
            runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
            db.close()
            server.close()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
