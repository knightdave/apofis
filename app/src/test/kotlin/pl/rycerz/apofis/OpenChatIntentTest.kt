package pl.rycerz.apofis

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import javax.crypto.KeyGenerator
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeOutboxEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.chatUri
import pl.rycerz.apofis.notify.ensureChannels
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

/** A notification tap opens only a chat of this phone's current connection; anything else is ignored. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class OpenChatIntentTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var container: AppContainer

    @Before
    fun setUp() = runTest {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, CredentialStore(app) { key }) { db }
        ensureChannels(app)
        session("apofis-a")
        session("apofis-hidden", hidden = true)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun session(k: String, hidden: Boolean = false) = db.sessionDao().upsert(
        SessionEntity(k, k, "", "Title $k", pinned = false, archived = false, startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true, hidden = hidden),
    )

    private fun view(uri: Uri) = Intent(Intent.ACTION_VIEW, uri).setClassName(app, OPEN_CHAT) // as a notification tap
    private fun view(uri: String) = view(Uri.parse(uri))

    private suspend fun post(k: String, run: String = "run_$k", started: Long = 1) {
        container.notifier.notice(k, run, started, Notice.FINISHED, "run:$run", container.epoch(), replay = false)
        container.notifier.idle()
    }

    @Test
    fun aTapSelectsItsChatAndCancelsTheNotification() = runTest {
        post("apofis-a")
        assertEquals(1, nm.activeNotifications.size)

        assertTrue(container.openChat(view(chatUri(container.epoch(), "apofis-a"))))
        container.notifier.idle()

        assertEquals(container.epoch() to "apofis-a", container.chatToOpen.value)
        assertTrue(nm.activeNotifications.isEmpty())
    }

    @Test
    fun theChatOnScreenIsNotNotified() = runTest {
        post("apofis-a")
        container.chatShown(container.epoch(), "apofis-a", true, this@OpenChatIntentTest)
        container.notifier.idle()
        assertTrue(nm.activeNotifications.isEmpty())
        post("apofis-a", "run_2", started = 2)
        assertTrue(nm.activeNotifications.isEmpty())

        container.chatShown(container.epoch(), "apofis-a", false, this@OpenChatIntentTest) // the activity stopped
        post("apofis-a", "run_3", started = 3)
        assertEquals(1, nm.activeNotifications.size)
    }

    // The system can start the app again while the old activity is still stopping.
    @Test
    fun aStoppingActivityLeavesTheChatAnotherOneShows() = runTest {
        val old = Any()
        val new = Any()
        container.chatShown(container.epoch(), "apofis-a", true, new)
        container.chatShown(container.epoch(), "apofis-a", true, old) // the old one may load its chat last
        container.chatShown(container.epoch(), "apofis-a", false, old)

        post("apofis-a")

        assertTrue(nm.activeNotifications.isEmpty())
    }

    @Test
    fun aTapIsLeftForTheDrawerOfItsOwnConnection() = runTest {
        container.connect(Credentials("https://a.example/", "key-a"))
        session("apofis-a")
        val old = container.connected()!!
        var oldOpened = 0
        backgroundScope.launch { container.consumeTaps(old, { _, current -> current() }) { oldOpened++ } } // not yet replaced
        container.connect(Credentials("https://a.example/", "key-b")) // same server: the chat stays
        val new = container.connected()!!

        assertTrue(container.openChat(view(chatUri(container.epoch(), "apofis-a"))))
        testScheduler.runCurrent() // the old drawer's collector runs first
        assertEquals(container.epoch() to "apofis-a", container.chatToOpen.value)
        assertEquals(0, oldOpened)

        var newOpened = 0
        backgroundScope.launch { container.consumeTaps(new, { _, current -> current() }) { newOpened++ } }
        testScheduler.runCurrent()
        assertEquals(1, newOpened)
        assertNull(container.chatToOpen.value)
    }

    @Test
    fun aStartWithoutAConnectionPostsNothingAndDropsOldNotifications() = runTest {
        post("apofis-a") // posted under the current epoch
        app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit()
            .putLong("connection_epoch", container.epoch() + 1).commit() // a switch moved on, then the process died
        db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r", "apofis-a", "r", 1, "FINISHED", container.epoch(), 0))

        val next = AppContainer(app, CredentialStore(app) { key }) { db } // no usable credentials
        next.notifier // its observer runs for the container's life: not the start's work
        val before = next.scope.coroutineContext.job.children.toSet()
        assertNull(next.load())
        (next.scope.coroutineContext.job.children.toSet() - before).forEach { it.join() } // the start's cleanup

        assertTrue(nm.activeNotifications.isEmpty())
    }

    @Test
    fun everythingElseIgnored() = runTest {
        val g = container.epoch()
        post("apofis-a")
        val ignored = listOf(
            view(chatUri(g + 1, "apofis-a")), // another connection
            view(chatUri(g, "apofis-missing")), // deleted, or never here
            view(chatUri(g, "apofis-hidden")),
            view("apofis://chat/$g/apofis-a?x=1"),
            view("https://chat/$g/apofis-a"),
            Intent(Intent.ACTION_MAIN, chatUri(g, "apofis-a")),
        )
        for (intent in ignored) assertFalse(intent.toString(), container.openChat(intent))
        container.notifier.idle()

        assertNull(container.chatToOpen.value)
        assertEquals(1, nm.activeNotifications.size)
    }

    @Test
    fun previousConnectionTapIgnoredAndSwitchClears() = runTest {
        container.connect(Credentials("https://a.example/", "key-a"))
        session("apofis-a")
        val old = container.epoch()
        post("apofis-a")
        db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r", "apofis-a", "r", 1, "FINISHED", old, 0))
        assertTrue(container.openChat(view(chatUri(old, "apofis-a")))) // a tap not yet consumed by the chat route

        container.connect(Credentials("https://a.example/", "key-b")) // same server, new key: the chats stay

        assertEquals("Title apofis-a", db.sessionDao().get("apofis-a")!!.title)
        assertTrue(nm.activeNotifications.isEmpty())
        assertTrue(db.noticeOutboxDao().all(old).isEmpty())
        assertNull(container.chatToOpen.value)
        assertFalse(container.openChat(view(chatUri(old, "apofis-a"))))
    }
}
