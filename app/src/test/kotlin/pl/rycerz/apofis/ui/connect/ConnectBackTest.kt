package pl.rycerz.apofis.ui.connect

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.apofis.ApofisApp
import pl.rycerz.apofis.MainActivity
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.HoldingQueue
import pl.rycerz.apofis.api.fixture

/** Back on the first Connect screen, which has no screen to return to: the check is cancelled and the activity stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ConnectBackTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<ApofisApp>()

    @Test
    fun backDuringTheFirstCheckCancelsItAlsoAfterARotation() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val server = MockWebServer()
        val holding = HoldingQueue()
        server.dispatcher = holding
        val response = holding.hold(MockResponse.Builder().code(200).body(fixture("capabilities.json")).build())
        server.start()
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            rule.onNodeWithText(app.getString(R.string.connect_url_label)).performTextInput(server.url("/").toString())
            rule.onNodeWithText(app.getString(R.string.connect_key_label)).performTextInput("sk-1")
            rule.onNodeWithText(app.getString(R.string.connect_button)).performClick()
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

            controller.recreate()
            rule.waitForIdle()
            controller.get().onBackPressedDispatcher.onBackPressed()
            rule.onNodeWithText(app.getString(R.string.connect_button)).assertIsEnabled()
            assertFalse(controller.get().isFinishing)

            response.countDown() // now the server answers, after Back
            rule.waitForIdle()
            assertNull(app.container.credentials.load())
            assertNull(app.container.connection.value)
            controller.pause().stop().destroy()
        } finally {
            holding.closeAndVerify(server)
        }
    }
}
