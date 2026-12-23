package pl.rycerz.apofis.e2e

import android.graphics.Rect
import android.os.SystemClock
import android.util.Xml
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.StringReader
import java.util.UUID
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

private const val OTHER = "com.example.other"
private val SECTIONS = listOf("settings_connection", "settings_appearance", "settings_behaviour", "settings_notifications", "settings_about")
private val VALUES = listOf(
    "settings_notif_on", "settings_notif_off", "settings_notif_no_distributor", "settings_notif_blocked",
    "settings_notif_channel_blocked", "settings_notif_registering", "settings_notif_server_error",
)

/**
 * Push against the private server of run.sh, whose real push hook posts to its fake ntfy. Each scenario starts from
 * cleared app data with its own install id and the fake's loopback origin in the push prefs, connects, and drives
 * Settings, Notifications. The e2e APK is the distributor ([FakeDistributor]). Only [pushWakesKilledApp] starts a run.
 */
@RunWith(AndroidJUnit4::class)
class PushE2eTest {
    private val app = AppDriver()

    @get:Rule val name = TestName()

    @get:Rule val evidence = Evidence(app)

    private val install = UUID.randomUUID().toString()
    private lateinit var push: Push
    private lateinit var session: String

    @Before
    fun start() {
        push = Push(app)
        app.freshStart {
            // The debug build accepts a loopback origin only through this test key (push/Policy.kt in src/debug).
            val xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n" +
                "<string name=\"install_id\">$install</string>\n<string name=\"e2e_origin\">${push.origin}</string>\n</map>"
            app.shell("run-as $APP mkdir -p shared_prefs")
            app.shell("run-as $APP tee shared_prefs/push.xml", "$xml\n") // stdin passes through run-as, as for sqlite3
        }
        session = app.connect(app.directUrl)
    }

    // ---- no model run

    /**
     * Enable, a cold wake with nothing stored, a foreign distributor's temp-unavailable and migration, enable again, and
     * the distributor's unregistration; the records stay on the server throughout. The claim for the foreign package is
     * narrow: push Off after the migration, an UNREGISTER with the old token, no further REGISTER at this test
     * distributor and no stored mention of it. Where an outgoing REGISTER goes is covered by the unit tests.
     */
    @Test
    fun connectorLifecycle() {
        openSettings()
        enablePush()
        assertRecord(1, current = true)
        if (!app.sessionGone(recordId(2))) fail("A second record exists after one enable")
        val first = push.token()

        // A cold delivery with no stored run and an empty outbox: the app starts, checks, posts nothing, does not crash.
        killInBackground()
        val since = app.deviceTime()
        deliverQuietly(since, "an arbitrary body".toByteArray(), "the cold delivery")
        if (app.pidof().first != 0) fail("The app is not running after the cold delivery")
        assertQuiet(since)

        app.launch()
        openSettings()
        awaitRow("settings_notif_on")
        val registered = push.registrations().size
        push.tempUnavailable(OTHER)
        SystemClock.sleep(3_000)
        awaitRow("settings_notif_on")
        assertNoTrace(OTHER)
        push.migrate(OTHER)
        awaitRow("settings_notif_off") // the migration is taken as an unregistration
        app.waitFor("the app unregistering its old token at the e2e distributor", 15_000) { push.unregistrations().any { it.token == first } }
        assertNoTrace(OTHER)
        if (push.registrations().size != registered) fail("The app registered again at the test distributor after the migration")
        assertRecord(1, current = false) // the app never deletes a record

        // Enabling again reserves the next id of the same install (its sequence survives Off), with a new token.
        enablePush()
        if (push.token() == first) fail("The second enable reused the revoked token")
        assertRecord(2, current = true)
        assertRecord(1, current = false)
        push.unregister()
        awaitRow("settings_notif_off")
        assertRecord(2, current = false)
        assertRecord(1, current = false)
        app.screenshot(name.methodName)
    }

    /** Hostile and odd pushes with push on and nothing stored: same process, no crash, none posted, checks find no run. */
    @Test
    fun hostilePushes() {
        openSettings()
        enablePush()
        val since = app.deviceTime()
        val (rc, pid) = app.pidof()
        if (rc != 0 || !Regex("\\d+").matches(pid)) fail("The app is not running before the pushes (exit $rc)")
        deliverQuietly(since, ByteArray(0), "the hostile pushes") {
            push.deliver(ByteArray(4096) { 0xFF.toByte() })
            push.deliver("""{"kind":7}""".toByteArray())
            repeat(20) { push.deliver("""{"session_id":"apofis-${UUID.randomUUID()}","kind":"finished"}""".toByteArray()) }
        }
        val (after, pidAfter) = app.pidof()
        if (after != 0 || pidAfter != pid) fail("The app's process changed during the pushes (pid $pid, then \"$pidAfter\", exit $after)")
        assertQuiet(since)
        app.screenshot(name.methodName)
    }

    /** Blocked notifications in Settings, then the body-blind test push: one delivered, one not. */
    @Test
    fun permissionAndTestPush() {
        openSettings()
        enablePush()
        app.shell("pm revoke $APP $POST_NOTIFICATIONS") // the system kills the app for this
        app.launch()
        openSettings()
        awaitRow("settings_notif_blocked")
        // Never asked in the app (the test granted it): the first tap asks; the dialog's deny button refuses.
        tapRow()
        val deny = { app.nodes { it.viewIdResourceName?.endsWith(":id/permission_deny_button") == true && it.packageName?.endsWith("permissioncontroller") == true }.singleOrNull() }
        app.waitFor("the system's notification permission dialog (its deny button)", 15_000) { deny() != null }
        if (deny()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) fail("Tapping the permission dialog's deny button failed")
        app.waitFor("the app in front again", 15_000) { app.device.currentPackageName == APP }
        awaitRow("settings_notif_blocked")
        tapRow()
        sheetAction("settings_notif_system")
        sheetAction("settings_notif_turn_off")
        if (inSheet(app.str("settings_notif_test")) != null) fail("A blocked sheet offers the test push")
        app.device.pressBack()
        val out = app.shell("pm grant $APP $POST_NOTIFICATIONS")
        if (out.isNotBlank()) fail("pm grant failed: $out")
        app.device.pressHome()
        app.launch() // resumed: Settings reads the access again
        if (!onSettings()) openSettings()
        awaitRow("settings_notif_on")

        tapRow()
        val since = app.deviceTime()
        sheetAction("settings_notif_test").performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val firstSend = SystemClock.uptimeMillis()
        app.waitFor("Test sent, waiting", 15_000) { app.has(app.str("settings_notif_test_sent")) }
        val body = pollFor()
        if (body.decodeToString() != """{"kind":"test"}""") fail("The test push body is not the app's own test body")
        // At the delivery boundary: still waiting, nothing arrived yet; then the result follows this delivery.
        if (!app.has(app.str("settings_notif_test_sent")) || app.has(app.str("settings_notif_test_received"))) {
            fail("The test result changed before the delivery")
        }
        // A test push is a delivered push: it starts a wake check, which finds no run and settles nothing.
        deliverQuietly(since, body, "the test push")
        app.waitFor("A push arrived", 30_000) { app.has(app.str("settings_notif_test_received")) }
        assertQuiet(since)

        // A second test within 10 s is refused silently: send it after that, and deliver nothing.
        SystemClock.sleep((11_000 - (SystemClock.uptimeMillis() - firstSend)).coerceAtLeast(0))
        sheetAction("settings_notif_test").performAction(AccessibilityNodeInfo.ACTION_CLICK)
        app.waitFor("Test sent, waiting (second test)", 15_000) { app.has(app.str("settings_notif_test_sent")) }
        pollFor() // taken from the topic, never delivered
        app.waitFor("No push arrived after the 60 s window", 80_000) { app.has(app.str("settings_notif_test_none")) }
        app.screenshot(name.methodName)
    }

    // ---- one model run

    /**
     * The app is killed while its run goes on; once the server has finished the run, its hook posts the wake to the fake
     * ntfy; delivered, it starts the app, whose check settles the run and notifies. Right before the delivery the process
     * is gone and the chat has exactly its stored run, so only the push can explain the notification.
     */
    @Test
    fun pushWakesKilledApp() {
        openSettings()
        enablePush()
        assertRecord(1, current = true)
        app.device.pressBack()
        val marker = "apofis-e2e-8"
        // One turn with a tool call long enough to get the process down before the run ends.
        val prompt = "Automated app test 8. Use the terminal tool to run exactly this command: sleep 45 # $marker . " +
            "Then reply with one short sentence that includes $marker."
        app.send(session, prompt)
        var runId = ""
        app.waitFor("the run stored by the app", 60_000, meanwhile = app::failOnApproval) {
            app.query("SELECT runId FROM ActiveRunEntity WHERE sessionKey = '$session';")?.singleOrNull()?.also { runId = it } != null
        }
        killInBackground()
        app.waitFor("the run completed on the server", 300_000) { app.runRecord(runId).optString("status") == "completed" }
        app.waitFor("the final answer with $marker on the server", 30_000) { finals(app.serverMessages(session)).any { marker in it } }

        val since = app.deviceTime() // the log cursor, before every read it bounds
        val body = pollFor()
        if (body.decodeToString() != """{"kind":"finished"}""" || push.poll() != null) fail("Not proved: the topic did not hold exactly the hook's one wake")
        val title = app.serverSession(session)?.getString("title") ?: fail("The chat is not on the server")
        // Every slow read first, then as the last step the process found gone, then the broadcast with nothing between.
        val stored = app.query(
            "SELECT (SELECT group_concat(runId) FROM ActiveRunEntity WHERE sessionKey = '$session'), " +
                "(SELECT count(*) FROM PendingSendEntity WHERE sessionKey = '$session' AND state IN ('queued', 'steering')), " +
                "(SELECT count(*) FROM NoticeOutboxEntity);",
        )
        if (stored != listOf("$runId|0|0")) fail("Not proved: not the stored run alone, with no queued send and an empty outbox: $stored")
        val before = app.wakeLines(since)
        if (before.any { (wakeLine(it)?.settled ?: 1) > 0 }) fail("Not proved: a check settled (or logged unreadably) before the delivery")
        if (app.notificationsTagged(session).isNotEmpty()) fail("Not proved: a notification for the chat was already posted")
        val (rc, pids) = app.pidof()
        if (rc != 1 || pids.isNotEmpty()) fail("Not proved: the app process is not gone at the delivery")
        push.deliver(body)
        app.waitFor("one new notification of this chat", 60_000) { app.notificationsTagged(session).size == 1 }
        app.device.openNotification()
        var row: AccessibilityNodeInfo? = null
        app.waitFor("that notification in the shade with the chat title and \"${app.str("notif_reply_finished")}\"", 30_000) {
            notificationRows(title).singleOrNull()?.also { row = it } != null
        }
        if (app.notificationsTagged(session).size != 1) fail("Not proved: not exactly one notification of this chat")
        // The settling check logs its line after the post: wait for it, then read the lines once.
        app.waitFor("the settling check's line", 30_000) { app.wakeLines(since).drop(before.size).any { (wakeLine(it)?.settled ?: 0) > 0 } }
        val lines = app.wakeLines(since)
        if (lines.take(before.size) != before || !provedByPush(before, lines.drop(before.size))) fail("Not proved: the settling check was not the push's alone: $lines")
        if (row?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) fail("Tapping the notification failed")
        app.waitFor("this chat (its key) with the marker reply", 30_000) { app.snapshot().let { t -> t.chatKey() == session && t.replyWith(prompt, marker) != null } }
        app.screenshot(name.methodName)
    }

    // ---- helpers

    /** The shade's notification rows that show both [title] and "Reply finished" in their own texts. */
    private fun notificationRows(title: String): List<AccessibilityNodeInfo> {
        val finished = app.str("notif_reply_finished")
        fun shows(n: AccessibilityNodeInfo) = n.isClickable &&
            app.nodesIn(n) { true }.flatMap { listOfNotNull(it.text?.toString(), it.contentDescription?.toString()) }.let { t -> t.any { title in it } && t.any { finished in it } }
        return app.nodes(::shows).filter { n -> (0 until n.childCount).mapNotNull(n::getChild).none(::shows) }
    }

    private fun killInBackground() {
        app.device.pressHome()
        val (rc, pid) = app.pidof()
        if (rc != 0 || !Regex("\\d+").matches(pid)) fail("Could not read the app's pid before killing it (exit $rc)")
        // am kill ends only a process that is safe to kill (cached): asked again until background work has ended. Never
        // force-stop, which would leave the app stopped, so no distributor broadcast could start it.
        app.waitFor("the app process $pid gone after am kill", 90_000, meanwhile = { app.shell("am kill $APP") }) {
            val (after, pids) = app.pidof()
            after == 1 && pids.isEmpty() && app.processGone(pid)
        }
    }

    /**
     * Delivers [body] (and whatever [more] delivers right after) and waits for the new wake check that this delivery
     * caused: new lines with a push cause, every new line a check that took no run and settled nothing.
     */
    private fun deliverQuietly(since: String, body: ByteArray, what: String, more: () -> Unit = {}) {
        val before = app.wakeLines(since).size
        push.deliver(body)
        more()
        app.waitFor("the push-caused wake check after $what", 60_000) { app.wakeLines(since).drop(before).any { wakeLine(it)?.cause == "push" } }
        val new = app.wakeLines(since).drop(before)
        if (!quietPushChecked(new)) fail("The wake checks after $what were not quiet push checks: $new")
    }

    /** None of the app's notifications is active and no crash was logged since [since] (both reads must succeed). */
    private fun assertQuiet(since: String) {
        val posted = app.notifications()
        if (posted.isNotEmpty()) fail("The app has ${posted.size} active notification(s)")
        val crashed = app.crashes(since)
        if (crashed.isNotEmpty()) fail("The app crashed (${crashed.size} crash log lines)")
    }

    /** Neither the app's prefs nor its databases mention [pkg]: no registration with it was stored. */
    private fun assertNoTrace(pkg: String) {
        val r = app.sh("run-as $APP grep -rlF -- $pkg shared_prefs databases; echo rc=$?").trim()
        if (r != "rc=1") fail("The app's data mentions $pkg (or could not be searched)")
    }

    private fun recordId(seq: Int) = "apofis-push-$install-$seq"

    /** Record -[seq] is on the server, from the API, hidden, titled as the app titles it; the [current] one is the app's own. */
    private fun assertRecord(seq: Int, current: Boolean) {
        val id = recordId(seq)
        app.waitFor("record -$seq on the server${if (current) " as the app's current record" else ""}", 30_000) {
            val s = app.serverSession(id) ?: return@waitFor false
            val title = s.optString("title")
            val ours = s.optString("source") == "api_server" && s.optBoolean("hidden") && Regex("$id op-[0-9a-f]{16}").matches(title)
            ours && (!current || pushPrefs(app.pushPrefsRead())?.let { it["record"] == id && it["record_title"] == title && it["endpoint"] == push.endpoint } == true)
        }
        app.log("record -$seq checked")
    }

    private fun pollFor(): ByteArray {
        var body: ByteArray? = null
        app.waitFor("a message at the fake ntfy topic", 20_000) { push.poll().also { body = it } != null }
        return body!!
    }

    // ---- Settings, found by text and tag, scrolled to

    private fun AccessibilityNodeInfo.texts(): List<String> = app.nodesIn(this) { true }.mapNotNull { it.text?.toString() }

    /** Settings is on screen: one of its section headings is visible. */
    private fun onSettings() = app.nodes { it.isHeading && it.isVisibleToUser && it.text?.toString() in SECTIONS.map(app::str) }.isNotEmpty()

    /** Opens Settings (from the chat's drawer) and scrolls its list until the Notifications group is on screen. */
    private fun openSettings() {
        if (!onSettings()) {
            app.click(app.str("drawer_open"))
            app.click(app.str("settings_title"))
            app.waitFor("Settings", 15_000) { onSettings() }
        }
    }

    private fun has(n: AccessibilityNodeInfo, p: (AccessibilityNodeInfo) -> Boolean) = app.nodesIn(n, p).isNotEmpty()

    /**
     * The Settings screen's own scrolling container: in the app window showing the "Settings" title (a sheet is a window
     * of its own without it), the visible scrollable holding its section headings.
     */
    private fun settingsList(): AccessibilityNodeInfo? {
        val titles = SECTIONS.map(app::str)
        return app.appRoots().filter { r -> has(r) { it.text?.toString() == app.str("settings_title") } }.firstNotNullOfOrNull { r ->
            app.nodesIn(r) { n -> n.isScrollable && n.isVisibleToUser && has(n) { it.isHeading && it.text?.toString() in titles } }.firstOrNull()
        }
    }

    /** The Notifications row: the clickable node whose texts start with the row title (not the section heading). */
    private fun rowNode(): AccessibilityNodeInfo? =
        app.nodes { it.isClickable && segments(it.texts()).firstOrNull() == app.str("settings_notifications") }.singleOrNull()

    /** The row's own title (clickable or not yet: a row still loading shows its title only), never the section heading. */
    private fun rowTitle(): AccessibilityNodeInfo? =
        app.nodes { n ->
            !n.isHeading && (n.text?.toString() == app.str("settings_notifications") || (n.isClickable && segments(n.texts()).firstOrNull() == app.str("settings_notifications")))
        }.firstOrNull()

    /** Discovers the row by the bounded scroll first (it may not exist until the list has scrolled to it). */
    private fun showRow() = discover("the Notifications row", ::settingsList) { rowTitle() }

    /** The row's value, by the app's own string names (reading needs no scrolling: the value is its own node text). */
    private fun rowValue(): String? {
        val shown = segments(rowNode()?.texts() ?: return null)
        return VALUES.firstOrNull { app.str(it) in shown.drop(1) }
    }

    private fun awaitRow(value: String) {
        showRow()
        app.waitFor("Notifications showing \"${app.str(value)}\"", 60_000) { rowValue() == value }
    }

    private fun tapRow() {
        showRow()
        app.waitFor("the Notifications row available", 30_000) { rowNode()?.isEnabled == true }
        if (rowNode()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) fail("Tapping the Notifications row failed")
    }

    /**
     * The open Notifications sheet: the app window that shows the "Notifications" title and not the "Settings" title (the
     * sheet is a window of its own, where test tags are not exposed); its scrolling column when it has one.
     */
    private fun sheet(): AccessibilityNodeInfo? {
        val title = app.str("settings_notifications")
        val root = app.appRoots().singleOrNull { r ->
            has(r) { it.text?.toString() == title } && !has(r) { it.text?.toString() == app.str("settings_title") }
        } ?: return null
        return app.nodesIn(root) { it.isScrollable }.firstOrNull() ?: root
    }

    /** The node labelled [label] inside [root] (the kept sheet root), clickable or not. */
    private fun labelIn(root: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        root.refresh()
        return app.nodesIn(root) { (it.text ?: it.contentDescription)?.toString() == label }.firstOrNull()
    }

    private fun inSheet(label: String): AccessibilityNodeInfo? = sheet()?.let { labelIn(it, label) }?.let(app::clickableOf)

    /** A sheet action by its string: discovered by the bounded scroll in the sheet (its root kept), then enabled. */
    private fun sheetAction(stringName: String): AccessibilityNodeInfo {
        val label = app.str(stringName)
        val found = discover("\"$label\" in the sheet", ::sheet) { root -> labelIn(root, label) }
        app.waitFor("an enabled \"$label\" in the sheet", 30_000) { found.refresh() && app.clickableOf(found)?.isEnabled == true }
        return app.clickableOf(found) ?: fail("\"$label\" in the sheet is not a control")
    }

    /** [reveal] in the [container] selected for [what], repeated until the target exists (still loading) or 30 s pass. */
    private fun discover(what: String, container: () -> AccessibilityNodeInfo?, finder: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        app.waitFor("$what, scrolled to", 30_000) { container()?.let { c -> reveal(c) { finder(c) } }?.also { found = it } != null }
        return found!!
    }

    /**
     * The visible node [find] returns, looked for before each scroll of [container], forward and then backward. A
     * direction ends when a scroll is refused or nothing visible changed. Unlike [AppDriver.seek], a container replaced
     * meanwhile (a sheet still opening) is no failure: null, and the caller takes the new one.
     */
    private fun reveal(container: AccessibilityNodeInfo, find: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        fun hit() = find()?.takeIf { it.isVisibleToUser }
        fun shown(): List<String> {
            container.refresh()
            return app.nodesIn(container) { it.isVisibleToUser }.map { "${it.text}@" + Rect().also(it::getBoundsInScreen) }
        }
        for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            for (step in 1..15) {
                hit()?.let { return it }
                val before = shown()
                if (!container.performAction(action)) break
                app.device.waitForIdle()
                if (shown() == before) break
            }
        }
        return hit()
    }

    /** Turns push on from the row (Off: one tap enables) and waits for On. */
    private fun enablePush() {
        awaitRow("settings_notif_off")
        tapRow()
        awaitRow("settings_notif_on")
    }
}

/** The string entries of a SharedPreferences file, or null when it cannot be parsed. */
private fun pushPrefs(xml: String): Map<String, String>? = runCatching {
    val p = Xml.newPullParser()
    p.setInput(StringReader(xml.trim()))
    val out = mutableMapOf<String, String>()
    while (p.next() != XmlPullParser.END_DOCUMENT) {
        if (p.eventType == XmlPullParser.START_TAG && p.name == "string") out[p.getAttributeValue(null, "name")] = p.nextText()
    }
    out
}.getOrNull()

/** Accessibility texts as the separate lines and merged parts a person reads. */
private fun segments(texts: List<String>) = texts.flatMap { it.split("\n", ", ") }.map(String::trim).filter(String::isNotEmpty)

/** One ApofisWake summary: "cause=<c> runs=<n> settled=<n> failed=<n> outcome=<o>"; null for anything else. */
private data class WakeLine(val cause: String, val runs: Int, val settled: Int, val failed: Int)

private fun wakeLine(s: String): WakeLine? = Regex("cause=([a-z]+) runs=(\\d+) settled=(\\d+) failed=(\\d+) outcome=[A-Za-z_]+").matchEntire(s.trim())
    ?.groupValues?.let { WakeLine(it[1], it[2].toInt(), it[3].toInt(), it[4].toInt()) }

/** The new lines after a quiet delivery: at least one push-caused check, and every line a check that took no run. */
private fun quietPushChecked(new: List<String>): Boolean {
    val parsed = new.map { wakeLine(it) ?: return false }
    return parsed.any { it.cause == "push" } && parsed.all { it.runs == 0 && it.settled == 0 && it.failed == 0 }
}

/**
 * Before the delivery no check settled anything; after it exactly one check settled anything, it settled one run, and
 * its cause is one only a pending push mark produces. Any unparsed line fails.
 */
private fun provedByPush(before: List<String>, after: List<String>): Boolean {
    val pre = before.map { wakeLine(it) ?: return false }
    val post = after.map { wakeLine(it) ?: return false }
    val settling = post.filter { it.settled > 0 }
    return pre.none { it.settled > 0 } && settling.size == 1 && settling[0].cause == "push" && settling[0].settled == 1
}
