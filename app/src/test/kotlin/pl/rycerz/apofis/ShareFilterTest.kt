package pl.rycerz.apofis

import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The manifest offers Apofis for shared text and images only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ShareFilterTest {
    private val app = ApplicationProvider.getApplicationContext<ApofisApp>()

    /** The activities the chooser would list for [action] with [type] (DEFAULT, as an implicit start adds it). */
    private fun offered(action: String, type: String) =
        app.packageManager.queryIntentActivities(Intent(action).setType(type).setPackage(app.packageName), PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.name }

    @Test
    fun offeredForSharedTextAndImagesOnly() {
        val main = listOf(MainActivity::class.java.name)
        assertEquals(main, offered(Intent.ACTION_SEND, "text/plain"))
        assertEquals(main, offered(Intent.ACTION_SEND, "image/png"))
        assertEquals(main, offered(Intent.ACTION_SEND_MULTIPLE, "image/jpeg"))
        for ((action, type) in listOf(
            Intent.ACTION_SEND to "application/pdf",
            Intent.ACTION_SEND_MULTIPLE to "text/plain",
            Intent.ACTION_VIEW to "image/png",
        )) {
            assertEquals("$action $type", emptyList<String>(), offered(action, type))
        }
    }
}
