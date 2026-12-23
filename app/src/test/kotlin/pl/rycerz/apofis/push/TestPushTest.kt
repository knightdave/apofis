package pl.rycerz.apofis.push

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val O = "1:g1" // the registration a test belongs to

class TestPushTest {
    private val server = MockWebServer()
    private var now = 5_000_000L
    private lateinit var origin: String
    private lateinit var endpoint: String

    @Before
    fun setUp() {
        server.start()
        origin = "http://127.0.0.1:${server.port}"
        endpoint = "$origin/upWIRECHECK012?up=1"
    }

    @After
    fun tearDown() = server.close()

    private fun push() = TestPush({ now }, OkHttpClient()) { validateEndpoint(it, setOf(NTFY_ORIGIN), origin) }

    private fun answer(code: Int) = server.enqueue(MockResponse.Builder().code(code).addHeader("Location", "$origin/upWIRECHECK013?up=1").build())

    @Test
    fun postsOnlyTheTestKindWithoutTheKey() = runTest {
        answer(200)
        assertTrue(push().send(endpoint, O))
        val req = server.takeRequest()
        assertEquals("POST /upWIRECHECK012?up=1", "${req.method} ${req.target}")
        assertEquals("""{"kind":"test"}""", req.body!!.utf8())
        assertNull(req.headers["Authorization"])
        assertNull(req.headers["Cookie"])
    }

    @Test
    fun theAddressGoesOnlyWhereTheRuleAllows() = runTest {
        val t = push()
        assertFalse(t.send("https://evil.example/upAbC123xyz_-9?up=1", O))
        assertEquals(0, server.requestCount)
        answer(302)
        now += 10_000
        assertFalse(t.send(endpoint, O))
        assertEquals(TestPushResult.SEND_FAILED, t.lastResult.value?.result)
        assertEquals("the redirect is not followed", 1, server.requestCount)
    }

    @Test
    fun theResultSaysWhetherAPushArrivedWithinAMinute() = runTest {
        for (arrives in listOf(true, false)) {
            answer(204)
            val t = push()
            t.send(endpoint, O)
            now += TEST_WINDOW_MS - 1
            t.tick()
            assertEquals(TestPushResult.SENT, t.lastResult.value?.result)
            if (arrives) t.onWake(O) else now += 1
            t.tick()
            assertEquals(if (arrives) TestPushResult.WAKE_ARRIVED else TestPushResult.NO_WAKE, t.lastResult.value?.result)
        }
    }

    @Test
    fun aSecondTapWithinTenSecondsSendsNothing() = runTest {
        answer(200)
        answer(200)
        val t = push()
        assertTrue(t.send(endpoint, O))
        now += 9_999
        assertFalse(t.send(endpoint, O))
        assertEquals(1, server.requestCount)
        now += 1
        assertTrue(t.send(endpoint, O))
    }
}
