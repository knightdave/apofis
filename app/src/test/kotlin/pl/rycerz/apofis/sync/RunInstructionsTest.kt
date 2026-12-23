package pl.rycerz.apofis.sync

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.Duration
import javax.crypto.KeyGenerator
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.api.RUN_INSTRUCTIONS
import pl.rycerz.apofis.api.RUN_INSTRUCTIONS_READY
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.media.AddonStatus
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

@RunWith(RobolectricTestRunner::class)
class RunInstructionsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    /** The agent is told to send pictures only while the add-on that shows them said so lately. */
    @Test
    fun aMessageCarriesThePictureInstructionsOnlyWhileTheAddOnIsReady() = runBlocking {
        server.enqueue(
            MockResponse.Builder().addHeader("Content-Type", "application/json")
                .body("""{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}""").build(),
        )
        server.start()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val container = AppContainer(app, CredentialStore(app) { aes }) { db }
        try {
            container.connect(Credentials(server.url("/").toString(), "test-key"))
            val connected = checkNotNull(container.connected())
            val files = checkNotNull(connected.agentFiles)
            files.check()
            withTimeout(10_000) { files.status.first { it == AddonStatus.READY } }
            suspend fun instructionOfNewMessage(text: String): String? {
                db.sessionDao().upsert(SessionEntity("apofis-$text", "apofis-$text", "", null, false, false, 1.0, null, 0, null, false, true))
                val body = db.pendingSendDao().get(connected.sendQueue.enqueue("apofis-$text", text))!!.requestBody
                return Json.parseToJsonElement(body).jsonObject["instructions"]?.jsonPrimitive?.content
            }

            assertEquals(RUN_INSTRUCTIONS_READY, instructionOfNewMessage("ready"))
            ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
            assertEquals(RUN_INSTRUCTIONS, instructionOfNewMessage("stale"))
        } finally {
            withTimeout(10_000) { container.scope.coroutineContext.job.cancelAndJoin() }
        }
    }
}
