package pl.rycerz.apofis.ui.settings

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withTimeout
import pl.rycerz.apofis.push.UnifiedPushPort
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.notify.NotificationAccess
import pl.rycerz.apofis.notify.Runtime
import pl.rycerz.apofis.notify.ensureChannels
import pl.rycerz.apofis.push.FakePort
import pl.rycerz.apofis.push.FakePrefs
import pl.rycerz.apofis.push.FakeRecordApi
import pl.rycerz.apofis.push.FakeServer
import pl.rycerz.apofis.push.Keys
import pl.rycerz.apofis.push.NTFY_ORIGIN
import pl.rycerz.apofis.push.NTFY_PACKAGE
import pl.rycerz.apofis.push.PushRegistrar
import pl.rycerz.apofis.push.PushState
import pl.rycerz.apofis.push.PushUi
import pl.rycerz.apofis.push.TEST_WINDOW_MS
import pl.rycerz.apofis.push.TestPolicy
import pl.rycerz.apofis.push.TestPush
import pl.rycerz.apofis.push.VALID
import pl.rycerz.apofis.push.registrationOf
import pl.rycerz.apofis.push.validateEndpoint
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.theme.ApofisTheme

private const val WATCHDOG_MS = 10_000L // real-time watchdog only: every wait ends on a state, not on time

/** A latch inside a production call: [pass] completes [entered] and blocks until [open]; both bounded by the watchdog. */
private class Gate {
    val entered = CompletableDeferred<Unit>()
    val open = CompletableDeferred<Unit>()
    fun pass() {
        entered.complete(Unit)
        runBlocking { withTimeout(WATCHDOG_MS) { open.await() } }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class NotificationsRowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val notifyPrefs = app.getSharedPreferences("notifications-row-test", Context.MODE_PRIVATE)

    // The push world, as in PushRegistrarTest: real registrar, fake connector and server.
    private val server = FakeServer("https://a.example/")
    private val api = FakeRecordApi(server)
    private val apiB = FakeRecordApi(FakeServer("https://b.example/"))
    private var current: FakeRecordApi = api
    private val port = FakePort()

    // Gates a test can arm inside production calls (each fires once).
    private var apiGate: Gate? = null
    private var registerGate: Gate? = null
    private val gatedPort = object : UnifiedPushPort by port {
        override fun register(c: Context, instance: String, journal: (String, String) -> Unit) {
            registerGate?.let { registerGate = null; it.pass() }
            port.register(c, instance, journal)
        }
    }
    private val prefs = FakePrefs(mutableMapOf(Keys.INSTALL_ID to "0b0e9c1e-2f4a-4c55-9d1e-7a3b5c6d7e8f"))
    private var connection = 0L
    private var epoch = 0L
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val registrar by lazy {
        PushRegistrar(app, prefs, { apiGate?.let { apiGate = null; it.pass() }; current }, { connection }, { 1_000_000_000L }, background, TestPolicy(), gatedPort, { epoch })
    }

    // The commands the UI starts: Unconfined, so a command is admitted inside the tap; joined through [commands].
    private val commands = SupervisorJob()
    private val uiCommands by lazy { PushCommands(CoroutineScope(commands + Dispatchers.Unconfined)) }

    // A held dispatcher, as Dispatchers.Default can be: nothing of a command runs until the test runs its dispatches.
    private val held = LinkedBlockingQueue<Runnable>()
    private val heldCommands by lazy { PushCommands(CoroutineScope(commands + Executor { held.put(it) }.asCoroutineDispatcher())) }

    /** Runs the held dispatches on this (the main) thread until [done]; fails instead of hanging when none comes. */
    private fun runHeld(done: () -> Boolean) {
        while (!done()) (held.poll(WATCHDOG_MS, TimeUnit.MILLISECONDS) ?: throw AssertionError("no dispatch came")).run()
    }

    private fun commandsDone() = commands.children.none { it.isActive }

    // The test push, with an injected clock and a transport that never leaves the process.
    private var elapsed = 5_000_000L
    private var answer = 200
    private val sent = mutableListOf<String>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        sent += chain.request().url.toString()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(answer).message("x").body("".toResponseBody()).build()
    }.build()
    private val testPush = TestPush({ elapsed }, client) { validateEndpoint(it, setOf(NTFY_ORIGIN), null) }

    @Before
    fun setUp() {
        // PublishWorker.recover (called by the registrar and by AppContainer.connect) needs WorkManager; nothing runs its work.
        WorkManagerTestInitHelper.initializeTestWorkManager(app, androidx.work.Configuration.Builder()
            .setTaskExecutor(androidx.work.testing.SynchronousExecutor()).setExecutor { }.build())
        notifyPrefs.edit().clear().commit()
        ensureChannels(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        background.cancel()
        commands.cancel()
        assertTrue("never a notification", shadowOf(nm).allNotifications.isEmpty())
        assertTrue("nothing about the endpoint is logged", ShadowLog.getLogs().none { "upAbC123xyz" in it.msg || "tok-" in it.msg })
    }

    private fun setting(commands: PushCommands = uiCommands) {
        rule.setContent {
            ApofisTheme(ThemeMode.LIGHT, dynamicColor = false, pureBlack = false, reduceMotion = true, blur = false) {
                NotificationsSetting({ registrar }, { testPush }, notifyPrefs, commands)
            }
        }
        rule.waitUntil(WATCHDOG_MS) { rule.onAllNodes(hasText(text(R.string.settings_notifications)) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Nodes with [what] inside the sheet's own window. */
    private fun inSheet(what: String) =
        rule.onAllNodes(hasText(what, substring = true) and hasAnyAncestor(hasTestTag(SHEET_TAG)), useUnmergedTree = true).fetchSemanticsNodes()

    private fun waitInSheet(what: String) = rule.waitUntil(WATCHDOG_MS) { inSheet(what).isNotEmpty() }

    private fun await(d: CompletableDeferred<Unit>) = runBlocking { withTimeout(WATCHDOG_MS) { d.await() } }

    /** To the record API B on a new connection, in AppContainer.connect's order. */
    private fun switchToB() = runBlocking {
        withTimeout(WATCHDOG_MS) {
            registrar.prepareSwitch() // returns before anything else moves
            connection++ // the generation fence
            epoch++ // with the switch marker
            current = apiB
            registrar.reconcileLocal() // local recovery: the old registration unregistered, a new one registered
        }
    }

    private fun subscribed(instance: String) = "tok-$instance" in port.subscribed

    private fun text(id: Int) = app.getString(id)

    private fun waitFor(what: String) = rule.waitUntil(WATCHDOG_MS) { rule.onAllNodes(hasText(what, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun joinCommands() = runBlocking { commands.children.forEach { it.join() } }

    private fun endpointArrives(url: String = VALID) {
        assertTrue(prefs.edit().putString(Keys.ENDPOINT_NEW, url).putString(Keys.ENDPOINT_NEW_TOKEN, registrationOf(prefs)?.token).commit())
    }

    private fun turnedOn() = runBlocking {
        registrar.enableNow()
        endpointArrives()
        registrar.publishPending()
        assertEquals(PushState.On(NTFY_PACKAGE), registrar.ui.value.state)
    }

    /** The user has seen the system dialog once and declined it. */
    private fun denied() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifyPrefs.edit().putBoolean("permission_asked", true).commit()
    }

    private fun nextStarted(): Intent? = shadowOf(rule.activity).nextStartedActivity

    private fun allText(): List<String> = rule.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun turnOffViaDialog() {
        rule.onNodeWithText(text(R.string.settings_notif_turn_off)).performScrollTo().performClick()
        rule.onAllNodes(hasText(text(R.string.settings_notif_turn_off_text))).fetchSemanticsNodes().single()
        rule.onNode(hasText(text(R.string.settings_notif_turn_off)) and hasAnyAncestor(hasAnyDescendant(hasText(text(R.string.settings_notif_turn_off_title))))).performClick()
    }

    private fun row() = rule.onNodeWithText(text(R.string.settings_notifications))

    private fun resume() {
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    @Test
    fun eachConditionSaysWhatIsWrongAndOffersItsFix() {
        fun ui(push: PushState, runtime: Runtime = Runtime.GRANTED, app: Boolean = true, answers: Boolean = true) =
            NotificationsUi(NotificationAccess(runtime, app, true, answers), PushUi(push), null)
        val on = PushState.On(NTFY_PACKAGE)
        val settings = SheetAction.SYSTEM_SETTINGS
        val off = SheetAction.TURN_OFF
        data class Case(val ui: NotificationsUi, val value: Int, val tap: RowTap, val actions: List<SheetAction>)
        for (c in listOf(
            Case(ui(on, runtime = Runtime.NEVER_ASKED), R.string.settings_notif_blocked, RowTap.ASK, listOf(settings, off)),
            Case(ui(PushState.Off, runtime = Runtime.DENIED), R.string.settings_notif_blocked, RowTap.SYSTEM_SETTINGS, listOf(settings)),
            Case(ui(on, app = false), R.string.settings_notif_blocked, RowTap.SHEET, listOf(settings, off)),
            Case(ui(on, answers = false), R.string.settings_notif_channel_blocked, RowTap.SHEET, listOf(settings, off)),
            Case(ui(PushState.NoDistributor), R.string.settings_notif_no_distributor, RowTap.GET_NTFY, emptyList()),
            Case(ui(PushState.Off), R.string.settings_notif_off, RowTap.ENABLE, emptyList()),
            Case(ui(PushState.Registering), R.string.settings_notif_registering, RowTap.SHEET, listOf(off)),
            Case(ui(PushState.ServerError(NTFY_PACKAGE)), R.string.settings_notif_server_error, RowTap.SHEET, listOf(SheetAction.RETRY, off)),
            Case(ui(on), R.string.settings_notif_on, RowTap.SHEET, listOf(SheetAction.TEST, off)),
            Case(ui(on, runtime = Runtime.NOT_NEEDED), R.string.settings_notif_on, RowTap.SHEET, listOf(SheetAction.TEST, off)), // API 31
        )) {
            assertEquals("value of $c", text(c.value), text(valueOf(c.ui)))
            assertEquals("tap of $c", c.tap, tapOf(c.ui))
            assertEquals("sheet of $c", c.actions, actionsOf(c.ui))
        }
        assertEquals(R.string.settings_notif_fallback, summaryOf(ui(PushState.Off)))
        assertEquals(R.drawable.lucide_bell, iconOf(ui(on)))
        assertEquals(R.drawable.lucide_bell_off, iconOf(ui(on, runtime = Runtime.DENIED)))
    }

    @Test
    fun offTapTurnsPushOn() {
        setting()
        row().performClick()
        waitFor(text(R.string.settings_notif_registering))
        assertEquals(listOf("save $NTFY_PACKAGE", "register g1"), port.calls)
    }

    @Test
    fun noDistributorTapOpensTheNtfyPage() {
        port.installed.clear()
        setting()
        rule.onNodeWithText(text(R.string.settings_notif_no_distributor), substring = true).assertIsDisplayed()
        row().performClick()
        assertEquals("https://f-droid.org/packages/io.heckel.ntfy", nextStarted()!!.dataString)
    }

    @Test
    fun deniedWithPushOffOpensTheSystemSettings() {
        denied()
        setting()
        row().performClick()
        val intent = nextStarted()!!
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    fun thePermissionIsAskedOnlyOnATap() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS) // never asked
        setting()
        resume()
        rule.waitForIdle()
        assertNull("never asked by itself", shadowOf(rule.activity).lastRequestedPermission)
        row().performClick()
        rule.waitUntil(WATCHDOG_MS) { shadowOf(rule.activity).lastRequestedPermission != null }
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(rule.activity).lastRequestedPermission.requestedPermissions.toList())
    }

    @Test
    fun comingBackToTheAppReadsTheStateAgain() {
        setting()
        rule.onNodeWithText(text(R.string.settings_notif_off), substring = true).assertIsDisplayed()
        port.installed.clear() // ntfy uninstalled while the app was away
        resume()
        waitFor(text(R.string.settings_notif_no_distributor))
        shadowOf(nm).setNotificationsEnabled(false) // blocked in system settings meanwhile
        resume()
        waitFor(text(R.string.settings_notif_blocked))
    }

    @Test
    fun turnOffIsReachableWhenBlocked() {
        turnedOn()
        denied()
        setting()
        row().performClick()
        turnOffViaDialog()
        joinCommands()
        waitFor(text(R.string.settings_notif_fallback))
        assertEquals(PushState.Off, registrar.ui.value.state)
        assertTrue("applied: no failure line", inSheet(text(R.string.settings_notif_turn_off_failed)).isEmpty())
        assertTrue(port.calls.any { it.startsWith("unregister g1") })
    }

    @Test
    fun retryAfterAServerErrorAsksTheServerAgain() {
        turnedOn()
        api.failWith = ApiError.Http(500, null)
        runBlocking { registrar.verify(force = true) }
        api.failWith = null
        setting()
        row().performClick()
        rule.onNodeWithText(text(R.string.settings_notif_retry)).performClick()
        joinCommands()
        waitFor(text(R.string.settings_notif_on))
    }

    @Test
    fun theTestPushSaysSentArrivedNoneOrFailed() {
        turnedOn()
        setting()
        row().performClick()
        val send = rule.onNodeWithText(text(R.string.settings_notif_test))

        send.performClick()
        joinCommands()
        waitFor(text(R.string.settings_notif_test_sent))
        assertEquals(listOf(VALID), sent)
        testPush.onWake(registrar.ui.value.testOwner!!) // what the receiver does for a delivered message of this registration
        waitFor(text(R.string.settings_notif_test_received))

        elapsed += 10_000
        send.performClick()
        joinCommands()
        waitFor(text(R.string.settings_notif_test_sent))
        elapsed += TEST_WINDOW_MS // the window ends; the open sheet closes it on its next tick
        rule.mainClock.advanceTimeBy(1_100)
        waitFor(text(R.string.settings_notif_test_none))

        elapsed += 10_000
        answer = 500
        send.performClick()
        joinCommands()
        waitFor(text(R.string.settings_notif_test_failed))
        assertEquals(3, sent.size)
    }

    @Test
    fun theSheetNeverShowsTheEndpoint() {
        turnedOn()
        setting()
        row().performClick()
        rule.onNodeWithText(text(R.string.settings_notif_test)).performClick()
        joinCommands()
        waitFor(text(R.string.settings_notif_test_sent))
        val shown = allText()
        val secrets = listOf(VALID, "upAbC123xyz_-9", "ntfy.sh", registrationOf(prefs)!!.token!!, prefs.getString(Keys.RECORD, null)!!)
        for (secret in secrets) assertTrue("$secret is never shown", shown.none { secret in it })
    }

    @Test
    fun twoEnableTapsAdmitOneCommand() {
        setting()
        val registering = Gate().also { registerGate = it }
        row().performClick()
        await(registering.entered) // the first enable is outstanding; the row still offers enable
        row().performClick()
        registering.open.complete(Unit)
        joinCommands()
        waitFor(text(R.string.settings_notif_registering))
        assertEquals(1, port.calls.count { it.startsWith("register") })
    }

    /** Off confirmed after the server switch's preparation and admitted before its fence, run after it: dropped. */
    @Test
    fun aTurnOffDroppedByAServerSwitchIsSaidAndCanBeRetried() {
        turnedOn()
        setting(heldCommands)
        row().performClick()
        runBlocking { withTimeout(WATCHDOG_MS) { registrar.prepareSwitch() } } // the switch starts first
        turnOffViaDialog()
        val inside = Gate().also { apiGate = it }
        (held.poll(WATCHDOG_MS, TimeUnit.MILLISECONDS) ?: throw AssertionError("no dispatch came")).run() // admitted here
        await(inside.entered) // inside the Off, before it commits
        connection++
        epoch++
        inside.open.complete(Unit)
        runHeld(::commandsDone)
        current = apiB
        runBlocking { withTimeout(WATCHDOG_MS) { registrar.reconcileLocal() } }

        waitInSheet(text(R.string.settings_notif_turn_off_failed))
        assertTrue("push stays on for the new connection", subscribed("g2") && !subscribed("g1"))
        turnOffViaDialog()
        runHeld(::commandsDone)
        waitInSheet(text(R.string.settings_notif_off))
        assertFalse(subscribed("g2") || prefs.getBoolean(Keys.ENABLED, false))
    }

    @Test
    fun aTestResultOfTheOldServerIsNotShownForTheNew() {
        turnedOn()
        setting()
        row().performClick()
        rule.onNodeWithText(text(R.string.settings_notif_test)).performClick()
        joinCommands()
        testPush.onWake(registrar.ui.value.testOwner!!)
        waitInSheet(text(R.string.settings_notif_test_received))

        switchToB()
        endpointArrives()
        runBlocking { withTimeout(WATCHDOG_MS) { registrar.publishPending() } }
        rule.waitUntil(WATCHDOG_MS) { inSheet(text(R.string.settings_notif_test)).isNotEmpty() && inSheet(text(R.string.settings_notif_test_received)).isEmpty() }
    }
}
