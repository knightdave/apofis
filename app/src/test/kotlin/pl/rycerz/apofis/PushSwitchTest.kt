package pl.rycerz.apofis

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.push.FakePort
import pl.rycerz.apofis.push.Keys
import pl.rycerz.apofis.push.PublishWorker
import pl.rycerz.apofis.push.Registration
import pl.rycerz.apofis.push.pushPrefs
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

/** The push part of AppContainer.connect, with the real container and a fake connector. */
@RunWith(RobolectricTestRunner::class)
class PushSwitchTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val store = CredentialStore(app) { key }
    private val push = pushPrefs(app)
    private val fake = FakePort()
    private val port = object : pl.rycerz.apofis.push.UnifiedPushPort by fake {
        override fun register(c: Context, instance: String, journal: (String, String) -> Unit) {
            fake.register(c, instance, journal)
            // Its NEW_ENDPOINT arrives while the switch still runs (connected() is null then).
            push.edit().putString(Keys.ENDPOINT_NEW, "https://ntfy.sh/upAbC123xyz_-9?up=1").putString(Keys.ENDPOINT_NEW_TOKEN, "tok-$instance").commit()
        }
    }

    // WorkManager holds its work: in these tests nothing runs it in the background (it would use the app's own
    // container); each test runs what the jobs run, on its own container.
    @Before
    fun setUp() {
        val held = java.util.concurrent.Executor { } // workers never run; WorkManager's own bookkeeping does
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder()
            .setTaskExecutor(androidx.work.testing.SynchronousExecutor()).setExecutor(held).build())
    }

    @After
    fun tearDown() {
        WorkManager.getInstance(app).cancelAllWork().result.get() // no WorkManager task outlives the test
        db.close()
    }

    @Test
    fun aServerChangeRevokesTheOldRegistrationAndRegistersAnew() = runTest {
        val container = AppContainer(app, store, port) { db }
        container.connect(Credentials("https://a.example/", "key-a"))
        // Push on, with a journaled registration for the current instance.
        assertTrue(push.edit().putBoolean(Keys.ENABLED, true).putLong(Keys.GENERATION, 1)
            .putString(Keys.REGISTRATION, Registration("g1", "io.heckel.ntfy", "tok-g1", connectionEpoch(app)).encode()).commit())

        container.connect(Credentials("https://b.example/", "key-b"))

        assertEquals("connect sends nothing to the distributor", emptyList<String>(), fake.calls)
        assertTrue(push.contains(Keys.REVOKE))
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(PublishWorker.LOCAL_NAME).get().size)
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(PublishWorker.NAME).get().size)
        assertEquals(pl.rycerz.apofis.push.PushState.Registering, container.push.ui.value.state)
        // The local job is the only place that sends it.
        assertTrue(container.push.reconcileLocal())
        assertEquals(listOf("unregister g1 tok-g1", "save io.heckel.ntfy", "register g2"), fake.calls)
        assertEquals("registered under the epoch the switch advanced", connectionEpoch(app), pl.rycerz.apofis.push.registrationOf(push)?.epoch)
        assertTrue(!push.contains(Keys.REVOKE))
    }

    @Test
    fun aWakeForTheOldRegistrationIsDroppedOnceTheSwitchStarts() = runTest {
        val container = AppContainer(app, store, port) { db }
        container.connect(Credentials("https://a.example/", "key-a"))
        val epoch = connectionEpoch(app)
        assertTrue(push.edit().putBoolean(Keys.ENABLED, true).putLong(Keys.GENERATION, 1)
            .putString(Keys.REGISTRATION, Registration("g1", "io.heckel.ntfy", "tok-g1", epoch).encode()).commit())
        var wakes = 0
        val sink = pl.rycerz.apofis.push.PushSink { _, _ -> wakes++; true }
        val ctx = pl.rycerz.apofis.push.LogContext(app, pl.rycerz.apofis.push.EventLog(), null, sink)
        container.beforeSwitch = { // the switch has begun (its generation already advanced): a MESSAGE for the old token
            pl.rycerz.apofis.push.PushReceiver().receive(ctx, android.content.Intent("org.unifiedpush.android.connector.MESSAGE")
                .setPackage(app.packageName).putExtra("token", "tok-g1").putExtra("bytesMessage", byteArrayOf(1)), {}, schedule = {})
        }
        container.connect(Credentials("https://b.example/", "key-b"))
        assertEquals(0, wakes)
        assertEquals(epoch + 1, connectionEpoch(app))
    }
}
