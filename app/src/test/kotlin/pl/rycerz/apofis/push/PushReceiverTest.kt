package pl.rycerz.apofis.push

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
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
    private var commitsSucceed = true
    private val prefs = FakePrefs { commitsSucceed }
    private val ctx = LogContext(app, prefs)
    private val server = FakeServer("https://a.example/")

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        resetConnectorStore(app)
        installDistributor(app, NTFY_PACKAGE)
        installDistributor(app, OTHER)
    }

    private fun registrar() = PushRegistrar(ctx, prefs, { FakeRecordApi(server) }, { 0L }, TestPolicy(), RealUnifiedPush)

    /** Turns push on through the real connector and returns the token ntfy was given. */
    private suspend fun enabled(): Pair<PushRegistrar, String> {
        val r = registrar()
        r.enableNow()
        return r to ctx.sent.last { it.action == "org.unifiedpush.android.distributor.REGISTER" }.getStringExtra("token")!!
    }

    private fun intent(action: String, token: String, build: Intent.() -> Unit = {}) =
        Intent(ACTION + action).setPackage(app.packageName).putExtra("token", token).apply(build)

    private fun deliver(i: Intent) {
        ctx.sent.clear()
        PushReceiver().receive(ctx, i)
    }

    private fun endpoint(token: String, url: String = VALID) = intent("NEW_ENDPOINT", token) { putExtra("endpoint", url); putExtra("id", "m1") }

    private fun message(token: String) = intent("MESSAGE", token) { putExtra("bytesMessage", """{"session_id":"apofis-x"}""".toByteArray()); putExtra("id", "m2") }

    private fun jobs(name: String) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }

    @Test
    fun theAddressIsStoredAndPublishedAndAPushWakesTheApp() = runTest {
        val (_, token) = enabled()
        deliver(endpoint(token))
        assertEquals(VALID, prefs.disk[Keys.ENDPOINT_NEW])
        assertTrue(ctx.sent.any { it.action == ACK })
        val job = jobs(PublishWorker.NAME).single().id
        deliver(endpoint(token)) // ntfy repeats it after every register: nothing new to publish
        assertEquals(job, jobs(PublishWorker.NAME).single().id)
        var storedAtAck = false
        ctx.onSend = { if (it.action == ACK) storedAtAck = jobs(WAKE_WORK).isNotEmpty() }
        deliver(message(token))
        assertTrue("a push survives a process death right after its ACK", storedAtAck)
        assertTrue("nothing of the push body is kept", "apofis-x" !in prefs.all.values.joinToString())
    }

    @Test
    fun anAddressThatCannotBeStoredIsNotAcknowledged() = runTest {
        val (_, token) = enabled()
        commitsSucceed = false
        deliver(endpoint(token))
        assertTrue(ctx.sent.none { it.action == ACK })
    }

    @Test
    fun ntfyDroppingTheRegistrationTurnsPushOffAndNoOtherAppGetsIt() = runTest {
        for (action in listOf("UNREGISTERED", "REGISTRATION_FAILED")) {
            resetConnectorStore(app)
            val (r, token) = enabled()
            deliver(intent(action, token) { putExtra("newDistributor", OTHER); putExtra("reason", "NETWORK") })
            assertTrue(ctx.sent.none { it.`package` == OTHER })
            r.refreshNow()
            assertEquals(action, PushState.Off, r.ui.value)
        }
        resetConnectorStore(app)
        val (_, token) = enabled()
        deliver(intent("TEMP_UNAVAILABLE", token) { putExtra("newDistributor", OTHER) })
        assertTrue("a distributor migration is not followed", ctx.sent.isEmpty())
    }

    @Test
    fun aBroadcastWithTheWrongTokenOrForAnOldRegistrationDoesNothing() = runTest {
        val (_, token) = enabled()
        fun deliverAll(t: String) {
            val before = prefs.all.toMap()
            for (action in listOf("NEW_ENDPOINT", "MESSAGE", "UNREGISTERED")) {
                deliver(intent(action, t) { putExtra("endpoint", VALID); putExtra("bytesMessage", byteArrayOf(1)); putExtra("id", "m1") })
            }
            assertEquals(before, prefs.all.toMap())
            assertTrue(jobs(WAKE_WORK).isEmpty())
        }
        deliverAll("not-a-token")
        revoke(prefs, off = false) // a server switch: the connector still knows the token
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
    fun theTestPushSaysThatItArrived() = runTest {
        val (_, token) = enabled()
        val answering = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("ok")
                .body("".toResponseBody()).build()
        }.build()
        val test = TestPush(answering, backgroundScope) { it }
        assertTrue(test.send(VALID))
        PushReceiver().receive(LogContext(app, prefs, test), message(token))
        test.lastResult.first { it == TestPushResult.WAKE_ARRIVED }
    }
}
