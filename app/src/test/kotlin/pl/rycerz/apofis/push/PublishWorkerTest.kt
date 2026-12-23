package pl.rycerz.apofis.push

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.io.IOException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.ApiError

/** The worker itself: what it runs and the Result it reports. */
@RunWith(RobolectricTestRunner::class)
class PublishWorkerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val server = FakeServer("https://a.example/")
    private val api = FakeRecordApi(server)
    private var current: RecordApi? = api
    private var now = 1_000_000_000L
    private val prefs = FakePrefs()
    private var throwing = false
    private val port = FakePort()
    private val flaky = object : UnifiedPushPort by port {
        override fun unregister(c: android.content.Context, r: Registration, connector: Boolean) =
            if (throwing) throw IllegalStateException("broadcast failed") else port.unregister(c, r, connector)
    }
    private val ctx = LogContext(app, EventLog(), prefs)

    private fun TestScope.registrar() =
        PushRegistrar(ctx, prefs, { current }, { 0L }, { now }, backgroundScope, TestPolicy(), flaky).also { ctx.registrar = it }

    private suspend fun run(local: Boolean = false): ListenableWorker.Result =
        TestListenableWorkerBuilder.from(ctx, PublishWorker::class.java).setInputData(workDataOf("local" to local)).build().doWork()

    private suspend fun PushRegistrar.enabledWithAddress() {
        enableNow()
        assertTrue(prefs.edit().putString(Keys.ENDPOINT_NEW, VALID).putString(Keys.ENDPOINT_NEW_TOKEN, registrationOf(prefs)?.token).commit())
    }

    @Test
    fun theJobRetriesUntilTheServerTakesTheAddress() = runTest {
        val r = registrar()
        r.enabledWithAddress()
        current = null // not connected
        assertEquals(ListenableWorker.Result.retry(), run())
        current = api
        api.sendFails = true
        assertEquals(ListenableWorker.Result.retry(), run())
        assertEquals(PushState.ServerError(NTFY_PACKAGE), r.ui.value.state)
        api.sendFails = false
        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun aRecordThatCannotBeHiddenAgainIsNotShownAsOn() = runTest {
        var hideFails = false
        current = object : RecordApi by api {
            override suspend fun hide(id: String) = if (hideFails) throw ApiError.Network(IOException("down")) else api.hide(id)
        }
        val r = registrar()
        r.enabledWithAddress()
        run()
        server.rows.values.single().hidden = false
        now += VERIFY_EVERY_MS
        hideFails = true
        assertEquals(ListenableWorker.Result.retry(), run())
        run(local = true) // local work proves nothing about the record
        assertEquals(PushState.ServerError(NTFY_PACKAGE), r.ui.value.state)
        hideFails = false
        assertEquals(ListenableWorker.Result.success(), run())
        assertTrue(server.rows.values.single().hidden)
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun turningPushOffRetriesUntilNtfyWasTold() = runTest {
        val r = registrar()
        r.enabledWithAddress()
        throwing = true
        r.disable()
        assertEquals(ListenableWorker.Result.retry(), run(local = true))
        throwing = false
        assertEquals(ListenableWorker.Result.success(), run(local = true))
        assertEquals(PushState.Off, r.ui.value.state)
    }
}
