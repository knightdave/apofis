package pl.rycerz.apofis.ui.settings

import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.notify.NotificationAccess
import pl.rycerz.apofis.notify.Runtime
import pl.rycerz.apofis.push.NTFY_PACKAGE
import pl.rycerz.apofis.push.PushState
import pl.rycerz.apofis.push.TestPushResult
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.shot
import pl.rycerz.apofis.ui.windowShot

private val ALLOWED = NotificationAccess(Runtime.GRANTED, appEnabled = true, repliesEnabled = true, answersEnabled = true)
private val ON = PushState.On(NTFY_PACKAGE)

/** Same device and SDK as ScreenshotTest, so these goldens are byte-stable with the others. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class NotificationsScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    @Composable
    private fun OnSheet(test: TestPushResult) =
        NotificationsSheet(NotificationsUi(ALLOWED, ON, test), onTest = {}, onRetry = {}, onTurnOff = {}, onSystemSettings = {}, onDismiss = {})

    @Test
    fun settings_notifications_off_light() = rule.shot(
        "settings_notifications_off_light",
        ThemeMode.LIGHT,
        // Scrolled to the end: the Notifications and About cards.
        act = { rule.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) } },
    ) { StoredSettings({ NotificationsRow(NotificationsUi(ALLOWED, PushState.Off, null)) {} }) }

    @Test
    fun settings_notifications_sheet() =
        rule.windowShot("settings_notifications_sheet", hasText("Test sent, waiting")) { OnSheet(TestPushResult.SENT) }
}
