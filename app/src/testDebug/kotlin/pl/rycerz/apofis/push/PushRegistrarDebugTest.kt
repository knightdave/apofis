package pl.rycerz.apofis.push

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The debug policy (app/src/debug): only it knows the e2e distributor and a loopback origin. */
@RunWith(RobolectricTestRunner::class)
class PushRegistrarDebugTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun testKeyAllowsOnlyALoopbackOrigin() {
        fun set(origin: String) = pushPrefs(app).edit().putString(E2E_ORIGIN, origin).commit()
        for (origin in listOf("http://127.0.0.1:65536", "http://127.0.0.1:0", "http://localhost:41234", "http://10.0.2.2:41234")) {
            set(origin)
            assertNull(pushPolicy.loopbackOrigin(app))
        }
        set("http://127.0.0.1:65535")
        assertEquals("http://127.0.0.1:65535", pushPolicy.loopbackOrigin(app))
        assertEquals(listOf(NTFY_PACKAGE, E2E_PACKAGE), pushPolicy.distributors(app).toList())
    }
}
