package pl.rycerz.apofis

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.ui.APACHE_LICENSE_ASSET
import pl.rycerz.apofis.ui.COMMONMARK_LICENSE_ASSET
import pl.rycerz.apofis.ui.COMMONMARK_NOTICE_ASSET
import pl.rycerz.apofis.ui.LUCIDE_LICENSE_ASSET
import pl.rycerz.apofis.ui.LicensesScreen
import pl.rycerz.apofis.ui.UNIFIEDPUSH_LICENSE_ASSET
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.settings.ThemeMode

@RunWith(RobolectricTestRunner::class)
class LicensesTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theLicensesShipVerbatimAndApacheIsListed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for ((asset, file) in listOf(
            LUCIDE_LICENSE_ASSET to "LUCIDE-LICENSE",
            COMMONMARK_LICENSE_ASSET to "COMMONMARK-LICENSE",
            COMMONMARK_NOTICE_ASSET to "COMMONMARK-NOTICE",
            UNIFIEDPUSH_LICENSE_ASSET to "UNIFIEDPUSH-CONNECTOR-LICENSE",
            APACHE_LICENSE_ASSET to "APACHE-LICENSE-2.0",
        )) {
            assertEquals(file, File("../licenses/$file").readText(), context.assets.open(asset).bufferedReader().readText())
        }

        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) { LicensesScreen(onBack = {}) }
        }
        rule.onNodeWithText(context.getString(R.string.licenses_apache)).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val libraries = listOf("Kotlin standard library", "AndroidX", "Jetpack Compose", "Room", "WorkManager", "OkHttp", "Okio", "kotlinx.serialization", "kotlinx.coroutines")
        // One text under the heading: the libraries, then the license text (its unfilled copyright line tells it from UnifiedPush's copy).
        val entry = libraries.map { hasText(it, substring = true) }.reduce { a, b -> a and b } and hasText("Copyright [yyyy] [name of copyright owner]", substring = true)
        rule.waitUntil(10_000) { rule.onAllNodes(entry).fetchSemanticsNodes().size == 1 } // the texts load on Dispatchers.IO
    }
}
