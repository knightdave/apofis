package pl.rycerz.apofis.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import java.net.URI
import javax.crypto.KeyGenerator
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.AppContainer
import pl.rycerz.apofis.R
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.media.AddonStatus.*
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.AppNav
import pl.rycerz.apofis.ui.theme.ApofisTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class PicturesRowTest {
    @get:Rule val rule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val command: String get() {
        val repo = URI(text(R.string.settings_source_url)).path.trim('/')
        return "hermes plugins install $repo/server/apofis-media --ref $commit --enable"
    }
    private val inSheet = hasAnyAncestor(isDialog())

    private fun text(id: Int) = context.getString(id)

    @Composable
    private fun Theme(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    private fun row() = rule.onNode(hasText(text(R.string.settings_pictures)) and hasClickAction() and !inSheet)
    private fun action(id: Int) = rule.onNode(hasText(text(id)) and hasClickAction() and inSheet)
    private fun sheetText(what: String) = rule.onNode(hasText(what) and inSheet)

    @Test
    fun eachStatusSaysWhatIsWrong() {
        val status = MutableStateFlow(UNKNOWN)
        rule.setContent { Theme { PicturesSetting(status, onCheck = {}, commit = commit) } }
        row().performClick()
        for ((state, value, detail) in listOf(
            Triple(UNKNOWN, R.string.settings_pictures_checking, null),
            Triple(CHECKING, R.string.settings_pictures_checking, null),
            Triple(READY, R.string.settings_pictures_ready, R.string.pictures_ready),
            Triple(NEEDED, R.string.settings_pictures_needed, R.string.pictures_install),
            Triple(NOT_READY, R.string.settings_pictures_not_working, R.string.pictures_not_working),
            Triple(APP_OLD, R.string.settings_pictures_app_old, R.string.pictures_app_old),
            Triple(ERROR, R.string.settings_pictures_error, R.string.pictures_error),
        )) {
            rule.runOnIdle { status.value = state }
            row().assert(hasText(text(value)))
            sheetText(listOfNotNull(text(value), detail?.let { text(it) }).joinToString("\n")).assertExists()
            // The install command and the warning about the key show only while the add-on is missing.
            for (install in listOf(command, text(R.string.pictures_key_warning))) {
                if (state == NEEDED) sheetText(install).assertExists() else sheetText(install).assertDoesNotExist()
            }
        }
    }

    @Test
    fun noCommitNoCommand() {
        var pin by mutableStateOf("")
        rule.setContent { Theme { PicturesSheet(NEEDED, pin, onCopy = {}, onCheck = {}, onDismiss = {}) } }
        for (invalid in listOf("", commit.dropLast(1))) {
            rule.runOnIdle { pin = invalid }
            rule.onNode(hasText("hermes plugins install", substring = true) and inSheet).assertDoesNotExist()
            action(R.string.chat_copy).assertDoesNotExist()
            sheetText(text(R.string.pictures_no_commit)).assertExists()
        }
    }

    @Test
    fun copyPutsTheCommandOnTheClipboard() {
        val writes = mutableListOf<String>()
        val clipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = null
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                writes += checkNotNull(clipEntry).clipData.getItemAt(0).text.toString()
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override val nativeClipboard get() = error("Use the Compose clipboard API")
        }
        rule.setContent {
            Theme {
                CompositionLocalProvider(LocalClipboard provides clipboard) { PicturesSetting(MutableStateFlow(NEEDED), onCheck = {}, commit = commit) }
            }
        }
        row().performClick()
        action(R.string.chat_copy).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(command), writes) }
        sheetText(text(R.string.copy_done)).assertIsDisplayed()
    }

    /** The production path: AppNav, the bound SettingsScreen, and the connection's own coordinator. */
    @Test
    fun settingsRowChecksAndFollowsTheCurrentServer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder().code(if (request.target.endsWith("/apofis-media/v1/ping")) 404 else 500).build() // no add-on route
        }
        server.start()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val container = AppContainer(app, CredentialStore(app) { key }) { db }
        var shown by mutableStateOf(true)
        fun <T> bounded(block: suspend () -> T) = runBlocking { withTimeout(10_000) { block() } }
        fun connect(apiKey: String) = bounded { container.connect(Credentials(server.url("/").toString(), apiKey)) }
        fun pings() = server.requestCount
        try {
            connect("key-1")
            val first = checkNotNull(container.connection.value?.agentFiles)
            rule.setContent { Theme { if (shown) AppNav(container) } }
            val menu = hasContentDescription(text(R.string.drawer_open))
            rule.waitUntil(10_000) { rule.onAllNodes(menu).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(menu).performClick()
            rule.onNode(hasText(text(R.string.settings_title)) and hasClickAction()).performClick()
            row().performScrollTo().performClick()
            val before = pings()
            action(R.string.pictures_check_again).performScrollTo().performClick()
            rule.waitUntil(10_000) { pings() > before && first.status.value == NEEDED }
            sheetText("${text(R.string.settings_pictures_needed)}\n${text(R.string.pictures_install)}").assertExists()

            connect("key-2")
            rule.waitForIdle()
            row().assert(hasText(text(R.string.settings_pictures_checking))) // the new connection has not checked yet
        } finally {
            shown = false
            rule.waitForIdle()
            bounded { container.scope.coroutineContext.job.cancelAndJoin() }
            db.close()
            server.close()
        }
    }
}
