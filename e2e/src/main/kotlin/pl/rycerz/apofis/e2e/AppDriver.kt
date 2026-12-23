package pl.rycerz.apofis.e2e

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.rules.TestWatcher
import org.junit.runner.Description

const val APP = "pl.rycerz.apofis"
const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
const val OUT_DIR = "/data/local/tmp/apofis-e2e" // written as the shell user; run.sh pulls it
private const val TAG = "ApofisE2e"
private val SESSION_ID = Regex("apofis-(tmp-)?[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") // apofis-tmp-: a temporary chat
private val RUN_ID = Regex("run_[0-9a-f]{32}")
private val TERMINAL_RUN = setOf("completed", "failed", "cancelled", "interrupted") // RunFollower.kt

fun fail(message: String): Nothing = throw AssertionError(message)

/**
 * Drives the app from this separate test process: shell commands, accessibility actions and the app's own string
 * resources. Arguments, all from run.sh: apofisUrl (its private server on the loopback, through adb reverse),
 * apofisDirectUrl (the same by the emulator's host alias, 10.0.2.2), apofisKey and apofisPushPort (its fake ntfy).
 */
class AppDriver {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val args = InstrumentationRegistry.getArguments()
    private val res = instrumentation.context.packageManager.getResourcesForApplication(APP)

    private fun arg(name: String): String = requireNotNull(args.getString(name)?.takeIf(String::isNotEmpty)) { "Instrumentation argument $name is missing" }

    val url get() = arg("apofisUrl")
    val directUrl get() = arg("apofisDirectUrl")
    private val key get() = arg("apofisKey")
    val pushPort get() = arg("apofisPushPort").toInt()

    /** A string of the app, by resource name: the tests find elements by what the user sees. */
    fun str(name: String, vararg format: Any): String =
        res.getString(res.getIdentifier(name, "string", APP).also { require(it != 0) { "No string $name in the app" } }, *format)

    fun log(message: String) = Log.i(TAG, message)

    /** Runs [command] as the shell user (split on spaces, no shell quoting); [input] goes to its stdin. */
    fun shell(command: String, input: String? = null): String {
        val (out, stdin) = instrumentation.uiAutomation.executeShellCommandRw(command)
        ParcelFileDescriptor.AutoCloseOutputStream(stdin).use { if (input != null) it.write(input.toByteArray()) }
        return ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes().decodeToString() }
    }

    /** Runs [script] in the device's sh as the shell user, so it can use quoting, `$?` and redirections. */
    fun sh(script: String): String = shell("sh", script + "\n")

    // ---- app lifecycle

    /** Clears the app's data (checked), grants local network access and (API 33+) notifications, launches. */
    fun freshStart(grantLocalNetwork: Boolean = true, beforeLaunch: () -> Unit = {}) {
        val cleared = shell("pm clear $APP").trim()
        if (cleared != "Success") fail("pm clear did not confirm: $cleared")
        if (grantLocalNetwork) grantLocalNetwork()
        // Granted up front, so the first send shows no permission dialog over the screen the tests drive.
        if (Build.VERSION.SDK_INT >= 33) {
            val out = shell("pm grant $APP $POST_NOTIFICATIONS")
            if (out.isNotBlank()) fail("pm grant $POST_NOTIFICATIONS failed: $out")
        }
        beforeLaunch()
        launch()
    }

    /** The device clock in seconds, for `logcat -T`. */
    fun deviceTime(): String = sh("date +%s").trim().also { if (!Regex("\\d+").matches(it)) fail("Bad device time: $it") } + ".000"

    /**
     * Every line the app's wake tag (debug builds, ApofisWake) logged since [since], in order, malformed ones included
     * (the callers' parsers refuse them); fails when logcat itself failed.
     */
    fun wakeLines(since: String): List<String> {
        val out = sh("logcat -d -v raw -T $since -s ApofisWake:I; echo rc=$?").trimEnd().lines()
        if (out.lastOrNull() != "rc=0") fail("Not proved: the wake log could not be read")
        return out.dropLast(1).filter { it.isNotBlank() && !it.startsWith("--------- beginning of") }
    }

    /** Crash lines of the app since [since]; fails when the crash log could not be read (never taken as "no crash"). */
    fun crashes(since: String): List<String> {
        val out = sh("logcat -d -b crash -v raw -T $since; echo rc=$?").trimEnd().lines()
        if (out.lastOrNull() != "rc=0") fail("The crash log could not be read")
        return out.dropLast(1).filter { APP in it }
    }

    /** The app's active notifications as `cmd notification list` keys; fails when the list cannot be read. */
    fun notifications(): List<String> {
        val out = sh("cmd notification list; echo rc=$?").trim().lines()
        if (out.lastOrNull() != "rc=0") fail("cmd notification list failed: $out")
        return out.dropLast(1).filter { "|$APP|" in it }
    }

    /**
     * The rows of [sql] on the app's database, one line each (read through run-as); null when sqlite stopped on an
     * error or the output ended early (-bail, then an end mark the output must end with).
     */
    fun query(sql: String): List<String>? {
        val out = shell("run-as $APP sqlite3 -bail databases/apofis.db", "$sql\nSELECT '@@end';\n").lines().filter(String::isNotBlank)
        return if (out.lastOrNull() == "@@end") out.dropLast(1) else null
    }

    /** The number of the app's pending sends (every chat). */
    fun pendingCount(): Int = query("SELECT count(*) FROM PendingSendEntity;")?.singleOrNull()?.toIntOrNull() ?: fail("Could not count the pending sends")

    /** The app's active notification keys whose tag is [tag] (the app tags a chat's notification with its session key). */
    fun notificationsTagged(tag: String): List<String> = notifications().filter { it.split('|').getOrNull(3) == tag }

    fun pushPrefsRead(): String = shell("run-as $APP cat shared_prefs/push.xml")

    fun grantLocalNetwork() {
        val out = shell("pm grant $APP $LOCAL_NETWORK")
        if (out.isNotBlank()) fail("pm grant $LOCAL_NETWORK failed: $out")
        log("granted $LOCAL_NETWORK")
    }

    fun launch() {
        shell("am start -W -n $APP/.MainActivity")
        waitFor("the app in the foreground", 20_000) { device.currentPackageName == APP }
    }

    fun forceStop() = shell("am force-stop $APP")

    /** The app's process ids from `pidof`, with its exit code: 0 found, 1 none found; anything else is a failed query. */
    fun pidof(): Pair<Int, String> {
        val out = sh("pidof $APP; echo \"rc=$?\"").trim().lines()
        val rc = out.lastOrNull()?.removePrefix("rc=")?.toIntOrNull() ?: fail("pidof gave no exit code: $out")
        return rc to out.dropLast(1).joinToString(" ").trim()
    }

    /** True only when the shell positively saw that /proc/[pid] does not exist. */
    fun processGone(pid: String): Boolean = when (val r = sh("if [ -d /proc/$pid ]; then echo alive; else echo gone; fi").trim()) {
        "gone" -> true
        "alive" -> false
        else -> fail("Could not check /proc/$pid: $r")
    }

    /**
     * No live transport: the app stopped and its data cleared before airplane mode goes off (an earlier test may have
     * left it on), a fresh start connected through the emulator's host alias, then airplane mode, proved on by the
     * setting and the status line. Returns the new chat's key. Nothing the app does after this reaches the server.
     */
    fun connectThenOffline(): String {
        forceStop()
        freshStart() // the checked clear, still offline when an earlier test left airplane mode on
        airplane(false)
        waitFor("airplane mode off", 10_000) { !airplaneOn() }
        val key = connect(directUrl)
        airplane(true)
        waitFor("airplane mode on and the status line showing Offline", 30_000) { airplaneOn() && offline() }
        return key
    }

    /** Ends that state: the app's data is cleared (it also stops the process) before airplane mode goes off. */
    fun clearThenOnline() {
        val cleared = shell("pm clear $APP").trim()
        if (cleared != "Success") {
            forceStop()
            fail("pm clear did not confirm: $cleared; airplane mode stays on")
        }
        airplane(false)
    }

    fun airplane(on: Boolean) {
        shell("cmd connectivity airplane-mode ${if (on) "enable" else "disable"}")
        log("airplane mode ${if (on) "on" else "off"} requested")
    }

    /** The device's airplane mode setting: "1" on, "0" off; anything else fails. */
    fun airplaneOn(): Boolean = when (val v = shell("settings get global airplane_mode_on").trim()) {
        "1" -> true
        "0" -> false
        else -> fail("Unexpected airplane_mode_on: $v")
    }

    /** The status line (found by its tag) says Offline. */
    fun offline(): Boolean = snapshot().let { t -> t.tagged("status.line").any { str("chat_status_offline") in t.texts(it) } }

    /** The composer is back to Send: no run is going on. */
    fun idle(): Boolean {
        val t = snapshot()
        return t.tagged("composer.send").any { str("chat_send") in t.descs(it) } && t.tagged("composer.stop").isEmpty()
    }

    // ---- reading the screen

    fun nodes(match: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> = roots().flatMap { nodesIn(it, match) }

    /** The nodes under [root] (itself included) that [match]. */
    fun nodesIn(root: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            if (match(node)) found += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return found
    }

    /** The root of each of the app's own windows (a bottom sheet or dialog is a window of its own). */
    fun appRoots(): List<AccessibilityNodeInfo> = roots().filter { it.packageName == APP }

    /** Every window's root, else the active window's. */
    private fun roots(): List<AccessibilityNodeInfo> {
        val ua = instrumentation.uiAutomation
        ua.clearCache() // nodes from another process can be stale otherwise
        return ua.windows.mapNotNull { it.root }.ifEmpty { listOfNotNull(ua.rootInActiveWindow) }
    }

    /** The app's own windows as plain data, for [UiTree]'s decisions. */
    fun snapshot(): UiTree {
        val out = mutableListOf<UiNode>()
        fun walk(n: AccessibilityNodeInfo?, parent: Int) {
            n ?: return
            val r = Rect().also(n::getBoundsInScreen)
            val id = out.size
            out += UiNode(
                id, parent, n.text?.toString(), n.contentDescription?.toString(), n.stateDescription?.toString(), n.className?.toString(),
                r.left, r.top, r.right, r.bottom, n.isClickable, n.isEnabled, n.isHeading, n.liveRegion, n.isEditable, n.viewIdResourceName,
            )
            for (i in 0 until n.childCount) walk(n.getChild(i), id)
        }
        appRoots().forEach { walk(it, -1) }
        return UiTree(out)
    }

    /** The snapshot as lines for logcat when an assertion fails. */
    fun dump(): String = snapshot().nodes.filterNot { it.editable }.joinToString("\n") {
        "${it.id}<${it.parent} ${it.resId ?: ""} ${it.cls?.substringAfterLast('.')} [${it.left},${it.top},${it.right},${it.bottom}]" +
            "${if (it.clickable) " click" else ""}${if (it.heading) " heading" else ""}${if (it.liveRegion != 0) " live" else ""}" +
            " text=${it.text} desc=${it.desc} state=${it.state}"
    }

    private fun AccessibilityNodeInfo.label() = (text ?: contentDescription)?.toString()

    fun has(text: String) = nodes { it.label() == text }.isNotEmpty()
    fun hasDesc(desc: String) = nodes { it.contentDescription?.toString() == desc }.isNotEmpty()

    /** Visible texts outside text fields, for failure messages. */
    fun screen(): String = nodes { it.className != "android.widget.EditText" && !it.label().isNullOrEmpty() }.joinToString(" | ") { it.label()!! }

    /**
     * Polls [condition] every half second, calling [meanwhile] each round; fails naming [what] after [timeoutMs].
     * An AssertionError (a failed observation) ends the wait at once; other exceptions (stale nodes) count as "not yet".
     */
    fun waitFor(what: String, timeoutMs: Long, meanwhile: () -> Unit = {}, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            meanwhile()
            val ok = try {
                condition()
            } catch (e: Exception) {
                false
            }
            if (ok) return
            SystemClock.sleep(500)
        }
        log("screen when \"$what\" timed out:\n${dump()}")
        fail("Not seen within ${timeoutMs / 1000} s: $what. Screen: ${screen()}")
    }

    // ---- acting

    fun setField(field: AccessibilityNodeInfo, text: String) {
        // Not UiObject2.setText: it logs the text it sets, and the key must not reach the logcat a run keeps.
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) fail("Could not fill a text field")
    }

    /** The node itself or its nearest clickable ancestor (Compose may keep an icon's label on the icon). */
    fun clickableOf(n: AccessibilityNodeInfo): AccessibilityNodeInfo? = if (n.isClickable) n else n.parent?.let(::clickableOf)

    /** The node [find] returns within 10 s: that same node, never a second look at a screen that may just be changing. */
    private fun awaitNode(what: String, find: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        waitFor(what, 10_000) { find().also { node = it } != null }
        return node!!
    }

    /** Taps the first enabled element showing [label] as its text or content description (or a child's), within 10 s. */
    fun click(label: String) {
        val target = awaitNode("an enabled button \"$label\"") { nodes { it.label() == label }.firstNotNullOfOrNull { n -> clickableOf(n)?.takeIf { it.isEnabled } } }
        val bounds = Rect().also(target::getBoundsInScreen)
        log("click \"$label\": ${target.className} $bounds")
        // A real tap at the element's centre (UI Automator injects it); the element was found by its label above.
        if (!device.click(bounds.centerX(), bounds.centerY())) fail("Tapping \"$label\" failed")
    }

    /**
     * Taps the command palette's row of [word] (a row tap runs the command; the draft is not sent), found only in the
     * app's own windows, through the row's own click action: its label is "/word" or "word", or starts with either
     * followed by a non-letter (the row's text merged with its description).
     */
    fun paletteRow(word: String) {
        val row = Regex("/?${Regex.escape(word)}(\\P{L}.*)?", RegexOption.DOT_MATCHES_ALL)
        val target = awaitNode("the palette row \"/$word\"") {
            appRoots().flatMap { r -> nodesIn(r) { n -> n.label()?.let(row::matches) == true } }.firstNotNullOfOrNull { n -> clickableOf(n)?.takeIf { it.isEnabled } }
        }
        clickNode("the palette row \"/$word\"", target)
    }

    /** Activates [node]'s own click action: it goes to that node, wherever a list has moved it meanwhile. */
    fun clickNode(step: String, node: AccessibilityNodeInfo) {
        log("click: $step")
        if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) fail("Clicking failed: $step")
    }

    /**
     * Clicks the enabled element tagged [tag] whose own or child content description is [desc], through its own
     * accessibility action, so the click goes to that element and not to whatever is at its position.
     */
    fun clickTag(tag: String, desc: String) {
        val target = awaitNode("an enabled \"$desc\" ($tag)") {
            nodes { n -> n.viewIdResourceName == tag && n.isEnabled && nodesIn(n) { it.contentDescription?.toString() == desc }.isNotEmpty() }.singleOrNull()
        }
        clickNode("\"$desc\" ($tag)", target)
    }

    /**
     * Brings the node [find] returns into view: a visible hit needs no scroll; otherwise [list] (kept by the caller and
     * refreshed before each scroll; null: a list that fits, searched as it is) is scrolled forward to its end, then
     * backward to its start, looking after each scroll ([scrollStep] decides an end). Null when both ends were reached
     * without it; fails "inconclusive: [tooLong]" when [bound] scrolls in one direction did not reach its end.
     */
    fun seek(list: AccessibilityNodeInfo?, bound: Int, tooLong: String, gone: String, shown: () -> Any, find: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        fun hit() = find()?.takeIf { it.isVisibleToUser }
        hit()?.let { return it }
        if (list == null) return null
        for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            var ended = false
            for (i in 0 until bound) {
                if (!scrollStep(list, action, gone, shown)) {
                    ended = true
                    break
                }
                hit()?.let { return it }
            }
            if (!ended) fail("inconclusive: $tooLong")
        }
        return hit()
    }

    /**
     * One scroll of [list]: true once what [shown] returns changed (waited for, up to 2 s, since the tree follows a
     * scroll later); false at that direction's end (the scroll refused, or nothing changed within the wait). Fails
     * "inconclusive: [gone]" when the kept list node cannot be refreshed.
     */
    fun scrollStep(list: AccessibilityNodeInfo, action: Int, gone: String, shown: () -> Any): Boolean {
        if (!list.refresh()) fail("inconclusive: $gone")
        val before = shown()
        if (!list.performAction(action)) return false
        device.waitForIdle()
        val end = SystemClock.uptimeMillis() + 2_000
        while (true) {
            if (shown() != before) return true
            if (SystemClock.uptimeMillis() >= end) return false
            SystemClock.sleep(200)
        }
    }

    // ---- the chat

    /** Fills the Connect screen and waits for the new chat; returns its id. */
    fun connect(serverUrl: String): String {
        fillConnect(serverUrl)
        click(str("connect_button"))
        return awaitChat(serverUrl)
    }

    fun fillConnect(serverUrl: String) {
        waitFor("the Connect screen", 20_000) { has(str("connect_title")) }
        val fields = nodes { it.className == "android.widget.EditText" } // screen order: server URL, then API key
        if (fields.size != 2) fail("Expected the URL and key fields, found ${fields.size}")
        setField(fields[0], serverUrl)
        setField(fields[1], key)
        device.waitForIdle()
    }

    /**
     * Waits for the chat and asserts it is a new, empty one: the chat screen's tag names its key, and that key's row is
     * the only local-only one in the app's database, with no other id. Returns the key.
     */
    fun awaitChat(serverUrl: String): String {
        waitFor("the chat after connecting to $serverUrl", 30_000) { hasDesc(str("drawer_open")) && !has(str("connect_title")) }
        // A fresh install has no synced chats, so the app must open a new local one; never write into another chat.
        // By the chat screen's own tags: the closed drawer (its New chat button, its search field) is in the tree too.
        waitFor("a new, empty chat", 10_000) {
            snapshot().let { t -> t.tagged("chat.title").any { str("chat_new_title") in t.texts(it) } } && composerField() != null
        }
        log("connected to $serverUrl")
        val key = openChatKey()
        var row: ChatRow? = null
        waitFor("the new chat in the app's database", 10_000) { chatRow(key).also { row = it } != null }
        // Other rows may exist: the app lists the server's app chats on every return to the foreground, which includes
        // earlier scenarios' chats. None of them may be local only.
        val local = query("SELECT count(*) FROM SessionEntity WHERE existsOnServer = 0;")?.singleOrNull()
        val r = row!!
        if (local != "1" || r.currentId != key || r.lineage.isNotEmpty() || r.onServer) fail("Expected one new local chat in the app's database ($local local rows)")
        return key
    }

    /**
     * The draft's image tiles in the composer (under its tag `chat.bottom`, so never a bubble's): each label, and whether
     * the tile is decoded and actionable (the loading placeholder carries the same label but is not clickable).
     */
    fun composerImages(): List<Pair<String, Boolean>> {
        val labels = (1..10).flatMap { n -> (1..n).map { str("chat_image", it, n) } }.toSet() + str("chat_image_processing") + str("chat_image_unavailable")
        val bottom = nodes { it.viewIdResourceName == "chat.bottom" }.singleOrNull() ?: fail("No composer area (chat.bottom)")
        return nodesIn(bottom) { it.contentDescription?.toString() in labels }.map { it.contentDescription.toString() to it.isClickable }
    }

    /** Every tile of the draft strip, whatever its state: each has its own Remove control (`chat_image_remove`). */
    fun draftTiles(): Int {
        val bottom = nodes { it.viewIdResourceName == "chat.bottom" }.singleOrNull() ?: fail("No composer area (chat.bottom)")
        return nodesIn(bottom) { it.contentDescription?.toString() == str("chat_image_remove") }.size
    }

    /** The keys of every chat in the app's database. */
    fun localKeys(): Set<String> = query("SELECT key FROM SessionEntity;")?.toSet() ?: fail("Could not read the app's chats")

    /** The chat's message field, by its tag (not "the only text field": the closed drawer's search field is one too). */
    fun composerField(): AccessibilityNodeInfo? = nodes { it.viewIdResourceName == "composer.field" && it.isEditable }.singleOrNull()

    /** The key of the chat open on screen, from the chat screen's tag; fails unless exactly one, an app session id. */
    fun openChatKey(): String {
        var key: String? = null
        waitFor("the open chat's key on the chat screen", 10_000) { snapshot().chatKey().also { key = it } != null }
        return key?.takeIf(SESSION_ID::matches) ?: fail("The open chat's key is not an app session id")
    }

    /** One row of the app's sessions table: its current server id, earlier ids, and whether the server has it. */
    data class ChatRow(val currentId: String, val lineage: List<String>, val onServer: Boolean)

    /** The app's database row of chat [key]; null when there is none. Fails when the database cannot be read. */
    fun chatRow(key: String): ChatRow? {
        val rows = query("SELECT currentId, lineageIds, existsOnServer FROM SessionEntity WHERE key = '$key';") ?: fail("Could not read the app's chat")
        val cols = rows.singleOrNull()?.split('|') ?: return null
        return ChatRow(cols[0], cols[1].split(',').filter(String::isNotEmpty), cols[2] == "1")
    }

    /** Whether the app has created chat [key] (the chat this test opened) on the server. */
    fun chatOnServer(key: String): Boolean = (chatRow(key) ?: fail("The chat $key is gone from the app's database")).onServer

    /** Sends [text] in the open chat, which must be [chat]; when [online], waits until the app has created it on the server. */
    fun send(chat: String, text: String, button: String = str("chat_send"), online: Boolean = true) {
        if (openChatKey() != chat) fail("The open chat is not the one this test opened")
        val composer = composerField() ?: fail("No composer. Screen: ${screen()}")
        setField(composer, text)
        device.waitForIdle()
        clickTag("composer.send", button)
        log("sent: $text")
        if (online) waitFor("the chat on the server", 15_000) { chatOnServer(chat) }
    }

    /** The tests never approve anything: an approval block on screen fails the test at once, without touching it. */
    fun failOnApproval() {
        if (snapshot().approvalShown(str("chat_approval_title"))) fail("The server asked for approval for the test's command")
    }

    /** The id of the one run the app is following for chat [key]. */
    fun activeRun(key: String): String =
        query("SELECT runId FROM ActiveRunEntity WHERE sessionKey = '$key';")?.singleOrNull()?.takeIf(RUN_ID::matches) ?: fail("Expected one active run for the chat")

    /**
     * Waits until the run of chat [key]'s one send has ended on the server, and returns its record. The phone's own
     * records name the run: the one it follows, its send's run id, or the finish it has already settled.
     */
    fun awaitRun(key: String, timeoutMs: Long = 300_000): JSONObject {
        val ids = listOf("ActiveRunEntity", "PendingSendEntity", "NoticeOutboxEntity", "NoticeStateEntity")
            .joinToString(" UNION ") { "SELECT runId FROM $it WHERE sessionKey = '$key' AND runId IS NOT NULL" }
        var record: JSONObject? = null
        waitFor("the chat's run ended on the server", timeoutMs, meanwhile = ::failOnApproval) {
            val id = query("$ids;")?.singleOrNull() ?: return@waitFor false
            record = runRecord(id).takeIf { it.optString("status") in TERMINAL_RUN }
            record != null
        }
        return record!!
    }

    /** Waits, bounded, until the phone itself has settled chat [key]: no run it follows and no pending send for it. */
    fun awaitLocalSettlement(key: String, timeoutMs: Long = 60_000) {
        waitFor("the phone's own settlement of the chat", timeoutMs) {
            query("SELECT (SELECT count(*) FROM ActiveRunEntity WHERE sessionKey = '$key') + (SELECT count(*) FROM PendingSendEntity WHERE sessionKey = '$key');")?.singleOrNull() == "0"
        }
    }

    /**
     * The digest of the one JPEG in the app's image store: its name, the SHA-256 of its bytes, checked by hashing it.
     * Fails unless exactly one is stored.
     */
    fun stagedImage(): String {
        val names = shell("run-as $APP ls files/images").lines().map(String::trim).filter { Regex("[0-9a-f]{64}\\.jpg").matches(it) }
        val name = names.singleOrNull() ?: fail("Expected one stored image, found ${names.size}")
        val digest = name.removeSuffix(".jpg")
        if (shell("run-as $APP sha256sum files/images/$name").trim().substringBefore(' ') != digest) fail("The stored image does not hash to its name")
        return digest
    }

    fun screenshot(name: String) {
        sh("mkdir -p $OUT_DIR && screencap -p $OUT_DIR/$name.png")
        log("screenshot $name.png")
    }

    // ---- the server's record

    fun runRecord(runId: String): JSONObject = getJson("v1/runs/$runId")

    /** The server's model options: default model and provider, the providers and their models. */
    fun modelOptions(): JSONObject = getJson("api/model/options")

    /** The server's session [id]; null when it has none. */
    fun serverSession(id: String): JSONObject? = http("api/sessions/$id").let { (code, body) -> if (code == 200) JSONObject(body).getJSONObject("session") else null }

    /** Whether the server answers that session [id] does not exist. */
    fun sessionGone(id: String): Boolean = http("api/sessions/$id").let { (code, body) -> code == 404 && "session_not_found" in body }

    /** The rows of session [id] on the server, oldest first. */
    fun serverMessages(id: String): List<JSONObject> {
        val rows = getJson("api/sessions/$id/messages?order=oldest&include_compacted=true").getJSONArray("data")
        return (0 until rows.length()).map(rows::getJSONObject)
    }

    private fun getJson(path: String): JSONObject {
        val (code, body) = http(path)
        if (code != 200) fail("GET $path answered $code")
        return JSONObject(body)
    }

    private fun http(path: String): Pair<Int, String> {
        val c = URL(url.trimEnd('/') + "/" + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.setRequestProperty("Authorization", "Bearer $key")
        return try {
            val code = c.responseCode
            code to ((if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } ?: "")
        } finally {
            c.disconnect()
        }
    }
}

/** The server ids the app deletes for chat [key] (ChatRepository.deleteTargets): current, lineage newest first, the key last. */
fun deleteTargets(key: String, currentId: String, lineage: List<String>): List<String> =
    (listOf(currentId) + lineage.asReversed()).filter { it != key }.distinct() + key

/** Saves a screenshot when a test fails. */
class Evidence(private val app: AppDriver) : TestWatcher() {
    override fun failed(e: Throwable?, description: Description) {
        runCatching { app.screenshot("failed-${description.methodName}") }
    }
}
