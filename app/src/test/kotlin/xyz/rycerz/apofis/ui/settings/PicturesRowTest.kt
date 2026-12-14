package xyz.rycerz.apofis.ui.settings

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.work.testing.WorkManagerTestInitHelper
import java.net.URI
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xyz.rycerz.apofis.AppContainer
import xyz.rycerz.apofis.BuildConfig
import xyz.rycerz.apofis.R
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.media.AddonStatus
import xyz.rycerz.apofis.media.AddonStatus.*
import xyz.rycerz.apofis.settings.CredentialStore
import xyz.rycerz.apofis.settings.Credentials
import xyz.rycerz.apofis.settings.ThemeMode
import xyz.rycerz.apofis.ui.AppNav
import xyz.rycerz.apofis.ui.GreenSeed
import xyz.rycerz.apofis.ui.PurpleSeed
import xyz.rycerz.apofis.ui.markdown.CopyResult
import xyz.rycerz.apofis.ui.theme.ApofisTheme
import xyz.rycerz.apofis.ui.theme.Haptics
import xyz.rycerz.apofis.ui.theme.LocalHaptics
import xyz.rycerz.apofis.ui.theme.SeedSchemes
import xyz.rycerz.apofis.ui.theme.contrastRatio

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class PicturesRowTest {
    @get:Rule val rule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val command: String get() {
        val repo = URI(context.getString(R.string.settings_source_url)).path.trim('/')
        return "hermes plugins install $repo/server/apofis-media --ref $commit --enable"
    }
    private val copy: String get() = context.getString(R.string.chat_copy)
    private val inSheet = hasAnyAncestor(isDialog())
    private val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val statuses = mapOf(
        UNKNOWN to ("Checking" to null),
        CHECKING to ("Checking" to null),
        READY to ("Ready" to ready),
        NEEDED to ("Add-on needed" to install),
        NOT_READY to ("Not working" to notWorking),
        APP_OLD to ("Update Apofis" to appOld),
        ERROR to ("Could not verify" to error),
    )

    @Composable
    private fun Theme(content: @Composable () -> Unit) =
        ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false, content = content)

    private fun row() = rule.onNode(hasText("Pictures") and hasClickAction() and !inSheet)
    private fun action(text: String) = rule.onNode(hasText(text) and hasClickAction() and inSheet)
    private fun sheetText(text: String) = rule.onNode(hasText(text) and inSheet)
    private fun checkAgain() = action("Check again")
    private fun sheetTexts() = rule.onAllNodes(inSheet, useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        .flatMap { it.text.lines() }

    @Test
    fun eachStatusGivesItsValue() {
        var status by mutableStateOf(UNKNOWN)
        var mode by mutableStateOf(ThemeMode.LIGHT)
        var seed by mutableStateOf<SeedSchemes?>(null)
        var contrast = emptyList<Double>()
        rule.setContent {
            ApofisTheme(mode, dynamicColor = seed != null, pureBlack = false, reduceMotion = true, blur = false, seed = seed) {
                val colors = MaterialTheme.colorScheme
                val tokens = ApofisTheme.colors
                contrast = listOf(
                    contrastRatio(colors.onSurface, tokens.cardFill),
                    contrastRatio(colors.onSurfaceVariant, tokens.cardFill),
                    contrastRatio(colors.onSurface, colors.surface),
                    contrastRatio(colors.onSurfaceVariant, colors.surface),
                    contrastRatio(colors.onSurface, tokens.codeFill),
                )
                PicturesRow(status) {}
            }
        }
        for ((state, label) in statuses) {
            rule.runOnIdle { status = state }
            row().assertIsDisplayed().assert(button and hasText(label.first)).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        for (themeMode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            for ((name, palette) in listOf("static" to null, "purple" to PurpleSeed, "green" to GreenSeed)) {
                rule.runOnIdle { mode = themeMode; seed = palette }
                rule.runOnIdle { assertTrue("$themeMode $name contrasts: $contrast", contrast.size == 5 && contrast.all { it >= 4.5 }) }
            }
        }
    }

    @Test
    fun eachStatusGivesItsSheet() {
        var status by mutableStateOf(UNKNOWN)
        rule.setContent { Theme { PicturesSheet(status, commit, onCopy = {}, onCheck = {}, onDismiss = {}) } }
        for ((state, label) in statuses) {
            rule.runOnIdle { status = state }
            val installParts = if (state == NEEDED) listOf(command, copy, warning) else emptyList()
            assertEquals(state.name, listOfNotNull("Pictures", about, label.first, label.second) + installParts + "Check again", sheetTexts())
            sheetText(listOfNotNull(label.first, label.second).joinToString("\n")).assert(polite)
            checkAgain().assert(button)
            if (state == NEEDED) action(copy).assert(button).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
    }

    @Test
    fun keyWarningSitsBesideCopy() {
        var result by mutableStateOf<CopyResult?>(null)
        rule.setContent { Theme { PicturesSheet(NEEDED, commit, onCopy = {}, onCheck = {}, onDismiss = {}, copyResult = result) } }
        for (shown in listOf(null, CopyResult.COPIED)) {
            rule.runOnIdle { result = shown }
            if (shown != null) sheetText(context.getString(R.string.copy_done)).assertExists()
            val nodes = rule.onAllNodes(inSheet, useUnmergedTree = true).fetchSemanticsNodes()
            fun index(text: String) = nodes.indexOfFirst { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
            val copyIndex = index(copy)
            val warningIndex = index(warning)
            assertTrue("$shown: Copy ($copyIndex) and warning ($warningIndex) must be adjacent", copyIndex >= 0 && warningIndex == copyIndex + 1)
        }
    }

    @Test
    fun noCommitNoCommand() {
        var pin by mutableStateOf("")
        rule.setContent { Theme { PicturesSheet(NEEDED, pin, onCopy = {}, onCheck = {}, onDismiss = {}) } }
        for (invalid in listOf("", commit.dropLast(1), commit.uppercase(Locale.ROOT), commit + "0", " $commit")) {
            rule.runOnIdle { pin = invalid }
            rule.onNode(hasText("hermes plugins install", substring = true) and inSheet).assertDoesNotExist()
            action(copy).assertDoesNotExist()
            sheetText(noCommit).assertExists()
            sheetText(warning).assertExists()
        }
    }

    @Test
    fun commandNamesTheCommit() {
        rule.setContent { Theme { PicturesSheet(NEEDED, commit, onCopy = {}, onCheck = {}, onDismiss = {}) } }
        sheetText(command).assertExists()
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
        val status = MutableStateFlow(NEEDED)
        rule.setContent {
            Theme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    PicturesSetting(status, onCheck = {}, commit = commit)
                }
            }
        }
        row().performClick()
        action(copy).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(command), writes) }
        sheetText(context.getString(R.string.copy_done)).assertIsDisplayed().assert(polite)
    }

    @Test
    fun checkAgainCallsCheck() {
        var status by mutableStateOf(UNKNOWN)
        var checks = 0
        rule.setContent { Theme { PicturesSheet(status, commit, onCopy = {}, onCheck = { checks++ }, onDismiss = {}) } }
        for ((i, state) in AddonStatus.entries.withIndex()) {
            rule.runOnIdle { status = state }
            checkAgain().performScrollTo().performClick()
            rule.runOnIdle { assertEquals(state.name, i + 1, checks) }
        }
    }

    @Test
    fun openingTheSheetAddsNoPing() {
        val status = MutableStateFlow(READY)
        var checks = 0
        rule.setContent { Theme { PicturesSetting(status, onCheck = { checks++ }, commit = commit) } }
        repeat(2) {
            row().performClick()
            sheetText(about).assertExists()
            rule.runOnIdle { assertEquals("opening must not check", 0, checks) }
            Espresso.pressBack()
            sheetText(about).assertDoesNotExist()
            rule.runOnIdle { assertEquals("dismissing must not check", 0, checks) }
        }
        row().performClick()
        checkAgain().performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, checks) }
    }

    @Test
    fun oneHapticPerRowTap() {
        val events = mutableListOf<String>()
        val haptics = object : Haptics {
            override fun selection() { events += "selection" }
            override fun light() { events += "light" }
        }
        rule.setContent {
            Theme {
                CompositionLocalProvider(LocalHaptics provides haptics) {
                    PicturesRow(READY) { events += "tap" }
                }
            }
        }
        repeat(2) { row().performTouchInput { click() } }
        rule.runOnIdle { assertEquals(listOf("selection", "tap", "selection", "tap"), events) }
    }

    @Test
    fun nullSlotDrawsNothing() {
        var withPictures by mutableStateOf(false)
        rule.setContent {
            Theme {
                val slot: (@Composable () -> Unit)? = if (withPictures) ({ Text("Picture slot content") }) else null
                SettingsScreen(
                    serverUrl = "", themeMode = ThemeMode.LIGHT, dynamicColor = false, pureBlack = false,
                    blur = false, chatFontScale = 1f, enterToSend = false, haptics = true, versionName = "0.1.0",
                    notifications = {}, pictures = slot, onConnection = {}, onThemeMode = {}, onDynamicColor = {},
                    onPureBlack = {}, onBlur = {}, onChatFontScale = {}, onEnterToSend = {}, onHaptics = {},
                    onLicenses = {}, onBack = {},
                )
            }
        }
        rule.onNodeWithText("Pictures").assertDoesNotExist()
        rule.runOnIdle { withPictures = true }
        rule.onNodeWithText("Picture slot content").performScrollTo().assertIsDisplayed()
        val relevant = listOf("Notifications", "Pictures", "Picture slot content", "About")
        val textInOrder = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }.filter { it in relevant }
        assertEquals(relevant, textInOrder)
    }

    @Test
    fun debugBuildHasNoCommit() {
        assertEquals("", BuildConfig.SERVER_COMMIT)
    }

    @Test
    fun wrapperFollowsTheStatus() {
        val status = MutableStateFlow(CHECKING)
        var checks = 0
        rule.setContent { Theme { PicturesSetting(status, onCheck = { checks++ }, commit = commit) } }
        row().assert(hasText("Checking")).performClick()
        sheetText("Checking").assertExists()
        rule.runOnIdle { status.value = READY }
        row().assert(hasText("Ready"))
        sheetText("Ready\n$ready").assert(polite)
        sheetText(command).assertDoesNotExist()
        rule.runOnIdle { status.value = NEEDED }
        row().assert(hasText("Add-on needed"))
        sheetText("Add-on needed\n$install").assert(polite)
        sheetText("Ready\n$ready").assertDoesNotExist()
        sheetText(command).assertExists()
        rule.runOnIdle { assertEquals(0, checks) }
    }

    @Test
    fun openSheetSurvivesStateRestoration() {
        val restoration = StateRestorationTester(rule)
        val status = MutableStateFlow(NEEDED)
        var checks = 0
        restoration.setContent { Theme { PicturesSetting(status, onCheck = { checks++ }, commit = commit) } }
        row().performClick()
        sheetText(command).assertExists()
        restoration.emulateSavedInstanceStateRestore()
        sheetText("Add-on needed\n$install").assertExists()
        sheetText(command).assertExists()
        rule.runOnIdle { assertEquals(0, checks) }
    }

    /** The production path: AppNav, the bound SettingsScreen overload, the slot, and the connection's own coordinator. */
    @Test
    fun settingsRowFollowsTheCurrentCoordinator() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val pings = AtomicInteger()
        val secondPing = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!request.target.endsWith("/apofis-media/v1/ping")) return MockResponse.Builder().code(500).build()
                if (pings.incrementAndGet() == 2) secondPing.await(10, TimeUnit.SECONDS) // held while the test looks
                return MockResponse.Builder().code(404).build() // no add-on route: NEEDED
            }
        }
        server.start()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val container = AppContainer(app, CredentialStore(app) { key }) { db }
        var shown by mutableStateOf(true)
        fun <T> bounded(block: suspend () -> T) = runBlocking { withTimeout(10_000) { block() } }
        fun connect(apiKey: String) = bounded { container.connect(Credentials(server.url("/").toString(), apiKey)) }
        try {
            connect("key-1")
            val first = checkNotNull(container.connection.value?.agentFiles)
            first.check()
            bounded { first.status.first { it == NEEDED } }
            val restoration = StateRestorationTester(rule)
            restoration.setContent { Theme { if (shown) AppNav(container) } }
            val menu = hasContentDescription(context.getString(R.string.drawer_open))
            rule.waitUntil(10_000) { rule.onAllNodes(menu).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(menu).performClick()
            rule.onNode(hasText("Settings") and hasClickAction()).performClick()
            row().performScrollTo().assert(hasText("Add-on needed")).performClick()
            rule.runOnIdle { assertEquals("opening must not check", 1, pings.get()) }

            restoration.emulateSavedInstanceStateRestore() // AppNav loads again before it shows Settings
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("Pictures") and hasClickAction() and !inSheet).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(10_000) { rule.onAllNodes(hasText(about) and inSheet).fetchSemanticsNodes().isNotEmpty() }
            sheetText(about).assertExists()

            checkAgain().performScrollTo().performClick()
            rule.runOnIdle { assertEquals("Check again starts the coordinator's check", CHECKING, first.status.value) }
            sheetText("Checking").assertExists()
            secondPing.countDown()
            bounded { first.status.first { it == NEEDED } }
            rule.runOnIdle { assertEquals("one tap, one ping", 2, pings.get()) }
            sheetText(command).assertDoesNotExist() // a debug build names no commit
            sheetText(noCommit).assertExists()

            connect("key-2")
            val second = checkNotNull(container.connection.value?.agentFiles)
            assertTrue("a switch builds a new coordinator", second !== first)
            rule.waitForIdle()
            row().assert(hasText("Checking")) // the new coordinator has not pinged yet
            sheetText(about).assertDoesNotExist()
        } finally {
            secondPing.countDown()
            shown = false
            rule.waitForIdle()
            bounded { container.scope.coroutineContext.job.cancelAndJoin() }
            db.close()
            server.close()
        }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h480dp-xhdpi")
    fun sheetScrollsToCheckAgain() {
        val status = MutableStateFlow(NEEDED)
        var checks = 0
        rule.setContent {
            Theme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    PicturesSetting(status, onCheck = { checks++ }, commit = commit)
                }
            }
        }
        row().performClick()
        assertFalse("the action starts below the fold", checkAgain().isDisplayed())
        checkAgain().assert(hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy)))
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            .performTouchInput { click() }
        rule.runOnIdle { assertEquals(1, checks) }
    }

    @Test
    fun stringsAreTheSpecTexts() {
        fun localized(locale: Locale) = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) })
        val en = localized(Locale.ENGLISH)
        val pl = localized(Locale.forLanguageTag("pl"))
        for ((key, english, polish) in listOf(
            Triple("settings_pictures", "Pictures", "Obrazy"),
            Triple("settings_pictures_checking", "Checking", "Sprawdzanie"),
            Triple("settings_pictures_ready", "Ready", "Gotowe"),
            Triple("settings_pictures_needed", "Add-on needed", "Brak dodatku"),
            Triple("settings_pictures_not_working", "Not working", "Nie działa"),
            Triple("settings_pictures_app_old", "Update Apofis", "Zaktualizuj Apofisa"),
            Triple("settings_pictures_error", "Could not verify", "Nie udało się sprawdzić"),
            Triple("pictures_about", about, "Obrazy tworzone przez agenta zostają na Twoim serwerze. Mały dodatek do Hermesa pozwala Apofisowi pobrać je Twoim kluczem API i pokazać w czacie. Pokazuje tylko obrazy zapisane w folderach cache/generated/images lub cache/images Twojego profilu Hermesa. Bez dodatku obrazy widać jako kafelki plików. Obrazy już zapisane na tym telefonie zostają dostępne."),
            Triple("pictures_ready", ready, "Dodatek zgłasza gotowość."),
            Triple("pictures_install", install, "Uruchom to polecenie na serwerze. Potem zrestartuj gateway Hermesa, na przykład poleceniem: hermes gateway restart"),
            Triple("pictures_key_warning", warning, "Po instalacji każdy, kto ma ten klucz API, może pobrać obrazy z tych dwóch folderów, także odebrane obrazy i te, których nie pokazano w czacie. Najpierw przeczytaj README dodatku."),
            Triple("pictures_not_working", notWorking, "Dodatek jest zainstalowany, ale nie działa z tą wersją Hermesa. Zajrzyj do README dodatku."),
            Triple("pictures_app_old", appOld, "Dodatek na serwerze jest nowszy niż ta aplikacja. Zaktualizuj Apofisa."),
            Triple("pictures_error", error, "Serwer nie odpowiedział, odrzucił klucz albo dał odpowiedź, której Apofis nie rozumie. Sprawdź połączenie i spróbuj ponownie."),
            Triple("pictures_no_commit", noCommit, "Ta wersja nie wskazuje opublikowanego commita, więc nie pokazuje polecenia instalacji. Użyj wersji z wydania albo zajrzyj do README dodatku."),
            Triple("pictures_check_again", "Check again", "Sprawdź ponownie"),
        )) {
            val id = en.resources.getIdentifier(key, "string", en.packageName)
            assertTrue("missing string $key", id != 0)
            assertEquals("en $key", english, en.getString(id))
            assertEquals("pl $key", polish, pl.getString(id))
        }
    }

    private companion object {
        const val about = "Pictures the agent makes stay on your server. A small Hermes add-on lets Apofis fetch them with your API key and show them in the chat. It shows only pictures saved in cache/generated/images or cache/images of your Hermes home. Without it, pictures show as file tiles. Pictures already saved on this phone stay available."
        const val ready = "The add-on reports that it is ready."
        const val install = "Run this command on the server. Then restart the Hermes gateway once, for example: hermes gateway restart"
        const val warning = "After the install, anyone with this API key can fetch pictures from these two folders, also received pictures and ones never shown in a chat. Read the add-on README first."
        const val notWorking = "The add-on is installed but does not work with this Hermes version. See the add-on README."
        const val appOld = "The add-on on the server is newer than this app. Update Apofis."
        const val error = "The server did not answer, refused the key, or gave an answer Apofis does not understand. Check the connection, then try again."
        const val noCommit = "This build names no published commit, so it shows no install command. Use a release build, or see the add-on README."
    }
}
