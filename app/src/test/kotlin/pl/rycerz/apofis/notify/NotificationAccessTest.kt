package pl.rycerz.apofis.notify

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class NotificationAccessTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val prefs = app.getSharedPreferences("notify-access-test", Context.MODE_PRIVATE)
    private val asks = mutableListOf<String>()

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        ensureChannels(app)
    }

    private fun access() = notificationAccess(app, prefs)
    /** The first send's decision; a true one is launched (the UI's part). */
    private fun ask() = takeNotificationAsk(app, prefs).also { if (it) asks += Manifest.permission.POST_NOTIFICATIONS }

    @Test
    @Config(sdk = [37])
    fun notificationsAreAskedForOnceEver() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(Runtime.NEVER_ASKED, access().runtime)

        assertTrue(ask()) // the first send
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), asks)
        assertEquals(Runtime.DENIED, access().runtime) // the dialog was declined

        assertFalse(ask()) // never again, also not on later sends
        assertEquals(1, asks.size)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) // allowed later in system settings
        assertEquals(Runtime.GRANTED, access().runtime)
    }

    @Test
    @Config(sdk = [37])
    fun whatWasGrantedByTheFirstSendIsNeverAskedAbout() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(ask())
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS) // taken back later
        assertFalse(ask())
    }

    @Test
    @Config(sdk = [37])
    fun appAndChannelStatesSeparate() {
        assertEquals(NotificationAccess(Runtime.NEVER_ASKED, appEnabled = true, repliesEnabled = true, answersEnabled = true), access())

        shadowOf(nm).setNotificationsEnabled(false)
        assertEquals(NotificationAccess(Runtime.NEVER_ASKED, appEnabled = false, repliesEnabled = true, answersEnabled = true), access())
        shadowOf(nm).setNotificationsEnabled(true)

        nm.deleteNotificationChannel(CHANNEL_ANSWERS)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ANSWERS, "x", NotificationManager.IMPORTANCE_NONE))
        assertEquals(NotificationAccess(Runtime.NEVER_ASKED, appEnabled = true, repliesEnabled = true, answersEnabled = false), access())
    }
}
