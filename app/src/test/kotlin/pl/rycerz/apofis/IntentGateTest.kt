package pl.rycerz.apofis

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.notify.Notice
import pl.rycerz.apofis.notify.chatUri
import pl.rycerz.apofis.speech.SpeechPhase
import pl.rycerz.apofis.speech.SpeechWay

private const val CHAT = "apofis-b"

/** MainActivity acts on a notification tap through the non-exported alias only; the decision is [gate]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class IntentGateTest {
    private val app = ApplicationProvider.getApplicationContext<ApofisApp>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val db = Room.databaseBuilder(app, AppDatabase::class.java, "apofis.db").allowMainThreadQueries().build() // the container's file
    private var activity: ActivityController<MainActivity>? = null

    private fun uri() = chatUri(app.container.epoch(), CHAT)
    private fun tap() = Intent(Intent.ACTION_VIEW, uri()).setClassName(app, OPEN_CHAT)
    private fun explicit() = Intent(Intent.ACTION_VIEW, uri()).setClass(app, MainActivity::class.java)

    @Before
    fun setUp() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db.sessionDao().upsert(SessionEntity(CHAT, CHAT, "", "Title", false, false, 1.0, null, 1, null, false, existsOnServer = true))
    }

    @After
    fun tearDown() {
        activity?.pause()?.stop()?.destroy()
        db.close()
    }

    private fun assertOpened() {
        repeat(1_000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (app.container.chatToOpen.value == null) Thread.sleep(10)
        }
        assertEquals(app.container.epoch() to CHAT, app.container.chatToOpen.value)
        runBlocking { app.container.notifier.idle() }
        assertNull(nm.activeNotifications.firstOrNull { it.tag == CHAT })
        app.container.chatOpened(app.container.chatToOpen.value!!)
    }

    private fun notifyChat() = runBlocking {
        app.container.notifier.notice(CHAT, "run_1", 1, Notice.FINISHED, "run:run_1", app.container.epoch(), replay = false)
        app.container.notifier.idle()
        assertNotNull(nm.activeNotifications.firstOrNull { it.tag == CHAT })
    }

    @Test
    fun aTapThroughTheAliasOpensItsChatColdAndWarm() {
        notifyChat()
        activity = Robolectric.buildActivity(MainActivity::class.java, tap()).setup()
        assertOpened()
        assertNull(activity!!.get().intent.action) // handed over once: a later reader sees a plain start

        activity!!.newIntent(tap())
        assertOpened()
    }

    @Test
    fun onlyAFreshTapThroughTheAliasPassesTheGate() {
        assertTrue(gate(tap(), fresh = true, app.packageName))
        assertFalse("recreated", gate(tap(), fresh = false, app.packageName))
        for (intent in listOf(
            tap().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
            explicit(),
            Intent(Intent.ACTION_VIEW, uri()), // implicit
            Intent(Intent.ACTION_VIEW, uri()).setClassName("com.example", OPEN_CHAT),
            Intent("xyz.example.OPEN", uri()).setClassName(app, OPEN_CHAT),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClass(app, MainActivity::class.java),
        )) {
            assertFalse(intent.toString(), gate(intent, fresh = true, app.packageName))
        }
    }

    @Test
    fun leavingTheAppEndsARecordingAndAReadingAndTurningThePhoneDoesNot() {
        activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        val idle = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)) }
        app.container.readAloud.start(CHAT, "r1", "A reply.", SpeechWay.PHONE)
        app.container.speech.start(CHAT, SpeechWay.PHONE)
        idle()
        val service = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        service.triggerOnPartialResults(Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("Clean the disk")) })
        activity!!.configurationChange(Configuration(app.resources.configuration).apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
        idle()
        service.triggerOnEndOfSegmentedSession() // the service ends by itself: listening goes on
        idle()
        assertEquals(SpeechPhase.LISTENING, app.container.composer.current(CHAT).speech?.phase)
        assertEquals("r1", app.container.readAloud.now.value?.reply)
        activity!!.pause().stop()
        idle()
        assertNull(app.container.readAloud.now.value)
        service.triggerOnEndOfSegmentedSession()
        idle()
        assertEquals(SpeechPhase.STOPPED, app.container.composer.current(CHAT).speech?.phase)
        activity!!.destroy()
        activity = null
    }

    @Test
    fun aRestoredActivityHandsNothingOver() {
        // A rotation or a restore delivers the old tap again, with saved state. An intent the activity leaves as it
        // came was not handed over: it replaces every one it acts on.
        activity = Robolectric.buildActivity(MainActivity::class.java, tap()).setup(Bundle())
        assertEquals(Intent.ACTION_VIEW, activity!!.get().intent.action)
        assertNull(app.container.chatToOpen.value)
    }

    @Test
    fun aliasNotExported() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, OPEN_CHAT), 0)
        assertFalse(info.exported)
        assertEquals(MainActivity::class.java.name, info.targetActivity)
        // No activity takes a chat VIEW from outside.
        assertNull(app.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, uri()), 0))
    }
}
