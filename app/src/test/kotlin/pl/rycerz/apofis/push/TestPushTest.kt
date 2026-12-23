package pl.rycerz.apofis.push

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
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

@OptIn(ExperimentalCoroutinesApi::class)
class TestPushTest {
    private val server = MockWebServer()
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

    private fun TestScope.push() = TestPush(OkHttpClient(), backgroundScope) { validateEndpoint(it, setOf(NTFY_ORIGIN), origin) }

    private fun answer(code: Int) = server.enqueue(MockResponse.Builder().code(code).addHeader("Location", "$origin/upWIRECHECK013?up=1").build())

    @Test
    fun postsOnlyTheTestKindWithoutTheKey() = runTest {
        answer(200)
        assertTrue(push().send(endpoint))
        val req = server.takeRequest()
        assertEquals("POST /upWIRECHECK012?up=1", "${req.method} ${req.target}")
        assertEquals("""{"kind":"test"}""", req.body!!.utf8())
        assertNull(req.headers["Authorization"])
        assertNull(req.headers["Cookie"])
    }

    @Test
    fun theAddressGoesOnlyWhereTheRuleAllows() = runTest {
        val t = push()
        assertFalse(t.send("https://evil.example/upAbC123xyz_-9?up=1"))
        assertEquals(0, server.requestCount)
        answer(302)
        assertFalse(t.send(endpoint))
        assertEquals(TestPushResult.SEND_FAILED, t.lastResult.value)
        assertEquals("the redirect is not followed", 1, server.requestCount)
    }

    @Test
    fun theResultSaysWhetherAPushArrivedWithinAMinute() = runTest {
        for (arrives in listOf(true, false)) {
            answer(204)
            val t = push()
            t.send(endpoint)
            advanceTimeBy(TEST_WINDOW_MS - 1)
            runCurrent()
            assertEquals(TestPushResult.SENT, t.lastResult.value)
            if (arrives) t.onWake() else advanceTimeBy(1)
            runCurrent()
            assertEquals(if (arrives) TestPushResult.WAKE_ARRIVED else TestPushResult.NO_WAKE, t.lastResult.value)
        }
    }

    @Test
    fun aClearedTestSaysNothingAnyMore() = runTest {
        answer(200)
        val t = push()
        t.send(endpoint)
        t.clear()
        t.onWake()
        advanceTimeBy(TEST_WINDOW_MS + 1)
        assertNull(t.lastResult.value)
    }
}
