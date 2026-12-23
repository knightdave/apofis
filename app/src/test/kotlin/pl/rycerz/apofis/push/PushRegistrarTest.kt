package pl.rycerz.apofis.push

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.test.TestScope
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
    private var connection = 0L
    private var epoch = 0L // the persisted connection epoch
    private var now = 1_000_000_000L
    private val port = FakePort()
    private val prefs = FakePrefs(mutableMapOf(Keys.INSTALL_ID to INSTALL))

    private fun TestScope.registrar() =
        PushRegistrar(app, prefs, { current }, { connection }, { now }, backgroundScope, TestPolicy(), port, { epoch })

    /** What PushReceiver stores for a NEW_ENDPOINT of the current registration. */
    private fun endpointFor(url: String = VALID) {
        assertTrue(prefs.edit().putString(Keys.ENDPOINT_NEW, url).putString(Keys.ENDPOINT_NEW_TOKEN, registrationOf(prefs)?.token).commit())
    }

    private suspend fun turnedOn(r: PushRegistrar) {
        r.enableNow()
        endpointFor()
        r.publishPending()
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun turningPushOnRegistersWithNtfyOnly() = runTest {
        port.installed.clear()
        port.installed += "com.example.other"
        val r = registrar()
        r.enableNow()
        assertEquals(PushState.NoDistributor, r.ui.value.state)
        assertEquals(emptyList<String>(), port.calls)
        port.installed += NTFY_PACKAGE
        r.enableNow()
        assertEquals(listOf("save $NTFY_PACKAGE", "register g1"), port.calls)
        assertEquals(PushState.Registering, r.ui.value.state)
    }

    @Test
    fun theAddressGoesIntoAHiddenRecordAndAChangedOneIsSentAgain() = runTest {
        val r = registrar()
        turnedOn(r)
        assertTrue(a.rows.getValue(id(1)).hidden)
        endpointFor(VALID2)
        r.publishPending()
        assertEquals(listOf(id(1) to body(VALID), id(2) to body(VALID2)), a.created)
    }

    @Test
    fun aRecordIsRenewedAfter30Days() = runTest {
        val r = registrar()
        turnedOn(r)
        now += ROTATE_AFTER_MS - 1
        r.verify(force = true)
        assertEquals(1, a.created.size)
        now += 1
        r.verify(force = true)
        assertEquals(id(2) to body(VALID), a.created.last())
        assertEquals("the old record is never deleted", 2, a.rows.size)
    }

    @Test
    fun anotherChatHoldingTheIdIsNeverTouched() = runTest {
        a.rows[id(1)] = Row("someone else", "api_server")
        turnedOn(registrar())
        assertEquals(Row("someone else", "api_server"), a.rows[id(1)])
        assertEquals(id(2), prefs.getString(Keys.RECORD, null))
    }

    @Test
    fun aRecordWhoseAnswerWasLostIsNotCreatedTwice() = runTest {
        val r = registrar()
        r.enableNow()
        endpointFor()
        current = object : RecordApi by apiA {
            override suspend fun create(id: String, title: String, prompt: String): Boolean {
                apiA.create(id, title, prompt)
                throw ApiError.Network(IOException("reset"))
            }
        }
        r.publishPending()
        current = apiA
        r.publishPending()
        assertEquals(setOf(id(1)), a.rows.keys)
        assertTrue(a.rows.getValue(id(1)).hidden)
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun aDeletedRecordIdIsNeverUsedAgain() = runTest {
        a.retired += id(1) // the server answers session_deleted
        turnedOn(registrar())
        assertEquals(id(2), prefs.getString(Keys.RECORD, null))
    }

    @Test
    fun aRecordThatVanishedOrWasUsedAsAChatIsReplaced() = runTest {
        val r = registrar()
        turnedOn(r)
        a.rows.remove(id(1))
        r.verify(force = true)
        assertEquals(setOf(id(2)), a.rows.keys)
        a.rows.getValue(id(2)).apply { messageCount = 3; hidden = false }
        r.verify(force = true)
        assertFalse("a chat someone used is left as it is", a.rows.getValue(id(2)).hidden)
        assertEquals(id(3), prefs.getString(Keys.RECORD, null))
        assertEquals(PushState.On(NTFY_PACKAGE), r.ui.value.state)
    }

    @Test
    fun turningPushOffUnregistersAndStaysOffAfterASwitch() = runTest {
        val r = registrar()
        turnedOn(r)
        port.calls.clear()
        apiA.calls.clear()
        r.disable()
        assertEquals(listOf("unregister g1 tok-g1"), port.calls)
        assertEquals(PushState.Off, r.ui.value.state)
        connection++
        r.prepareSwitch()
        r.reconcileLocal()
        assertTrue(port.registered.isEmpty())
        assertTrue("no server request", apiA.calls.isEmpty())
    }

    @Test
    fun aServerSwitchGivesTheNewServerANewAddress() = runTest {
        val r = registrar()
        turnedOn(r)
        port.calls.clear()
        connection++
        r.prepareSwitch()
        r.reconcileLocal()
        current = apiB
        assertEquals(listOf("unregister g1 tok-g1", "save $NTFY_PACKAGE", "register g2"), port.calls)
        r.publishPending()
        assertEquals("the old address is not reused", emptyList<String>(), apiB.calls)
        endpointFor(VALID2)
        r.publishPending()
        assertEquals(listOf(id(2) to body(VALID2)), b.created)
    }

    @Test
    fun aSwitchDuringAPublishStoresNothingOfIt() = runTest {
        val r = registrar()
        r.enableNow()
        endpointFor()
        apiA.beforeCall = { if (it.startsWith("hide")) connection++ }
        r.publishPending()
        assertNull(prefs.getString(Keys.RECORD, null))
    }

    @Test
    fun aRegistrationOfTheOldConnectionIsReplaced() = runTest {
        val r = registrar()
        turnedOn(r)
        connection++
        r.prepareSwitch()
        current = null
        r.publishPending() // a queued job registers again before the switch is stored
        epoch++
        current = apiB
        r.publishPending()
        assertEquals("a topic the old server may know is not kept", "g3" to 1L, registrationOf(prefs)!!.let { it.instance to it.epoch })
        assertEquals(setOf("tok-g3"), port.subscribed)
    }

    @Test
    fun aRegistrationNtfyForgotIsMadeAgain() = runTest {
        turnedOn(registrar())
        port.lostRegistration = true // the connector lost its database, ntfy kept the subscription
        val restarted = registrar()
        restarted.publishPending()
        assertEquals("the old subscription is gone", setOf("tok-g1-new0"), port.subscribed)
        assertEquals(PushState.Registering, restarted.ui.value.state)
        endpointFor(VALID2)
        restarted.publishPending()
        assertEquals(PushState.On(NTFY_PACKAGE), restarted.ui.value.state)
    }

    @Test
    fun uninstallingNtfyTurnsPushOff() = runTest {
        val r = registrar()
        turnedOn(r)
        port.installed.clear()
        r.verify(force = true)
        assertEquals(PushState.NoDistributor, r.ui.value.state)
        assertFalse(prefs.getBoolean(Keys.ENABLED, true))
    }

    @Test
    fun aProxyErrorKeepsPushShownAsOn() = runTest {
        val r = registrar()
        turnedOn(r)
        for (error in listOf(ApiError.Http(502, null), ApiError.Unavailable(null), ApiError.Http(504, null))) {
            now += VERIFY_EVERY_MS
            apiA.failWith = error
            assertFalse("$error: the job retries", r.verifyNow(force = false))
            assertEquals("$error", PushState.On(NTFY_PACKAGE), r.ui.value.state)
        }
    }

    @Test
    fun theAddressIsNeverLogged() = runTest {
        ShadowLog.clear()
        val r = registrar()
        turnedOn(r)
        endpointFor("https://evil.example/upAbC123xyz_-9?up=1") // refused
        r.publishPending()
        endpointFor(VALID2)
        apiA.failWith = ApiError.Network(IOException("ntfy.sh/upZyX987abc_-1"))
        r.publishPending()
        val logged = ShadowLog.getLogs().joinToString("\n") { "${it.msg} ${it.throwable}" }
        assertTrue(logged.isNotEmpty())
        listOf("upAbC123xyz", "upZyX987abc", "ntfy.sh/", "evil.example").forEachIndexed { i, secret -> assertFalse("secret $i logged", secret in logged) }
    }
}
