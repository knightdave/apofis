package pl.rycerz.apofis.push

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val ACTION = "org.unifiedpush.android.connector."
private const val OTHER = "com.example.other"
private const val ACK = "org.unifiedpush.android.distributor.MESSAGE_ACK"

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = Application::class) // no app start-up work racing the tests
class PushReceiverTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val log = EventLog()
    private var commitsSucceed = true
    private val prefs = FakePrefs { commitsSucceed }
    private var wakes = 0
    private val sink = PushSink { _, _ -> wakes++; true }
    private val ctx = LogContext(app, log, prefs, sink)
    private var scheduled = 0
    private val server = FakeServer("https://a.example/")

    @Before
    fun setUp() {
        resetConnectorStore(app)
        installDistributor(app, NTFY_PACKAGE)
        installDistributor(app, OTHER)
    }

    private fun TestScope.registrar() =
        PushRegistrar(ctx, prefs, { FakeRecordApi(server) }, { 0L }, { 0L }, backgroundScope, TestPolicy(), RealUnifiedPush)

    /** Turns push on through the real connector and returns the token ntfy was given. */
    private suspend fun TestScope.enabled(): Pair<PushRegistrar, String> {
        val r = registrar()
        r.enableNow()
        return r to ctx.sent.last { it.action == "org.unifiedpush.android.distributor.REGISTER" }.getStringExtra("token")!!
    }

    private fun intent(action: String, token: String, build: Intent.() -> Unit = {}) =
        Intent(ACTION + action).setPackage(app.packageName).putExtra("token", token).apply(build)

    private fun deliver(i: Intent, to: Context = ctx) {
        ctx.sent.clear()
        PushReceiver().receive(to, i, finish = {}, schedule = { scheduled++ })
    }

    private fun message(token: String) = intent("MESSAGE", token) { putExtra("bytesMessage", """{"session_id":"apofis-x"}""".toByteArray()); putExtra("id", "m2") }

    @Test
    fun theAddressIsStoredAndAPushWakesTheApp() = runTest {
        val (_, token) = enabled()
        val endpoint = intent("NEW_ENDPOINT", token) { putExtra("endpoint", VALID); putExtra("id", "m1") }
        deliver(endpoint)
        assertEquals(VALID, prefs.disk[Keys.ENDPOINT_NEW])
        assertTrue(ctx.sent.any { it.action == ACK })
        deliver(endpoint) // ntfy repeats it: nothing new to publish
        assertEquals(1, scheduled)
        deliver(message(token))
        assertEquals(1, wakes)
        assertFalse("nothing of the push body is kept", "apofis-x" in prefs.all.values.joinToString())
    }

    @Test
    fun anAddressThatCannotBeStoredIsNotAcknowledgedAndNotShownAsOn() = runTest {
        val (r, token) = enabled()
        ctx.registrar = r
        deliver(intent("NEW_ENDPOINT", token) { putExtra("endpoint", VALID) })
        r.publishPending()
        commitsSucceed = false
        deliver(intent("NEW_ENDPOINT", token) { putExtra("endpoint", VALID2); putExtra("id", "m1") })
        assertTrue(ctx.sent.none { it.action == ACK })
        assertEquals(PushState.Registering, r.ui.value.state)
        commitsSucceed = true
        r.publishPending()
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun ntfyDroppingTheRegistrationTurnsPushOffAndNoOtherAppGetsIt() = runTest {
        for (action in listOf("UNREGISTERED", "REGISTRATION_FAILED")) {
            resetConnectorStore(app)
            val (r, token) = enabled()
            deliver(intent(action, token) { putExtra("newDistributor", OTHER); putExtra("reason", "NETWORK") })
            assertTrue(ctx.sent.none { it.`package` == OTHER })
            r.publishPending()
            assertEquals(action, PushState.Off, r.ui.value.state)
        }
        resetConnectorStore(app)
        val (_, token) = enabled()
        deliver(intent("TEMP_UNAVAILABLE", token) { putExtra("newDistributor", OTHER) })
        assertTrue("a distributor migration is not followed", ctx.sent.isEmpty())
    }

    @Test
    fun aBroadcastWithTheWrongTokenOrFromAnOldConnectionDoesNothing() = runTest {
        val (_, token) = enabled()
        fun deliverAll(t: String) {
            val before = prefs.all.toMap()
            for (action in listOf("NEW_ENDPOINT", "UNREGISTERED", "MESSAGE")) {
                deliver(intent(action, t) { putExtra("endpoint", VALID); putExtra("bytesMessage", byteArrayOf(1)); putExtra("id", "m1") })
                assertTrue(action, ctx.sent.isEmpty())
            }
            assertEquals(before, prefs.all.toMap())
            assertEquals(0, wakes)
        }
        deliverAll("not-a-token")
        app.getSharedPreferences(pl.rycerz.apofis.CACHE_PREFS, Context.MODE_PRIVATE).edit().putLong(pl.rycerz.apofis.CONNECTION_EPOCH, 1).commit()
        deliverAll(token)
    }

    @Test
    fun onlyOurReceiverIsDeclared() {
        for (action in listOf("MESSAGE", "UNREGISTERED", "NEW_ENDPOINT", "REGISTRATION_FAILED", "TEMP_UNAVAILABLE")) {
            val found = app.packageManager.queryBroadcastReceivers(Intent(ACTION + action).setPackage(app.packageName), 0)
            assertEquals(action, listOf(PushReceiver::class.java.name), found.map { it.activityInfo.name })
        }
    }

    @Test
    fun aPushSurvivesProcessDeathRightAfterItWasAcknowledged() = runTest {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val (_, token) = enabled()
        val dying = object : PushSink {
            override fun onPush(context: Context, epoch: Long) = Wake.onPush(context, epoch)
            override fun recover(context: Context) = throw Death() // before the job is scheduled
        }
        val withWake = LogContext(app, log, prefs, dying)
        runCatching { deliver(message(token), to = withWake) }
        assertTrue(withWake.sent.any { it.action == ACK })
        recoverPush(app, Wake) // the next process start
        Wake.idle()
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(WAKE_WORK).get().size)
    }

    @Test
    fun theTestPushSaysThatItArrived() = runTest {
        val (r, token) = enabled()
        val answering = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("ok")
                .body("".toResponseBody()).build()
        }.build()
        val test = TestPush({ 0L }, answering) { it }
        assertTrue(test.send(VALID, r.ui.value.testOwner!!))
        deliver(message(token), to = LogContext(app, log, prefs, sink, test))
        assertEquals(TestOutcome(r.ui.value.testOwner!!, TestPushResult.WAKE_ARRIVED), test.lastResult.value)
    }

    @Test
    fun aBroadcastStillWaitingAtTheDeadlineIsFinishedAndNotHandled() {
        val lane = mutableListOf<Runnable>()
        val deadline = mutableListOf<Runnable>()
        var finishes = 0
        var worked = 0
        admit({ lane += it }, { deadline += it }, { finishes++ }) { worked++ }
        deadline.single().run()
        lane.single().run()
        assertEquals(1, finishes)
        assertEquals("left for ntfy to deliver again", 0, worked)
    }
}
