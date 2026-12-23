package pl.rycerz.apofis.push

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import pl.rycerz.apofis.api.ApiError

private const val INSTALL = "0b0e9c1e-2f4a-4c55-9d1e-7a3b5c6d7e8f"
private fun id(seq: Int) = recordId(INSTALL, seq)
private fun body(endpoint: String) = """{"v":1,"endpoint":"$endpoint"}"""

@RunWith(RobolectricTestRunner::class)
class PushRegistrarTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val a = FakeServer("https://a.example/")
    private val b = FakeServer("https://b.example/")
    private val apiA = FakeRecordApi(a)
    private val apiB = FakeRecordApi(b)
    private var current: RecordApi? = apiA
    private var now = 1_000_000_000L
    private val port = FakePort()
    private val prefs = FakePrefs(mutableMapOf(Keys.INSTALL_ID to INSTALL))

    private fun registrar() = PushRegistrar(app, prefs, { current }, { now }, TestPolicy(), port)

    /** What PushReceiver stores for a NEW_ENDPOINT of the current registration. */
    private fun endpointFor(url: String = VALID) {
        assertTrue(prefs.edit().putString(Keys.ENDPOINT_NEW, url).commit())
    }

    private suspend fun turnedOn(r: PushRegistrar) {
        r.enableNow()
        endpointFor()
        r.sync()
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value)
    }

    @Test
    fun turningPushOnRegistersWithNtfyOnly() = runTest {
        port.installed.clear()
        port.installed += "com.example.other"
        val r = registrar()
        r.enableNow()
        assertEquals(PushState.NoDistributor, r.ui.value)
        assertEquals(emptyList<String>(), port.calls)
        port.installed += NTFY_PACKAGE
        r.enableNow()
        assertEquals(listOf("save $NTFY_PACKAGE", "register g1"), port.calls)
        assertEquals(PushState.Registering, r.ui.value)
    }

    @Test
    fun theAddressGoesIntoAHiddenRecordAndAChangedOneIsSentAgain() = runTest {
        val r = registrar()
        turnedOn(r)
        assertTrue(a.rows.getValue(id(1)).hidden)
        endpointFor(VALID2)
        r.sync()
        assertEquals(listOf(id(1) to body(VALID), id(2) to body(VALID2)), a.created)
    }

    @Test
    fun aRecordIsRenewedAfter30Days() = runTest {
        val r = registrar()
        turnedOn(r)
        now += ROTATE_AFTER_MS - 1
        r.sync(force = true)
        assertEquals(1, a.created.size)
        now += 1
        r.sync(force = true)
        assertEquals(id(2) to body(VALID), a.created.last())
        assertEquals("the old record is never deleted", 2, a.rows.size)
    }

    @Test
    fun aRecordWhoseAnswerWasLostIsNotCreatedTwice() = runTest {
        val r = registrar()
        r.enableNow()
        endpointFor()
        current = object : RecordApi by apiA {
            override suspend fun create(id: String, title: String, prompt: String) {
                apiA.create(id, title, prompt)
                throw ApiError.Network(IOException("reset"))
            }
        }
        r.sync()
        current = apiA
        r.sync()
        assertEquals(setOf(id(1)), a.rows.keys)
        assertTrue(a.rows.getValue(id(1)).hidden)
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value)
    }

    @Test
    fun aDeletedRecordIdIsNeverUsedAgain() = runTest {
        a.retired += id(1) // the server answers session_deleted
        turnedOn(registrar())
        assertEquals(id(2), prefs.getString(Keys.RECORD, null))
    }

    @Test
    fun aRecordThatVanishedIsReplacedAndAShownOneHiddenAgain() = runTest {
        val r = registrar()
        turnedOn(r)
        a.rows.remove(id(1))
        r.sync(force = true)
        assertEquals(setOf(id(2)), a.rows.keys)
        a.rows.getValue(id(2)).apply { hidden = false; pinned = true }
        r.sync(force = true)
        assertEquals(Row(a.rows.getValue(id(2)).title, "api_server", hidden = true), a.rows[id(2)])
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value)
    }

    @Test
    fun turningPushOffUnregistersAndStaysOffAfterASwitch() = runTest {
        val r = registrar()
        turnedOn(r)
        port.calls.clear()
        apiA.calls.clear()
        r.disable()
        assertEquals(listOf("unregister g1"), port.calls)
        assertEquals(PushState.Off, r.ui.value)
        r.prepareSwitch()
        r.sync()
        assertTrue(port.registered.isEmpty())
        assertTrue("no server request", apiA.calls.isEmpty())
    }

    @Test
    fun aServerSwitchGivesTheNewServerANewAddress() = runTest {
        val r = registrar()
        turnedOn(r)
        port.calls.clear()
        r.prepareSwitch()
        current = apiB
        r.sync()
        assertEquals(listOf("unregister g1", "save $NTFY_PACKAGE", "register g2"), port.calls)
        assertEquals("the old address is not reused", emptyList<String>(), apiB.calls)
        endpointFor(VALID2)
        r.sync()
        assertEquals(listOf(id(2) to body(VALID2)), b.created)
    }

    @Test
    fun aRegistrationNtfyForgotIsMadeAgain() = runTest {
        turnedOn(registrar())
        port.lostRegistration = true // the connector lost its database, ntfy kept the subscription
        val restarted = registrar()
        restarted.sync()
        assertEquals("subscribed again", setOf("tok-g1", "tok-g1-new0"), port.subscribed)
        endpointFor(VALID2)
        restarted.sync()
        assertEquals(PushState.On(NTFY_PACKAGE), restarted.ui.value)
    }

    @Test
    fun uninstallingNtfyTurnsPushOff() = runTest {
        val r = registrar()
        turnedOn(r)
        port.installed.clear()
        r.sync(force = true)
        assertEquals(PushState.NoDistributor, r.ui.value)
        assertFalse(prefs.getBoolean(Keys.ENABLED, true))
    }

    @Test
    fun aProxyErrorKeepsPushShownAsOn() = runTest {
        val r = registrar()
        turnedOn(r)
        for (error in listOf(ApiError.Http(502, null), ApiError.Unavailable(null), ApiError.Http(504, null))) {
            now += VERIFY_EVERY_MS
            apiA.failWith = error
            assertFalse("$error: the job retries", r.sync())
            assertEquals("$error", PushState.On(NTFY_PACKAGE), r.ui.value)
        }
    }

    @Test
    fun theAddressIsNeverLogged() = runTest {
        ShadowLog.clear()
        val r = registrar()
        turnedOn(r)
        endpointFor("https://evil.example/upAbC123xyz_-9?up=1") // refused
        r.sync()
        endpointFor(VALID2)
        apiA.failWith = ApiError.Network(IOException("ntfy.sh/upZyX987abc_-1"))
        r.sync()
        val logged = ShadowLog.getLogs().joinToString("\n") { "${it.msg} ${it.throwable}" }
        assertTrue(logged.isNotEmpty())
        listOf("upAbC123xyz", "upZyX987abc", "ntfy.sh/", "evil.example").forEachIndexed { i, secret -> assertFalse("secret $i logged", secret in logged) }
    }

    @Test
    fun whatAnEarlierVersionStoredStillWorks() = runTest {
        assertTrue(prefs.edit().putBoolean("enabled", true).putLong("generation", 2).putInt("seq", 1)
            .putString("registration", "g2\t$NTFY_PACKAGE\ttok-g2\t0").putString("revoke", "g1\t$NTFY_PACKAGE\ttok-g1\t0")
            .putString("record", id(1)).putString("record_title", "t").putString("endpoint", VALID).putString("endpoint_new", VALID)
            .putString("endpoint_new_token", "tok-g2").putLong("published_at", now).putLong("verified_at", now).commit())
        a.rows[id(1)] = Row("t", "api_server", hidden = true)
        val r = registrar()
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value)
        assertTrue(r.sync())
        assertEquals(listOf("unregister g1", "save $NTFY_PACKAGE", "register g2"), port.calls)
        assertTrue("the record stays", a.created.isEmpty())
    }
}
