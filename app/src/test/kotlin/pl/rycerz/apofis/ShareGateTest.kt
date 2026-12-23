package pl.rycerz.apofis

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.MessageEntity
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.share.SHARED_A
import pl.rycerz.apofis.share.SHARED_T
import pl.rycerz.apofis.share.Share
import pl.rycerz.apofis.share.ShareFixture

private const val TMP = "apofis-tmp-1"

/**
 * A share is the third kind of intent MainActivity acts on ([shareGate]), under the same two conditions as a tap: fresh
 * and not replayed from Recents. Before Accept it changes nothing: the activity cases run the app's real, disconnected
 * container (no keystore under Robolectric); the connected cases run the chat route over a container of their own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ShareGateTest : ShareFixture() {
    private val apofis get() = app as ApofisApp
    private val shareSlot get() = apofis.container.pendingShare

    private fun send(text: String = "hello") =
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).setClass(app, MainActivity::class.java)

    private var activity: ActivityController<MainActivity>? = null

    /** Runs [body] with the app's own container over its database file, seeded with an open temporary chat. */
    private fun withActivity(body: () -> Unit) {
        val file = Room.databaseBuilder(app, AppDatabase::class.java, "apofis.db").allowMainThreadQueries().build()
        try {
            bounded {
                file.sessionDao().upsert(SessionEntity(TMP, TMP, "", "Title", false, false, 1.0, null, 1, null, false, existsOnServer = true))
                file.messageDao().insertAll(listOf(MessageEntity(TMP, 0, 1, "user", null, "hello", null, null, null, null, 1.0, null)))
            }
            apofis.container.preferences.lastChat = TMP
            body()
        } finally {
            activity?.pause()?.stop()?.destroy()
            file.close()
        }
    }

    /** The share the activity offered, once its read has ended; null when it offered none. */
    private fun offered(): Share? {
        val job = apofis.container.shareJob ?: return null
        runBlocking { withTimeout(10_000) { job.join() } }
        shadowOf(Looper.getMainLooper()).idle()
        return shareSlot.value
    }

    /**
     * The route's own start-up requests in this fixture, by method and path: none. The lifecycle is not started, so the
     * follower streams nothing, and a chat whose history is stored shows it without a fetch. The positive completion
     * point is that history drawn on the chat screen; from then on the request log must not grow, GET included.
     */
    private fun startedQuietly(key: String) {
        waitSelected { it == key }
        waitVisible("hello") // the stored message of [key]: its screen has loaded
        rule.waitForIdle()
        bounded { settled() }
        assertEquals(emptyList<String>(), lines())
    }

    @Test
    fun shareWhileTemporaryReplyRunsChangesNothingBeforeAccept() = inRoute(SHARED_T, {
        session(SHARED_T, onServer = true)
        message(SHARED_T)
        run(SHARED_T, "run-1")
    }) {
        startedQuietly(SHARED_T)
        val before = tables()
        container.offerShare(checkNotNull(shareGate(send("warm"), fresh = true))) // as onNewIntent hands it over
        waitVisible(str(R.string.share_deletes_temporary))
        assertTrue(visible("warm"))
        rule.waitForIdle()
        assertEquals(SHARED_T, drawer().selected.value)
        assertEquals(emptyList<String>(), lines()) // no request of any method
        assertEquals(before, tables())

        rule.onNodeWithText(str(R.string.share_cancel)).performClick()
        waitGone(str(R.string.share_title))
        rule.waitForIdle()
        bounded { settled() }
        assertEquals(SHARED_T, drawer().selected.value)
        assertEquals(emptyList<String>(), lines())
        assertEquals(before, tables())
        assertEquals(1, bounded { db.activeRunDao().allForSession(SHARED_T) }.size)
    }

    /** Accept into a fresh chat from an ordinary one sends nothing at all: no create, no run, no read. */
    @Test
    fun shareAcceptedFromOrdinaryChatSendsNothing() = inRoute(SHARED_A, {
        session(SHARED_A, onServer = true)
        message(SHARED_A)
    }) {
        startedQuietly(SHARED_A)
        container.offerShare(checkNotNull(shareGate(send("into a new chat"), fresh = true)))
        waitVisible(str(R.string.share_title))
        rule.onNodeWithText(str(R.string.share_accept)).performClick()
        val k = waitSelected { it != null && it != SHARED_A }
        rule.waitUntil(10_000) { container.composer.current(k).draft == "into a new chat" } // the fill, which is text only
        waitVisible("into a new chat")
        rule.waitForIdle()
        bounded { settled() }
        assertEquals(emptyList<String>(), lines())
    }

    @Test
    fun aShareIsTakenOnceAndNotAgainAfterRecreationOrFromRecents() {
        val replayed = send().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(shareGate(send(), fresh = false))
        assertNull(shareGate(replayed, fresh = true))
        withActivity {
            activity = Robolectric.buildActivity(MainActivity::class.java, send()).setup() // a cold start from the share sheet
            val share = checkNotNull(offered())
            assertEquals("hello", share.text)
            assertNull(activity!!.get().intent.action) // handed over once
            apofis.container.cancelShare(share.version)
            activity!!.pause().stop().destroy()

            // A rotation or a restore delivers the old share again, with saved state.
            activity = Robolectric.buildActivity(MainActivity::class.java, send()).setup(Bundle())
            activity!!.newIntent(replayed)
            assertNull(offered())
        }
    }
}
