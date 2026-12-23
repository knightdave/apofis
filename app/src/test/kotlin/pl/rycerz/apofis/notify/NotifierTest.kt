package pl.rycerz.apofis.notify

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pl.rycerz.apofis.OPEN_CHAT
import pl.rycerz.apofis.R
import pl.rycerz.apofis.db.ActiveRunEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeOutboxEntity
import pl.rycerz.apofis.db.SessionEntity

private const val A = "apofis-a"
private const val B = "apofis-b"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class NotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val prefs = app.getSharedPreferences("notify-test", Context.MODE_PRIVATE)
    @Volatile private var gen = 5L
    @Volatile private var visible: String? = null
    private lateinit var notifier: Notifier

    @Before
    fun setUp() = runTest {
        prefs.edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ensureChannels(app)
        // "Aa" and "BB" have the same hash code.
        for (k in listOf(A, B, "Aa", "BB")) chat(k)
    }

    @After
    fun tearDown() = db.close()

    private fun TestScope.start(): Notifier = Notifier(app, prefs, db, { gen }, { it == visible }, backgroundScope).also { notifier = it }

    private suspend fun chat(key: String, hidden: Boolean = false) = db.sessionDao().upsert(
        SessionEntity(key, key, "", "Chat $key", pinned = false, archived = false, startedAt = 1.0, lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true, hidden = hidden),
    )

    private fun active(): List<StatusBarNotification> = nm.activeNotifications.toList()
    private fun shown(key: String): Notification? = active().singleOrNull { it.tag == key }?.notification
    private fun text(key: String) = shown(key)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun str(id: Int) = app.getString(id)
    private fun silent(n: Notification) = n.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY && n.group != null
    private fun loud(key: String) = shown(key)?.let { !silent(it) } == true
    private fun dismiss(key: String) = nm.cancel(key, active().single { it.tag == key }.id)

    private suspend fun finish(key: String, run: String, started: Long, notice: Notice = Notice.FINISHED, generation: Long = gen) {
        notifier.notice(key, run, started, notice, "run:$run", generation, replay = false)
        notifier.idle()
    }

    private suspend fun ask(key: String, run: String, started: Long, request: String) {
        if (db.activeRunDao().get(run) == null) db.activeRunDao().upsert(ActiveRunEntity(run, key, null, "waiting_for_approval", started))
        notifier.notice(key, run, started, Notice.NEEDS_ANSWER, "req:$run:$request", gen, replay = false)
        notifier.idle()
    }

    private suspend fun row(key: String, run: String, started: Long) =
        db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:$run", key, run, started, Notice.FINISHED.name, gen, 0))

    private suspend fun rows() = db.noticeOutboxDao().all(gen)

    @Test
    fun aReplyOrFailureIsToldWithTheChatTitleAndNoMessageText() = runTest {
        start()
        finish(A, "run_a", 1)
        finish(B, "run_b", 1, Notice.FAILED)
        ask("Aa", "run_c", 1, "r1")
        assertEquals("Chat $A", shown(A)!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            listOf(R.string.notif_reply_finished, R.string.notif_reply_failed, R.string.notif_needs_answer).map(::str),
            listOf(A, B, "Aa").map(::text),
        )
        assertEquals(listOf(CHANNEL_REPLIES, CHANNEL_REPLIES, CHANNEL_ANSWERS), listOf(A, B, "Aa").map { shown(it)!!.channelId })
        for (k in listOf(A, B, "Aa")) { // on the lock screen: neither the title nor what happened
            val n = shown(k)!!
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            assertEquals(str(R.string.app_name), n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(str(R.string.notif_public), n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        }
    }

    @Test
    fun aTapOpensItsOwnChatAndOpeningItRemovesTheNotification() = runTest {
        start()
        finish("Aa", "run_1", 1)
        finish("BB", "run_2", 1)
        assertNotEquals(shown("Aa")!!.contentIntent, shown("BB")!!.contentIntent)
        for (key in listOf("Aa", "BB")) {
            val s = shadowOf(shown(key)!!.contentIntent)
            assertTrue(s.flags and PendingIntent.FLAG_IMMUTABLE != 0)
            assertEquals(chatUri(gen, key), s.savedIntent.data)
            assertEquals(ComponentName(app, OPEN_CHAT), s.savedIntent.component)
            assertTrue("gone once tapped", shown(key)!!.flags and Notification.FLAG_AUTO_CANCEL != 0)
        }
        notifier.cancel("Aa", gen)
        notifier.idle()
        assertEquals(listOf("BB"), active().map { it.tag })
    }

    @Test
    fun aReplyIsToldOnce() = runTest {
        start()
        finish(A, "run_a", 1)
        dismiss(A)
        finish(A, "run_a", 1) // a duplicate read
        notifier.replayOutbox(gen)
        assertTrue(active().isEmpty())
    }

    @Test
    fun aReplyCutOffByProcessDeathComesBackSilently() = runTest {
        start()
        row(A, "run_a", 1) // stored, and the process died before it was told
        notifier.replayOutbox(gen)
        assertTrue(silent(shown(A)!!))
        assertTrue(rows().isEmpty())
    }

    @Test
    fun nothingIsToldForTheChatOnScreen() = runTest {
        start()
        visible = A
        row(A, "run_a", 1)
        finish(A, "run_a", 1)
        ask(A, "run_b", 2, "r1")
        visible = null
        ask(A, "run_b", 2, "r1") // seen then, so not told later
        notifier.replayOutbox(gen)
        assertTrue(active().isEmpty())
    }

    @Test
    fun blockedNotificationsStayBlockedAndAreNotKeptForLater() = runTest {
        start()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        row(A, "run_1", 1)
        finish(A, "run_1", 1)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        nm.deleteNotificationChannel(CHANNEL_REPLIES)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_REPLIES, "x", NotificationManager.IMPORTANCE_NONE))
        row(A, "run_2", 2)
        finish(A, "run_2", 2)
        ask(B, "run_b", 1, "r1") // the answers channel is still allowed
        assertEquals(listOf(B), active().map { it.tag })
        assertTrue(rows().isEmpty())
    }

    @Test
    fun nothingOlderReplacesANewerNotification() = runTest {
        start()
        row(A, "run_a", 1) // an earlier run's finish that was never posted
        ask(A, "run_b", 2, "r1")
        notifier.replayOutbox(gen)
        assertEquals(str(R.string.notif_needs_answer), text(A))
        finish(A, "run_b", 2)
        ask(A, "run_b", 2, "r2") // a read that began before the finish
        assertEquals(str(R.string.notif_reply_finished), text(A))
    }

    @Test
    fun aQuestionAlertsOncePerRequest() = runTest {
        start()
        ask(A, "run_a", 1, "pA")
        assertTrue(loud(A))
        dismiss(A)
        ask(A, "run_a", 1, "pA")
        assertNull(shown(A))
        ask(A, "run_a", 1, "pB")
        assertTrue(loud(A))
        val first = shadowOf(nm).getNotification(A, active().single().id)
        start() // a new process
        ask(A, "run_a", 1, "pB")
        assertTrue("not posted again", first === shadowOf(nm).getNotification(A, active().single().id))
    }

    @Test
    fun aQuestionThatCouldNotBePostedIsTriedAgain() = runTest {
        start()
        notifier.beforePost = { error("the post failed") }
        ask(A, "run_a", 1, "p1") // never throws: the next check reads the run again
        assertNull(shown(A))
        notifier.beforePost = {}
        ask(A, "run_a", 1, "p1")
        assertTrue(loud(A))
    }

    @Test
    fun anAnsweredQuestionIsRemovedOrNeverShown() = runTest {
        start()
        ask(A, "run_a", 1, "p1")
        notifier.clearNeedsAnswer(A, "run_a", gen)
        assertNull(shown(A))
        db.activeRunDao().upsert(ActiveRunEntity("run_b", B, null, "completed", 1))
        ask(B, "run_b", 1, "p1") // the run ended meanwhile
        assertNull(shown(B))
    }

    @Test
    fun aQuestionGoesWithAFinishThatMayNotBeShown() = runTest {
        start()
        ask(A, "run_a", 1, "p1")
        nm.deleteNotificationChannel(CHANNEL_REPLIES)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_REPLIES, "x", NotificationManager.IMPORTANCE_NONE))
        finish(A, "run_a", 1)
        assertTrue(active().isEmpty())
    }

    @Test
    fun aQuestionOfARunThatEndedWhileTheAppWasDeadGoes() = runTest {
        start()
        ask(A, "run_a", 1, "r1")
        ask(B, "run_b", 1, "r1")
        db.activeRunDao().delete("run_a")
        start().replayOutbox(gen)
        assertNull(shown(A))
        assertNotNull(shown(B))
    }

    @Test
    fun aDeletedOrHiddenChatLosesItsNotification() = runTest {
        start()
        finish(A, "run_a", 1)
        finish(B, "run_b", 1)
        db.sessionDao().delete(A)
        chat(B, hidden = true)
        withContext(Dispatchers.IO) { // Room tells of the change on its own thread
            repeat(2000) {
                notifier.idle()
                if (active().isEmpty()) return@withContext
                Thread.sleep(5)
            }
            fail("still shown: ${active().map { it.tag }}")
        }
    }

    @Test
    fun aServerSwitchRemovesEverythingOfTheOldOne() = runTest {
        start()
        finish(A, "run_a", 1)
        ask(B, "run_b", 1, "r1")
        row(A, "run_c", 2)
        notifier.switchEpoch { gen = 6 }
        finish(A, "run_c", 2, generation = 5) // a late hand-over of the old connection
        assertTrue(active().isEmpty())
        assertTrue(db.noticeOutboxDao().all(5).isEmpty())
    }
}
