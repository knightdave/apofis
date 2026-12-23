package pl.rycerz.apofis

import pl.rycerz.apofis.sync.SendWorker
import pl.rycerz.apofis.db.SessionEntity
import org.junit.Assert.assertTrue
import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.push.FakePort
import pl.rycerz.apofis.push.FakePrefs
import pl.rycerz.apofis.push.Keys
import pl.rycerz.apofis.push.PublishWorker
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials

/** The push part of AppContainer.connect, with the real container and a fake connector. */
@RunWith(RobolectricTestRunner::class)
class PushSwitchTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val store = CredentialStore(app) { key }
    private val port = FakePort()
    private val cache = app.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)

    // Each commit of the next instance: whether the switch marker was there, and the connection epoch then.
    private val atRevocation = mutableListOf<Pair<Boolean, Long>>()
    private val push = FakePrefs(mutableMapOf(Keys.ENABLED to true, Keys.GENERATION to 1L)) {
        if (Keys.GENERATION in it) atRevocation += cache.contains(SWITCH_MARKER) to connectionEpoch(app)
        diskWorks
    }
    private var diskWorks = true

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
    fun aServerChangeRevokesTheOldRegistrationOnDiskBeforeItsMarkerAndRegistersAnew() = runTest {
        val container = AppContainer(app, store, port, push) { db }
        container.connect(Credentials("https://a.example/", "key-a"))
        atRevocation.clear()
        port.calls.clear()
        val epoch = connectionEpoch(app)

        container.connect(Credentials("https://b.example/", "key-b"))

        assertEquals("the new generation is committed before the marker and the new epoch", listOf(false to epoch), atRevocation)
        assertEquals(listOf("unregister g2"), port.calls)
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork(PublishWorker.NAME).get().size)
        container.push.sync()
        assertEquals(listOf("unregister g2", "save io.heckel.ntfy", "register g3"), port.calls)
    }

    /** Nothing has changed yet at this step: the old connection goes on, and with it what waits to be sent. */
    @Test
    fun aSwitchThatCannotWithdrawTheOldAddressLeavesTheOldConnectionGoing() = runTest {
        val container = AppContainer(app, store, port, push) { db }
        container.connect(Credentials("https://a.example/", "key-a"))
        db.sessionDao().upsert(SessionEntity("apofis-a", "apofis-a", "", null, false, false, 1.0, null, 0, null, false, true))
        container.connected()!!.sendQueue.enqueue("apofis-a", "later")
        val work = WorkManager.getInstance(app)
        work.cancelUniqueWork(SendWorker.WORK_NAME).result.get() // as a worker ends that finds no connection meanwhile
        diskWorks = false

        assertTrue(runCatching { container.connect(Credentials("https://b.example/", "key-b")) }.isFailure)

        assertEquals("https://a.example/", container.connected()!!.credentials.baseUrl)
        assertEquals(1, work.getWorkInfosForUniqueWork(SendWorker.WORK_NAME).get().count { !it.state.isFinished })
    }
}
