package pl.rycerz.apofis.ui.chat

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.runtime.key
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.chat.Question
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.DraftImage
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.PendingSendEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.images.Decoded
import pl.rycerz.apofis.images.Encoded
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.ui.FIXED_NOW
import pl.rycerz.apofis.ui.FIXED_TODAY
import pl.rycerz.apofis.ui.image.LocalImageOpen
import pl.rycerz.apofis.ui.image.LocalImageStore
import pl.rycerz.apofis.ui.image.LocalThumbCache
import pl.rycerz.apofis.ui.image.ThumbCache
import pl.rycerz.apofis.ui.image.ViewerImage
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** A 64 hex digest for test photo [i]. */
private fun digest(i: Int) = "%064x".format(i)

private fun ready(n: Int, from: Int = 1) = List(n) { DraftImage(from + it.toLong(), digest(from + it)) }

/** Four colored quarters and a white diagonal, so the crop shows. */
private fun picture(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
    val canvas = Canvas(b)
    val paint = Paint()
    listOf(0xFF1E88E5, 0xFFE53935, 0xFF43A047, 0xFFFDD835).forEachIndexed { i, color ->
        paint.color = color.toInt()
        canvas.drawRect((i % 2) * w / 2f, (i / 2) * h / 2f, (i % 2 + 1) * w / 2f, (i / 2 + 1) * h / 2f, paint)
    }
    paint.color = android.graphics.Color.WHITE
    paint.strokeWidth = h / 20f
    canvas.drawLine(0f, 0f, w.toFloat(), h.toFloat(), paint)
}

private fun jpeg(bitmap: Bitmap) = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()

/** Decoded thumbnails for test photos 1 to [n], so a tile shows its picture from the first frame. */
private fun thumbs(n: Int) = ThumbCache().apply { for (i in 1..n) put(digest(i), Decoded.Ok(picture(if (i % 2 == 0) 180 else 320, 240))) }

/** The photos of a draft on the hosted chat screen: the picker (a test registry), the strip, Send and Stop. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ImageSendTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private class Launch(val code: Int, val contract: ActivityResultContract<*, *>, val intent: Intent)

    private val launches = ArrayList<Launch>()
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launches += Launch(requestCode, contract, contract.createIntent(rule.activity, input))
        }
    }
    private val registryOwner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = registry
    }

    private class Recorder : ChatActions {
        val picked = ArrayList<List<Uri>>()
        var limits = 0
        val removed = ArrayList<Long>()
        var sends = 0
        val stops = ArrayList<String>()

        override fun onImagesPicked(uris: List<Uri>) {
            picked += uris
        }

        override fun onImagesLimit() {
            limits++
        }

        override fun onRemoveImage(id: Long) {
            removed += id
        }

        override fun onSendClick(steerRun: String?, asked: Question?): Boolean {
            sends++
            return true
        }

        override fun onStopClick(runId: String) {
            stops += runId
        }
    }

    private val history: List<ChatItem> = (1..20).flatMap {
        listOf(UserMessage("u$it", "Question $it", steered = false, timestamp = FIXED_NOW), AssistantReply("a$it", emptyList(), "Answer $it", FIXED_NOW))
    }

    private fun state(images: List<DraftImage> = emptyList(), mode: ComposerMode = ComposerMode.SEND_DISABLED, draft: String = "", live: LiveReply? = null) =
        ChatUiState("k", "Chat", StatusLine.IDLE, history, mode, draft, "hermes.example", live, images = images).withLive { FIXED_NOW }

    private var ui by mutableStateOf(state())
    private var actions by mutableStateOf<ChatActions>(Recorder())
    private val recorder get() = actions as Recorder
    private val overlays = Overlays()
    private var answerClock = 1_000L
    private var store: ImageStore? = null
    private var cache: ThumbCache? = null
    private lateinit var list: LazyListState

    private fun frames(n: Int = 1) = repeat(n) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
    }

    /** The chat at [start], the list [index] rows up from the bottom; keyed by the chat, as AppNav composes it. */
    private fun host(start: ChatUiState, index: Int = 0, restoration: StateRestorationTester? = null) {
        ui = start
        rule.mainClock.autoAdvance = false
        val content: @Composable () -> Unit = {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registryOwner,
                    LocalOverlays provides overlays,
                    LocalAnswerClock provides { answerClock },
                    LocalImageStore provides store,
                    LocalThumbCache provides cache,
                ) {
                    list = rememberLazyListState(index)
                    key(ui.sessionKey) { ChatScreen(ui, actions, onOpenConnection = {}, zone = ZoneOffset.UTC, today = FIXED_TODAY, listState = list) }
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else rule.setContent(content)
        frames(10)
    }

    private val plus = hasContentDescription("Add photos")
    private val remove = hasContentDescription("Remove image")
    private val uris = listOf(Uri.parse("content://picker/1"), Uri.parse("content://picker/2"))

    private fun tap(m: SemanticsMatcher) {
        rule.onNode(m, useUnmergedTree = true).performClick()
        frames(5)
    }

    private fun count(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun deliver(launch: Launch, result: Any?) {
        rule.runOnUiThread { registry.dispatchResult(launch.code, result) }
        frames(2)
    }

    @Test
    fun thePickerAsksForWhatIsLeftAndTenIsTheLimit() {
        host(state())
        fun limit(l: Launch) = l.intent.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, -1)
        tap(plus)
        assertEquals(10, limit(launches[0]))
        assertEquals("images only", "image/*", launches[0].intent.type)
        deliver(launches[0], uris)
        assertEquals(listOf(uris), recorder.picked)
        ui = state(ready(9))
        frames(3)
        tap(plus)
        assertTrue("one left: the single picker", launches[1].contract is PickVisualMedia)
        ui = state(ready(10))
        frames(3)
        tap(plus)
        assertEquals(2, launches.size)
        assertEquals(1, recorder.limits)
    }

    @Test
    fun pickerResultForALeftChatReachesNoOne() {
        host(state())
        val a = recorder
        tap(plus)
        val b = Recorder()
        actions = b
        ui = state().copy(sessionKey = "k2")
        frames(5)
        deliver(launches.single(), uris)
        assertEquals(emptyList<List<Uri>>(), a.picked + b.picked)
    }

    @Test
    fun pickerResultReachesTheRestoredScreenOnce() {
        val restoration = StateRestorationTester(rule)
        host(state(), restoration = restoration)
        val before = recorder
        tap(plus)
        val restored = Recorder()
        actions = restored
        restoration.emulateSavedInstanceStateRestore()
        frames(5)
        deliver(launches.single(), uris)
        assertEquals(emptyList<List<Uri>>(), before.picked)
        assertEquals(listOf(uris), restored.picked)
    }

    /** As an in-app window over the chat: a tap right after the picker closes must not answer an approval. */
    @Test
    fun pickerLaunchMarksApprovalGuard() {
        host(state())
        answerClock = 5_000L
        tap(plus)
        assertEquals(5_000L, overlays.openedAt)
    }

    @Test
    fun chosenPhotosShowTheirStateAndCanBeRemoved() {
        cache = thumbs(1)
        host(state(listOf(DraftImage(1, digest(1)), DraftImage(2, null), DraftImage(3, null, failed = true))))
        assertEquals(1, count(hasContentDescription("Image 1 of 3")))
        assertEquals(1, count(hasContentDescription("Preparing image")))
        assertEquals(1, count(hasContentDescription("Image unavailable")))
        assertEquals(3, count(remove))
        val button = rule.onAllNodes(remove, useUnmergedTree = true)[1].fetchSemanticsNode()
        assertTrue("a 48 dp target", button.size.width >= 96 && button.size.height >= 96)
        rule.onAllNodes(remove, useUnmergedTree = true)[1].performClick()
        frames(3)
        assertEquals(listOf(2L), recorder.removed)
    }

    @Test
    fun readyThumbOpensViewer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        store = ImageStore(File(app.filesDir, "strip-${System.nanoTime()}"), System::currentTimeMillis)
        val d = runBlocking { store!!.put(jpeg(picture(64, 48)))!! }
        host(state(listOf(DraftImage(1, d)), ComposerMode.SEND))
        val tile = hasContentDescription("Image 1 of 1") and hasClickAction()
        rule.waitUntil(10_000) { frames(1); count(tile) == 1 } // decoded from the store
        tap(tile)
        rule.waitUntil(10_000) { frames(1); count(hasContentDescription("Image") and hasAnyAncestor(isDialog())) == 1 }
    }

    @Test
    fun whileSendingNothingCanBeChangedOrSentAgain() {
        val live = LiveReply("run_1", "running", "Working", emptyList(), null, Connection.LIVE)
        host(state(ready(1), ComposerMode.SEND_AFTER, live = live).copy(sending = true))
        for (m in listOf(plus, remove, hasTestTag(SEND_TAG))) rule.onNode(m, useUnmergedTree = true).assertIsNotEnabled()
    }

    @Test
    fun aPhotoDraftDuringARunOffersSendAfterAndStop() {
        val live = LiveReply("run_1", "running", "Working", emptyList(), null, Connection.LIVE)
        host(state(ready(1), ComposerMode.SEND_AFTER, live = live))
        assertEquals(1, count(hasTestTag(SEND_TAG) and hasContentDescription("Send after the current reply")))
        tap(hasTestTag(STOP_TAG))
        assertEquals(listOf("run_1"), recorder.stops)
        assertEquals(0, recorder.sends)
        tap(hasTestTag(SEND_TAG))
        assertEquals(1, recorder.sends)
    }

    @Test
    fun ownSendBringsAReaderToTheNewMessage() {
        host(state(), index = 10)
        val sent = UserMessage("new", "And these photos", steered = false, timestamp = FIXED_NOW, state = SendState.QUEUED, idempotencyKey = "q1", images = listOf(digest(1)))
        ui = ui.copy(storedSends = 1, storedKey = "q1") // the count may reach the screen a frame before the row
        frames(1)
        ui = ui.copy(items = history + sent)
        frames(10)
        assertEquals("new", list.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(0, list.firstVisibleItemScrollOffset)
    }
}

/** The bubble's photos, from the message's own images only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ImageBubbleTest {
    @get:Rule
    val rule = createComposeRule()

    private val opened = ArrayList<ViewerImage>()

    private fun bubble(message: UserMessage, cache: ThumbCache? = thumbs(3), store: ImageStore? = null) {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalThumbCache provides cache, LocalImageStore provides store, LocalImageOpen provides { opened += it }) {
                    Column(Modifier.width(360.dp)) { UserBubble(message, onRetry = {}, onCancel = {}) }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun count(m: SemanticsMatcher) = rule.onAllNodes(m, useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun aBubbleShowsItsPhotosAndOpensTheTappedOne() {
        bubble(UserMessage("u1", "Two screenshots", steered = false, timestamp = FIXED_NOW, images = listOf(digest(1), digest(2))))
        assertEquals(1, count(hasContentDescription("Image 1 of 2")))
        rule.onNode(hasContentDescription("Image 2 of 2"), useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf<ViewerImage>(ViewerImage.Stored(digest(2))), opened)
        assertEquals(1, count(hasText("Two screenshots")))
        assertEquals(1, count(hasContentDescription("Copy")))
    }

    /** A photo-only message that failed keeps Retry and Remove; one that is queued keeps Cancel (R12). */
    @Test
    fun photoOnlyUnsentRowsKeepTheirControls() {
        var message by mutableStateOf(UserMessage("u1", "", steered = false, timestamp = FIXED_NOW, state = SendState.FAILED, idempotencyKey = "f1", images = listOf(digest(1))))
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                CompositionLocalProvider(LocalThumbCache provides thumbs(1)) {
                    Column(Modifier.width(360.dp)) { UserBubble(message, onRetry = {}, onCancel = {}) }
                }
            }
        }
        rule.waitForIdle()
        assertEquals(1, rule.onAllNodes(hasText("Retry") and hasClickAction()).fetchSemanticsNodes().size) // merged: the text is the button's
        assertEquals(1, count(hasContentDescription("Remove message") and hasClickAction()))
        message = message.copy(state = SendState.QUEUED, idempotencyKey = "q1")
        rule.waitForIdle()
        assertEquals(1, count(hasContentDescription("Cancel sending") and hasClickAction()))
    }

    /** An unbound row shows the placeholder, also when the store holds a photo whose digest starts with the server's hint. */
    @Test
    fun placeholderForUnboundRow() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = ImageStore(File(app.filesDir, "bubble-images"), System::currentTimeMillis)
        val stored = runBlocking { store.put(jpeg(picture(64, 48)))!! }
        val text = "See\n\n[Image attached at: /home/h/.hermes/cache/native-inputs/api_${stored.take(32)}.jpg]\n[screenshot]"
        bubble(UserMessage("u1", "See", steered = false, timestamp = FIXED_NOW, images = listOf(null), raw = text), cache = ThumbCache(), store = store)
        assertEquals(1, count(hasContentDescription("Image unavailable")))
        assertEquals(0, count(hasContentDescription("Image 1 of 1")))
        rule.onNode(hasContentDescription("Image unavailable"), useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(emptyList<ViewerImage>(), opened)
    }
}

private const val KEY = "apofis-a"
private const val RUN = "run_1"

/** The view model's side: a picked photo, the image send and its confirmation by the server. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageSendViewModelTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var server: MockWebServer
    private lateinit var db: AppDatabase
    private lateinit var connected: Connected
    private lateinit var follower: RunFollower
    private lateinit var store: ImageStore
    private lateinit var api: HermesApi
    private lateinit var queue: SendQueue
    private lateinit var repo: ChatRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()
    private val vms = ViewModelStore()
    private val created = ArrayList<ChatViewModel>()
    private val release = CountDownLatch(1) // opened by the test only (in tearDown at the latest)
    private val watchdog = java.util.concurrent.atomic.AtomicInteger() // held streams whose wait ran out: each fails the test

    @Volatile private var convert: suspend (Uri) -> Encoded = { Encoded.Ok(jpeg(picture(64, 48))) }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return routes[request.target.substringBefore('?')]?.invoke(request) ?: MockResponse.Builder().code(500).build()
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = ImageStore(File(app.filesDir, "vm-images-${System.nanoTime()}"), System::currentTimeMillis)
        api = HermesApi(server.url("/").toString(), "secret-key")
        lateinit var f: RunFollower
        queue = SendQueue(api, db, { s, r -> f.onRunStarted(s, r) }, System::currentTimeMillis, readImage = store::read, imageSize = store::size)
        repo = ChatRepository(api, db, System::currentTimeMillis, queue)
        f = RunFollower(api, db, repo, scope, delayMs = { delay(minOf(it, 20L)) })
        follower = f
        connected = Connected(
            Credentials(server.url("/").toString(), "secret-key"), api, db, repo, queue, f, AtomicBoolean(true), scope,
            Composer(scope), 0, store, { convert(it) },
        )
    }

    @After
    fun tearDown() {
        release.countDown()
        val jobs = created.map { it.viewModelScope.coroutineContext.job }
        vms.clear()
        runBlocking { withTimeout(60_000) { jobs.joinAll() } }
        follower.pauseAll()
        runBlocking { withTimeout(60_000) { scope.coroutineContext.job.cancelAndJoin() } }
        db.close()
        server.close()
        Dispatchers.resetMain()
        assertEquals("held streams whose watchdog fired", 0, watchdog.get())
    }

    private fun vm(): ChatViewModel = ViewModelProvider.create(vms, viewModelFactory { initializer { ChatViewModel(KEY, connected, kotlinx.coroutines.flow.flowOf(true)) } })
        .get("vm${created.size}", ChatViewModel::class).also { created += it }

    private fun <T> wait(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    private fun ChatViewModel.await(condition: (ChatUiState) -> Boolean): ChatUiState =
        wait { withContext(Dispatchers.Default) { state.first(condition) } }

    private fun ChatViewModel.type(text: String) = onDraftChange(connected.composer.current(KEY).draft, text)

    /** The screen's Send, for the run it shows. */
    private fun ChatViewModel.send() = onSendClick(state.value.live?.runId, state.value.answer?.question)

    private fun addSession() = wait {
        db.sessionDao().upsert(
            SessionEntity(
                key = KEY, currentId = KEY, lineageIds = "", title = "Plans", pinned = false, archived = false, startedAt = 1.0,
                lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
            ),
        )
    }

    /** A ready draft photo whose file is in the store. */
    private fun readyPhoto(): String {
        val d = wait { store.put(jpeg(picture(64, 48)))!! }
        connected.composer.setImage(connected.composer.addImages(KEY, 1).single(), d)
        return d
    }

    private fun json(body: String) = { _: RecordedRequest -> MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build() }

    /** A followed run whose stream stays open until the test ends. */
    private fun liveRun() = wait {
        routes["/v1/runs/$RUN"] = json(
            """{"object":"hermes.run","run_id":"$RUN","status":"running","session_id":"$KEY","admission_id":"adm_1",""" +
                """"execution_generation":3,"output":"","pending_controls":[]}""",
        )
        routes["/v1/runs/$RUN/events"] = {
            if (release.await(10, TimeUnit.SECONDS)) {
                MockResponse.Builder().body(": open\n\n").addHeader("Content-Type", "text/event-stream").build()
            } else {
                watchdog.incrementAndGet() // never a normal answer: tearDown fails the test
                MockResponse.Builder().code(500).build()
            }
        }
        follower.resumeAll()
        db.activeRunDao().upsert(ActiveRunEntity(RUN, KEY, null, "running", 1L))
        db.pendingSendDao().upsert(PendingSendEntity("p1", KEY, "hello", "{}", System.currentTimeMillis(), "sending", RUN, null, attempted = true))
        follower.onRunStarted(KEY, RUN)
    }

    @Test
    fun aPickedPhotoJoinsTheDraftAndCanBeRemoved() {
        val vm = vm()
        vm.onImagesPicked(listOf(Uri.parse("content://picker/1")))
        val shown = vm.await { s -> s.images.size == 1 && s.images.single().digest != null }
        assertNotNull(store.file(shown.images.single().digest!!))
        vm.onImagesLimit()
        assertEquals(ComposerNote(NoteKind.IMAGES_LIMIT), vm.await { it.composerNote != null }.composerNote)
        vm.onRemoveImage(shown.images.single().id)
        vm.await { it.images.isEmpty() }
    }

    @Test
    fun anUnreadablePhotoShowsANote() {
        val vm = vm()
        convert = { throw SecurityException("no grant for this uri") }
        vm.onImagesPicked(listOf(Uri.parse("content://picker/1")))
        val failed = vm.await { s -> s.images.singleOrNull()?.failed == true }
        assertEquals(ComposerNote(NoteKind.IMAGE_FAILED), failed.composerNote)
        assertEquals(ComposerMode.SEND_DISABLED, failed.composer) // a failed photo alone sends nothing
    }

    /**
     * A photo sent and its run followed to the end, the stand-in server answering with the user row as the real one
     * stores it for a run (kind "internal_notification"): the send is confirmed and bound, and the bubble shows the photo.
     */
    @Test
    fun photoSendConfirmsAgainstARunsUserRow() {
        addSession()
        wait { db.sessionDao().upsert(db.sessionDao().get(KEY)!!.copy(existsOnServer = true)) } // the send starts the run directly
        // Empty until the run's events are asked for: the chat's opening read can never see the turn before it is sent.
        routes["/api/sessions/$KEY/messages"] = json("""{"object":"list","session_id":"$KEY","data":[]}""")
        val vm = vm()
        val d = readyPhoto()
        vm.type("Look at this")
        vm.await { it.composer == ComposerMode.SEND && it.draft == "Look at this" }
        val content = "Look at this\n\n[Image attached at: /srv/hermes/cache/documents/native-inputs/$d/api_${d.take(32)}.jpg]\n[screenshot]"
        routes["/v1/runs"] = json("""{"run_id":"$RUN","status":"started","replayed":false}""")
        routes["/v1/runs/$RUN/events"] = {
            // The events request follows the stored send and its active run: only now the server holds the finished turn.
            val now = System.currentTimeMillis() / 1000.0 // the follower confirms a send only by a row from the last minute
            routes["/api/sessions/$KEY/messages"] = json(
                """{"object":"list","session_id":"$KEY","data":[""" +
                    """{"id":10,"role":"user","display_kind":"internal_notification","content":${kotlinx.serialization.json.JsonPrimitive(content)},"timestamp":$now},""" +
                    """{"id":11,"role":"assistant","content":"A cat.","timestamp":$now}]}""",
            )
            MockResponse.Builder().body(": open\n\nid: 0\ndata: {\"event\":\"run.completed\",\"seq\":0}\n\n")
                .addHeader("Content-Type", "text/event-stream").build()
        }
        wait { follower.resumeAll() } // as at app start: the follower follows the runs it is told of
        assertTrue(vm.send())

        // Settled: the follower attached to the run and its active row is gone (removed in the settling transaction).
        wait {
            withContext(Dispatchers.IO) {
                while (requests.none { it.target.startsWith("/v1/runs/$RUN/events") } || db.activeRunDao().get(RUN) != null) delay(10)
            }
        }
        assertEquals(emptyList<String>(), wait { db.pendingSendDao().rows(KEY) }.map { "${it.state} ${it.error}" }) // confirmed, not unconfirmed
        assertEquals(listOf(10L to d), wait { db.imageBindingDao().forSession(KEY) }.map { it.messageId to it.digests })
        // The settled screen, not an earlier one: the run is over and the one user bubble already shows its bound photo.
        val done = vm.await { s ->
            s.live == null && s.items.any { it.key == "r11" } && s.items.filterIsInstance<UserMessage>().singleOrNull()?.images == listOf<String?>(d)
        }
        val bubble = done.items.filterIsInstance<UserMessage>().single() // no pending bubble beside it, so no Retry
        assertEquals("u10", bubble.key)
        assertEquals("Look at this", bubble.text)
        assertEquals(SendState.SENT, bubble.state)
        assertEquals(listOf<String?>(d), bubble.images)
    }

    @Test
    fun aPhotoSentDuringARunIsQueuedNotSteered() {
        addSession()
        val vm = vm()
        liveRun()
        vm.await { it.live != null }
        val d = readyPhoto()
        vm.type("after this")
        vm.await { it.composer == ComposerMode.SEND_AFTER && it.draft == "after this" }
        assertTrue(vm.send())
        val sent = vm.await { s -> s.items.any { it is UserMessage && it.text == "after this" } }
        val row = sent.items.filterIsInstance<UserMessage>().single { it.text == "after this" }
        assertEquals(SendState.QUEUED, row.state)
        assertFalse(row.steered)
        assertEquals(listOf<String?>(d), row.images)
        assertTrue(requests.none { it.target.contains("/steer") })
    }
}

/** The composer with draft photos, a message with photos, a message of photos only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ImageSendScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun composer_draft_images() = rule.shot("composer_draft_images") {
        CompositionLocalProvider(LocalThumbCache provides thumbs(2)) {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                Text(
                    "The composer floats over the end of the conversation, with the photos of the draft above the field.",
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Composer(
                    "Why does the build fail here?", ComposerMode.SEND_DISABLED, { _, _ -> }, { false }, {}, Modifier.align(Alignment.BottomCenter),
                    images = listOf(DraftImage(1, digest(1)), DraftImage(4, null, failed = true), DraftImage(3, null), DraftImage(2, digest(2))), // the failed tile inside the frame
                )
            }
        }
    }

    @Composable
    private fun Bubble(message: UserMessage) {
        CompositionLocalProvider(LocalThumbCache provides thumbs(3)) {
            Column(Modifier.width(360.dp).background(MaterialTheme.colorScheme.surface)) {
                UserBubble(message, onRetry = {}, onCancel = {})
            }
        }
    }

    @Test
    fun user_bubble_images() = rule.shot("user_bubble_images") {
        Bubble(UserMessage("u1", "Here are the three screens where it fails.", steered = false, timestamp = FIXED_NOW, images = listOf(digest(1), digest(2), digest(3))))
    }

    @Test
    fun user_images_only() = rule.shot("user_images_only") {
        Bubble(UserMessage("u1", "", steered = false, timestamp = FIXED_NOW, images = listOf(digest(1), null)))
    }
}
