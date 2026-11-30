package xyz.rycerz.apofis.e2e

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.rules.TestWatcher
import org.junit.runner.Description

const val APP = "xyz.rycerz.apofis"
const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
const val OUT_DIR = "/data/local/tmp/apofis-e2e" // written as the shell user; run-e2e.sh pulls it
const val SESSIONS = "$OUT_DIR/sessions.txt" // the session journal, created empty by run-e2e.sh before the tests run
private const val TAG = "ApofisE2e"
private val SESSION_ID = Regex("apofis-(tmp-)?[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") // apofis-tmp-: a temporary chat
private val RUN_ID = Regex("run_[0-9a-f]{32}")
private val SCENARIO = Regex("[A-Za-z]{1,40}")
private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
/** The status strings an attachment tile can show below its name (every state but a drawn picture). */
private val TILE_STATES = listOf(
    "attachment_off", "attachment_loading", "attachment_unavailable", "attachment_failed", "attachment_too_large", "attachment_preview_too_large",
    "attachment_not_picture",
)
/** A stored reply's key: `r` and ASCII digits (a live reply's key is `live`). */
private val STORED_REPLY = Regex("r[0-9]+")
/**
 * The scroll actions that page a list down and up as a person sees it. Every list of the app follows the screen, its
 * reversed transcript included: the scroll range of a reversed lazy list reverses its scrolling for these actions.
 */
private val PAGE_DOWN = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
private val PAGE_UP = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
/** How one scroll of a list ended: the list moved, took the scroll without moving, refused it, or was not asked. */
private enum class Scroll { MOVED, UNCHANGED, REFUSED, NONE }
/** A direction of a look through a list is given up also after this many accepted scrolls in a row that changed nothing in the list. */
private const val NO_PROGRESS = 3
/** The clock passed its deadline inside a walk that was to stop there: the look is no observation, and awaitBy reads it as not yet. */
private class OutOfTime : RuntimeException()
/**
 * Throws [OutOfTime] past the absolute [until]. A look with a deadline asks before it fetches a root or a child, and
 * before it visits what it got, so it fetches nothing more once the time is up. A platform call already issued cannot
 * be recalled: it may return after [until], and what it gave is no observation.
 */
private fun inTime(until: Long) {
    if (SystemClock.uptimeMillis() > until) throw OutOfTime()
}
/** How long one pass of the picture search stays on a viewport that shows a row still loading. */
private const val DWELL_MS = 2_000L
/** Once the picture search has seen a drawn picture of another name, it keeps this much of its budget to take such a picture. */
private const val RETURN_MS = 10_000L
/** The rows the server puts into one page of a session's messages at most (`docs/hermes-api-notes.md`), when its answer does not say. */
private const val SERVER_PAGE = 500
/** A drawn picture on screen, as the picture search sees it: the clickable box and its label. */
private class Tile(val box: AccessibilityNodeInfo, val label: String)
/** One look at the viewport by the picture search: the reply's attachment rows visible on it, those seen loading on it, and the pictures drawn on them. */
private class Look(val rows: List<String>, val loading: List<String>, val tiles: List<Tile>)
/** A reply's attachment row by its number (`attachment:<key>/a<i>`); rows that do not follow the tag's form sort last. */
private fun attachmentIndex(tag: String): Int = tag.substringAfterLast("/a").toIntOrNull() ?: Int.MAX_VALUE

fun fail(message: String): Nothing = throw AssertionError(message)

/**
 * Drives the app from this separate test process: shell commands, accessibility actions and the app's own string
 * resources. Arguments: apofisUrl (loopback, through adb reverse), apofisDirectUrl (the emulator's host alias,
 * 10.0.2.2), apofisNonce (this run's id, put into every prompt's first line, so into the chat's server title) and
 * apofisKey.
 */
class AppDriver {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val args = InstrumentationRegistry.getArguments()
    private val res = instrumentation.context.packageManager.getResourcesForApplication(APP)

    fun arg(name: String): String = requireNotNull(args.getString(name)?.takeIf(String::isNotEmpty)) { "Instrumentation argument $name is missing" }

    val url get() = arg("apofisUrl")
    val directUrl get() = arg("apofisDirectUrl")
    val nonce get() = arg("apofisNonce").also { require(Regex("[0-9a-f]{8}").matches(it)) { "Bad apofisNonce" } }
    private val key get() = arg("apofisKey")

    /** The push install the harness minted for each push scenario; empty when the run has no push provisioning. */
    val pushInstalls: Map<String, String> by lazy {
        val raw = args.getString("apofisPushInstalls") ?: return@lazy emptyMap()
        raw.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
            .also { m -> require(m.all { (k, v) -> SCENARIO.matches(k) && UUID.matches(v) }) { "Bad apofisPushInstalls" } }
    }
    val pushPort get() = arg("apofisPushPort").toInt().also { require(it in 1024..65535) { "Bad apofisPushPort" } }
    val pushTopic get() = arg("apofisPushTopic").also { require(Regex("up[A-Za-z0-9]{12}").matches(it)) { "Bad apofisPushTopic" } }

    /** The scenario now running, written into each journal line. */
    var scenario = "none"

    /**
     * Fixed diagnostics: while true, [dump] and [screen] (every failure text and log that shows the screen) give a fixed
     * placeholder instead of the tree or its labels, so a failure names its step only. For the methods whose screens list
     * model and provider names; set at their first statement, for their whole length.
     */
    var quiet = false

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

    /**
     * Clears the app's data (checked), grants local network access and (API 33+) notifications, launches. With push
     * provisioning, the push record intents in the app's data are journaled before the clear (an interrupted scenario's
     * too), and a push scenario's identity is written into the cleared data and read back before the launch.
     */
    fun freshStart(grantLocalNetwork: Boolean = true) {
        if (pushInstalls.isNotEmpty()) exportPushIntents(pushInstalls.keys) // whose they are is unknown if unreadable: all
        val cleared = shell("pm clear $APP").trim()
        if (cleared != "Success") fail("pm clear did not confirm: $cleared")
        if (grantLocalNetwork) grantLocalNetwork()
        // Granted up front, so the first send shows no permission dialog over the screen the tests drive.
        if (Build.VERSION.SDK_INT >= 33) {
            val out = shell("pm grant $APP $POST_NOTIFICATIONS")
            if (out.isNotBlank()) fail("pm grant $POST_NOTIFICATIONS failed: $out")
        }
        pushInstalls[scenario]?.let(::injectPushIdentity)
        launch()
    }

    /**
     * Writes this scenario's push identity (its install id, the run nonce, the fake ntfy's loopback origin) into the
     * cleared app's push prefs and reads them back: anything but exactly those values fails the scenario before push
     * can be turned on. With them the debug app titles every record "<id> op-<marker> e2e-<nonce>" and keeps an intent.
     */
    private fun injectPushIdentity(install: String) {
        val origin = "http://127.0.0.1:$pushPort"
        val xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n" +
            "    <string name=\"install_id\">$install</string>\n    <string name=\"e2e_nonce\">$nonce</string>\n" +
            "    <string name=\"e2e_origin\">$origin</string>\n</map>"
        shell("run-as $APP mkdir -p shared_prefs")
        shell("run-as $APP tee shared_prefs/push.xml", "$xml\n") // stdin passes through run-as, as for sqlite3
        val read = shell("run-as $APP cat shared_prefs/push.xml")
        if (!injectionConfirmed(read, install, nonce, origin)) {
            log("push identity: ${identityDiagnostic(read)}") // a fixed category: never the bytes read
            fail("The push identity was not read back as written; push stays off")
        }
        log("push identity written and read back")
    }

    /**
     * Journals "pushintent <id> <title>" for every create intent in the app's push prefs, or "pushintent-missing
     * <scenario>" for each of [ifUnreadable] when they cannot be read: the build host then deletes nothing of those.
     */
    fun exportPushIntents(ifUnreadable: Collection<String>) {
        val read = sh("run-as $APP sh -c 'if [ -e shared_prefs/push.xml ]; then cat shared_prefs/push.xml && echo && echo @@READ; else echo @@NONE; fi'")
        log("push intents: ${exportDiagnostic(read)}") // a fixed category: never the bytes read
        pushIntentLines(read, ifUnreadable).forEach(::journal)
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
     * The rows of [sql] on the app's database, one line each (read through run-as, never the key); null when sqlite
     * stopped on an error or the output ended early (-bail, then an end mark the output must end with).
     */
    fun query(sql: String): List<String>? {
        val out = shell("run-as $APP sqlite3 -bail databases/apofis.db", "$sql\nSELECT '@@end';\n").lines().filter(String::isNotBlank)
        return if (out.lastOrNull() == "@@end") out.dropLast(1) else null
    }

    /** The number of the app's pending sends (every chat). */
    fun pendingCount(): Int = query("SELECT count(*) FROM PendingSendEntity;")?.singleOrNull()?.toIntOrNull() ?: fail("Could not count the pending sends")

    /** The app's active notification keys whose tag is [tag] (the app tags a chat's notification with its session key). */
    fun notificationsTagged(tag: String): List<String> = notifications().filter { it.split('|').getOrNull(3) == tag }

    /** The push prefs file as read through run-as, for comparisons only: never logged (it holds the endpoint and token). */
    fun pushPrefsRead(): String = shell("run-as $APP cat shared_prefs/push.xml")

    /** The server's status of run [runId], after checking it belongs to session [session]. */
    fun runStatus(runId: String, session: String): String = runRecord(runId, session).optString("status")

    /** The server's record of run [runId], after checking it belongs to session [session]. Never logged. */
    fun runRecord(runId: String, session: String): JSONObject {
        if (!RUN_ID.matches(runId) || !SESSION_ID.matches(session)) fail("Not a run or session id")
        val (code, body) = http("GET", "v1/runs/$runId")
        val r = if (code == 200) runCatching { JSONObject(body) }.getOrNull() else null
        if (r?.optString("run_id") != runId || r.optString("session_id") != session) fail("GET run $runId answered $code without its session")
        return r
    }

    /** The server's model options (default model and provider, the providers and their models). Never logged. */
    fun modelOptions(): JSONObject {
        val (code, body) = http("GET", "api/model/options")
        return (if (code == 200) runCatching { JSONObject(body) }.getOrNull() else null) ?: fail("GET model options answered $code")
    }

    /** GET api/sessions/[id] within [timeoutMs] per phase: its HTTP code and the answer's error.code (null when none). Logs no body. */
    fun sessionCode(id: String, timeoutMs: Int = 20_000): Pair<Int, String?> {
        if (!SESSION_ID.matches(id)) fail("Not an app session id")
        val (code, body) = http("GET", "api/sessions/$id", timeoutMs)
        return code to runCatching { JSONObject(body).getJSONObject("error").getString("code") }.getOrNull()
    }

    /** The server title of session [id], after proving it is this run's (as [serverMessages] does). */
    fun serverTitle(id: String): String {
        if (!SESSION_ID.matches(id)) fail("Not an app session id")
        val (code, body) = http("GET", "api/sessions/$id")
        val s = if (code == 200) runCatching { JSONObject(body).getJSONObject("session") }.getOrNull() else null
        if (s?.optString("id") != id || !s.optString("title").contains(nonce)) fail("GET $id returned $code without this run's identity")
        return s.optString("title")
    }

    /** Push record [id] of this scenario's install on the server, read with the tests' key: its HTTP code and session. */
    fun pushRecord(id: String): Pair<Int, JSONObject?> {
        val install = pushInstalls[scenario] ?: fail("No push install for $scenario")
        if (!Regex("apofis-push-$install-[1-9][0-9]{0,5}").matches(id)) fail("Not a record of this scenario's install")
        val (code, body) = http("GET", "api/sessions/$id")
        return code to (if (code == 200) runCatching { JSONObject(body).getJSONObject("session") }.getOrNull() else null)
    }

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
     * The state --m4 runs in, with no live transport: the app stopped and its data cleared (checked) before airplane mode
     * goes off (an earlier test may have left it on), a fresh start connected through the emulator's host alias, then airplane mode, proved on by the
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

    /** Ends that state: the app's data is cleared (checked; it also stops the process) before airplane mode goes off. */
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

    fun nodes(match: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            if (match(node)) found += node
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        roots().forEach(::walk)
        return found
    }

    /** The root of each of the app's own windows (a bottom sheet or dialog is a window of its own). */
    fun appRoots(): List<AccessibilityNodeInfo> = roots().filter { it.packageName == APP }

    /** Every window's root, else the active window's; each is fetched only by the absolute [until] ([inTime]). */
    private fun roots(until: Long = Long.MAX_VALUE): List<AccessibilityNodeInfo> {
        val ua = instrumentation.uiAutomation
        ua.clearCache() // nodes from another process can be stale otherwise
        inTime(until)
        return ua.windows.mapNotNull {
            inTime(until)
            it.root
        }.ifEmpty {
            inTime(until)
            listOfNotNull(ua.rootInActiveWindow)
        }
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
        roots().filter { it.packageName == APP }.forEach { walk(it, -1) }
        return UiTree(out)
    }

    /** The snapshot as lines for logcat when an assertion fails (text fields are left out: one may hold the key). */
    fun dump(): String = if (quiet) QUIET else snapshot().nodes.filterNot { it.editable }.joinToString("\n") {
        "${it.id}<${it.parent} ${it.resId ?: ""} ${it.cls?.substringAfterLast('.')} [${it.left},${it.top},${it.right},${it.bottom}]" +
            "${if (it.clickable) " click" else ""}${if (it.heading) " heading" else ""}${if (it.liveRegion != 0) " live" else ""}" +
            " text=${it.text} desc=${it.desc} state=${it.state}"
    }

    private fun AccessibilityNodeInfo.label() = (text ?: contentDescription)?.toString()

    fun has(text: String) = nodes { it.label() == text }.isNotEmpty()
    fun hasDesc(desc: String) = nodes { it.contentDescription?.toString() == desc }.isNotEmpty()

    /** Visible texts outside text fields (a field may hold the key), for failure messages. */
    fun screen(): String = if (quiet) QUIET else nodes { it.className != "android.widget.EditText" && !it.label().isNullOrEmpty() }.joinToString(" | ") { it.label()!! }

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
        if (quiet) fail("Not seen within ${timeoutMs / 1000} s: $what") // the step only
        log("screen when \"$what\" timed out:\n${dump()}")
        fail("Not seen within ${timeoutMs / 1000} s: $what. Screen: ${screen()}")
    }

    // ---- acting

    fun setField(field: AccessibilityNodeInfo, text: String) {
        // Not UiObject2.setText: it logs the text it sets, and the key must never reach logcat.
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) fail("Could not fill a text field")
    }

    /** Clicks the clickable element showing [label] as its text or content description (or a child's text). */
    fun click(label: String) = tap(label) { it == label }

    /**
     * Taps the command palette's row of [word] (a row tap runs the command; the draft is not sent), found only in the
     * app's own windows, through the row's own click action: its label is "/word" or "word", or starts with either
     * followed by a non-letter (the row's text merged with its description).
     */
    fun paletteRow(word: String) {
        val row = Regex("/?${Regex.escape(word)}(\\P{L}.*)?", RegexOption.DOT_MATCHES_ALL)
        fun find() = appRoots().flatMap { r -> nodesIn(r) { n -> n.label()?.let(row::matches) == true } }
            .firstNotNullOfOrNull { n -> clickableOf(n)?.takeIf { it.isEnabled } }
        waitFor("the palette row \"/$word\"", 10_000) { find() != null }
        val target = find() ?: fail("No palette row \"/$word\"")
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) fail("Tapping the palette row \"/$word\" failed")
        log("tapped the palette row \"/$word\"")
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

    /** The node itself or its nearest clickable ancestor (Compose may keep an icon's label on the icon). */
    fun clickableOf(n: AccessibilityNodeInfo): AccessibilityNodeInfo? = if (n.isClickable) n else n.parent?.let(::clickableOf)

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

    /**
     * The nodes under the [roots] (themselves included) that [match], in tree order, as [nodesIn] finds them. The walk
     * stops at the absolute [until] ([inTime]): past it no node is visited, a null or stale one included, and no child
     * is fetched.
     */
    private fun nodesBy(until: Long, roots: List<AccessibilityNodeInfo>, match: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            inTime(until)
            node ?: return
            if (match(node)) found += node
            for (i in 0 until node.childCount) {
                inTime(until)
                walk(node.getChild(i))
            }
        }
        roots.forEach(::walk)
        return found
    }

    /** Taps the first enabled element whose label [matches], within 10 s; [name] is what the log and a failure say. */
    private fun tap(name: String, matches: (String) -> Boolean) {
        fun find() = nodes { n -> n.label()?.let(matches) == true }.firstNotNullOfOrNull { n -> clickableOf(n)?.takeIf { it.isEnabled } }
        waitFor("an enabled button \"$name\"", 10_000) { find() != null }
        val target = find() ?: fail("No enabled button \"$name\". Screen: ${screen()}")
        val bounds = Rect().also(target::getBoundsInScreen)
        log("click \"$name\": ${target.className} $bounds")
        // A real tap at the element's centre (UI Automator injects it); the element was found by its label above.
        if (!device.click(bounds.centerX(), bounds.centerY())) fail("Tapping \"$name\" failed")
    }

    /**
     * Clicks the enabled element tagged [tag] whose own or child content description is [desc], through its own
     * accessibility action, so the click goes to that element and not to whatever is at its position.
     */
    fun clickTag(tag: String, desc: String) {
        fun AccessibilityNodeInfo.descs(): List<String> =
            listOfNotNull(contentDescription?.toString()) + (0 until childCount).mapNotNull(::getChild).flatMap { it.descs() }
        fun find() = nodes { it.viewIdResourceName == tag && it.isEnabled && desc in it.descs() }.singleOrNull()
        waitFor("an enabled \"$desc\" ($tag)", 10_000) { find() != null }
        val target = find() ?: fail("No enabled \"$desc\" ($tag). Screen: ${screen()}")
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) fail("Clicking \"$desc\" ($tag) failed")
        log("clicked \"$desc\" ($tag)")
    }

    // ---- Milestone 5: rows by tag prefix, a click by node, Settings by text, the transcript list

    /**
     * Activates [node]'s own click action: it goes to that node, wherever the list has moved it meanwhile (rows move
     * while other rows of the reply finish loading). [step] names it in the log and in a failure, never the node's label.
     */
    fun clickNode(step: String, node: AccessibilityNodeInfo) {
        log("click: $step")
        if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) fail("Clicking failed: $step")
    }

    /**
     * The nodes whose test tag starts with [prefix], in tree order (a reply's text rows `reply:<key>/`, its attachment
     * rows `attachment:<key>/`), read by the absolute [until]: a walk that runs out of time is no reading.
     */
    fun tagged(until: Long, prefix: String): List<AccessibilityNodeInfo> = nodesBy(until, roots(until)) { it.viewIdResourceName?.startsWith(prefix) == true }

    /** The texts of [n] and of every node below it, in tree order, read by the absolute [until]. */
    private fun textsBy(until: Long, n: AccessibilityNodeInfo): List<String> = nodesBy(until, listOf(n)) { true }.mapNotNull { it.text?.toString() }

    /** Settings is on screen: one of its section headings is visible (the drawer shows the screen's name too, but no heading). */
    fun onSettings(): Boolean = nodes { it.isHeading && it.isVisibleToUser && it.text?.toString() in settingsHeadings() }.isNotEmpty()

    private fun settingsHeadings() = (PushE2eTest.SECTIONS + "settings_pictures").map { str(it) }.toSet()

    /** Opens Settings from the chat's drawer when it is not on screen, then waits for one of its headings. */
    fun openSettings() {
        if (onSettings()) return
        click(str("drawer_open"))
        click(str("settings_title"))
        waitFor("Settings", 15_000) { onSettings() }
    }

    /** The Settings row titled [title] that is on screen, read by the absolute [until]: its clickable row shows the title first. Null while it is not. */
    private fun settingsRowOnScreen(title: String, until: Long): AccessibilityNodeInfo? =
        nodesBy(until, roots(until)) { it.isClickable && it.isVisibleToUser }.singleOrNull { row -> segments(textsBy(until, row)).firstOrNull() == title }

    /** Brings the Settings row titled [title] into view by one [sweep] of the Settings list inside the absolute [until]; the row, or null when no look saw it in time. */
    fun settingsRowBy(title: String, until: Long): AccessibilityNodeInfo? = sweep(until, ::settingsList) { settingsRowOnScreen(title, until) }

    /**
     * The value the Settings row titled [title] shows as it lies on screen, read by the absolute [until]: its text after
     * the title. Read without scrolling; null when the row is not on screen or shows its title only.
     */
    fun settingsRowValueOnScreen(title: String, until: Long): String? =
        settingsRowOnScreen(title, until)?.let { segments(textsBy(until, it)).getOrNull(1) }

    /** The Settings screen's own scrolling container, read by the absolute [until]: in the app window that shows the Settings title, the first visible scrollable holding a section heading; null when there is none. */
    private fun settingsList(until: Long): AccessibilityNodeInfo? {
        val title = str("settings_title")
        val headings = settingsHeadings()
        val titled = roots(until).filter { r -> r.packageName == APP && nodesBy(until, listOf(r)) { it.text?.toString() == title }.isNotEmpty() }
        return titled.firstNotNullOfOrNull { r ->
            nodesBy(until, listOf(r)) { it.isScrollable && it.isVisibleToUser && nodesBy(until, listOf(it)) { h -> h.isHeading && h.text?.toString() in headings }.isNotEmpty() }.firstOrNull()
        }
    }

    /** Back until a chat is on screen again (from Settings): fails naming the step when none comes back. Its key. */
    fun backToChat(): String {
        snapshot().chatKey()?.let { return it }
        device.pressBack()
        waitFor("the chat after Back", 10_000) { snapshot().chatKey() != null }
        return snapshot().chatKey() ?: fail("No chat after Back")
    }

    /** The chat screen's transcript list, read by the absolute [until]: the largest scrollable node of the chat screen (tag `chat.key:`) outside the composer area; null when the screen has none that fits. */
    fun transcriptList(until: Long): AccessibilityNodeInfo? {
        val screen = nodesBy(until, roots(until)) { it.viewIdResourceName?.startsWith("chat.key:") == true }.singleOrNull() ?: return null
        val bottom = nodesBy(until, roots(until)) { it.viewIdResourceName == "chat.bottom" }.singleOrNull()?.let { Rect().also(it::getBoundsInScreen) }
        fun area(n: AccessibilityNodeInfo) = Rect().also(n::getBoundsInScreen).let { it.width() * it.height() }
        return nodesBy(until, listOf(screen)) { n -> n.isScrollable && !n.isEditable && Rect().also(n::getBoundsInScreen).let { r -> bottom == null || !bottom.contains(r) } }
            .maxByOrNull(::area)
    }

    // ---- against an absolute deadline: a look through a list never runs past it, and what it reads after it is nothing

    /** The absolute time [timeoutMs] from now: the deadline of the searches below. */
    fun deadline(timeoutMs: Long): Long = SystemClock.uptimeMillis() + timeoutMs

    /**
     * [waitFor] against the absolute [until] (by default [timeoutMs] from now). [condition] is given that deadline and
     * keeps its own scrolling and discovery inside the time that remains ([sweep] does), and its pauses never pass
     * [until]. Its first answer is returned, but only when it was read by [until]: the clock is read after the probe
     * too, so an observation that ends late is no observation. Fails naming [what] as [waitFor] does.
     */
    fun <T : Any> awaitBy(what: String, timeoutMs: Long, until: Long = deadline(timeoutMs), condition: (until: Long) -> T?): T {
        var answer: T? = null
        val seen = observedBy(until, SystemClock::uptimeMillis, { SystemClock.sleep((until - SystemClock.uptimeMillis()).coerceIn(0, 500)) }) { condition(until).also { answer = it } != null }
        if (!seen) {
            if (quiet) fail("Not seen within ${timeoutMs / 1000} s: $what") // the step only
            log("screen when \"$what\" timed out:\n${dump()}")
            fail("Not seen within ${timeoutMs / 1000} s: $what. Screen: ${screen()}")
        }
        return answer!!
    }

    /**
     * One look through the list [findList] gives (looked up again before each scroll, so a node the app replaced is
     * no failure): [visit] is asked on screen first and after every scroll the list accepted, of [directions] (scroll
     * actions, down then up by default), also after one whose wait ended before anything was seen to change. A
     * direction goes on until the list refuses it (an end), or until [NO_PROGRESS] accepted scrolls in a row changed
     * nothing in the list (taken for an end; the viewport after the last of them is visited too): for no other reason
     * does the look turn. The first non-null answer ends the look and is returned; one read after [until] is none, a
     * look or a scroll whose reads run out of time is none too ([OutOfTime]), and no scroll starts after it, nor once
     * [over] says so. Null when no look gave an answer, the list was gone, the time ran out or [over] ended the look.
     *
     * A bounded best effort, not a proof that every row was seen: a list can stand still on the screen for
     * [NO_PROGRESS] scrolls short of its end (inside a very tall row), and the deadline can end a look anywhere.
     */
    private fun <T : Any> sweep(
        until: Long, findList: (Long) -> AccessibilityNodeInfo?, directions: List<Int> = listOf(PAGE_DOWN, PAGE_UP), over: () -> Boolean = { false },
        visit: () -> T?,
    ): T? {
        fun look(): T? = try {
            inTime(until) // a slow scroll or progress read before it may have used the time: then no visit starts
            visit()
        } catch (e: OutOfTime) {
            null
        }?.takeIf { SystemClock.uptimeMillis() <= until }
        if (SystemClock.uptimeMillis() > until) return null
        look()?.let { return it }
        for (action in directions) {
            var unchanged = 0
            while (unchanged < NO_PROGRESS && !over()) {
                val scroll = try { scrollBy(findList, action, until) } catch (e: OutOfTime) { Scroll.NONE }
                if (scroll == Scroll.REFUSED || scroll == Scroll.NONE) break
                unchanged = if (scroll == Scroll.UNCHANGED) unchanged + 1 else 0
                look()?.let { return it }
            }
        }
        return null
    }

    /**
     * One scroll of the list [findList] gives by [action]: MOVED once what the list shows changed ([viewport]); UNCHANGED
     * when the list took the scroll but nothing of it changed within 2 s, judged also when the idle wait used the whole
     * time; REFUSED when the list refused the action (that direction's end). NONE without a list, or when the time
     * [until] is up (then no scroll is asked for). Its reads stop at [until] ([OutOfTime]), its pauses never pass it, and
     * the idle wait is given no more time than is left.
     */
    private fun scrollBy(findList: (Long) -> AccessibilityNodeInfo?, action: Int, until: Long): Scroll {
        if (SystemClock.uptimeMillis() >= until) return Scroll.NONE
        val list = findList(until) ?: return Scroll.NONE
        inTime(until)
        if (!list.refresh()) return Scroll.NONE
        val before = viewport(until, list)
        if (SystemClock.uptimeMillis() >= until) return Scroll.NONE
        if (!list.performAction(action)) return Scroll.REFUSED
        val settle = minOf(until, SystemClock.uptimeMillis() + 2_000)
        (settle - SystemClock.uptimeMillis()).takeIf { it > 0 }?.let { device.waitForIdle(it) }
        while (true) {
            if (SystemClock.uptimeMillis() > until) return Scroll.NONE
            if (viewport(until, list) != before) return Scroll.MOVED // the new viewport is read after every accepted scroll, however long the idle wait took
            val left = settle - SystemClock.uptimeMillis()
            if (left <= 0) return Scroll.UNCHANGED
            SystemClock.sleep(minOf(200L, left))
        }
    }

    /**
     * What the list [list] shows, for a scroll's progress, read by the absolute [until]: its visible nodes' tags (their
     * class when they have none) and where they lie, in tree order. Only the list's own rows are read, never texts
     * elsewhere: a text that changes while the list stands still is no progress, and two viewports are the same only
     * when the same rows lie at the same places.
     */
    private fun viewport(until: Long, list: AccessibilityNodeInfo): List<String> =
        nodesBy(until, listOf(list)) { it.isVisibleToUser }.map { "${it.viewIdResourceName ?: it.className}@" + Rect().also(it::getBoundsInScreen) }

    /** What is shown, for [seek]'s progress: every visible text and where it lies. */
    private fun shown(): List<String> = nodes { it.isVisibleToUser && it.text != null && !it.isEditable }.map { "${it.text}@" + Rect().also(it::getBoundsInScreen) }

    /**
     * Looks for the node [find] returns, on screen first and, while it is not visible, after each scroll of [list]
     * (kept for the whole search; null: a list that fits, searched as it is) forward to its end and then backward to
     * its start ([seek]). [what] names the search in a failure. Null when the node was nowhere.
     */
    fun seekIn(what: String, list: AccessibilityNodeInfo?, find: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        seek(list, 40, "$what: the list is too long to search", "$what: the list is gone", ::shown, find)

    /**
     * The key of the stored reply right after the user message [prompt] ([UiTree.replyAfter]), looked for through the
     * transcript until the absolute [until]. Only a stored key is an answer (`r` and digits), never a live reply's.
     * Null when none was in time.
     */
    fun storedReplyAfter(prompt: String, until: Long): String? =
        sweep(until, ::transcriptList) { snapshotBy(until).replyAfter(prompt)?.takeIf(STORED_REPLY::matches) }

    /** [snapshot] read by the absolute [until]: the same walk of the app's windows, which stops at the deadline ([OutOfTime]). */
    private fun snapshotBy(until: Long): UiTree {
        val out = mutableListOf<UiNode>()
        fun walk(n: AccessibilityNodeInfo?, parent: Int) {
            inTime(until)
            n ?: return
            val r = Rect().also(n::getBoundsInScreen)
            val id = out.size
            out += UiNode(
                id, parent, n.text?.toString(), n.contentDescription?.toString(), n.stateDescription?.toString(), n.className?.toString(),
                r.left, r.top, r.right, r.bottom, n.isClickable, n.isEnabled, n.isHeading, n.liveRegion, n.isEditable, n.viewIdResourceName,
            )
            for (i in 0 until n.childCount) {
                inTime(until)
                walk(n.getChild(i), id)
            }
        }
        roots(until).filter { it.packageName == APP }.forEach { walk(it, -1) }
        return UiTree(out)
    }

    /**
     * Reply [key]'s attachment rows that are on screen (tag `attachment:<key>/a<i>`, at least partly visible), looked
     * for through the transcript until the absolute [until]; null when none was in time.
     */
    fun attachmentRowsBy(key: String, until: Long): List<AccessibilityNodeInfo>? =
        sweep(until, ::transcriptList) { tagged(until, "attachment:$key/").filter { it.isVisibleToUser }.takeIf { it.isNotEmpty() } }

    /**
     * The state attachment row [row] shows, as the name of a tile string: the status line it shows ([TILE_STATES]);
     * `attachment_file` for a file row (no status line); null for a drawn picture. [status] maps the status names to
     * the app's strings, [fileLabel] is the file tile's label without the name. Read by the absolute [until].
     */
    private fun tileState(until: Long, row: AccessibilityNodeInfo, status: Map<String, String>, fileLabel: String): String? {
        val all = nodesBy(until, listOf(row)) { true }
        status.entries.firstOrNull { (_, text) -> all.any { it.text?.toString() == text } }?.key?.let { return it }
        return "attachment_file".takeIf { all.any { it.contentDescription?.toString()?.startsWith(fileLabel) == true } }
    }

    /** The name a tile of attachment [row] shows with its label ([fileLabel] without the name), read by the absolute [until]; null when it shows none. */
    private fun tileName(until: Long, row: AccessibilityNodeInfo, fileLabel: String): String? =
        nodesBy(until, listOf(row)) { it.contentDescription?.toString()?.startsWith(fileLabel) == true }.firstOrNull()
            ?.contentDescription?.toString()?.removePrefix(fileLabel)?.takeIf(String::isNotEmpty)

    /**
     * The picture tile drawn on attachment [row], read by the absolute [until]: the clickable, enabled, visible box
     * labelled [labelPrefix] with a name after it (the label its own, or on a node below it); null while the row shows none.
     */
    private fun pictureTile(until: Long, row: AccessibilityNodeInfo, labelPrefix: String): Pair<AccessibilityNodeInfo, String>? =
        nodesBy(until, listOf(row)) { it.isClickable && it.isEnabled && it.isVisibleToUser }.firstNotNullOfOrNull { c ->
            nodesBy(until, listOf(c)) { n -> n.label()?.startsWith(labelPrefix) == true }.firstOrNull()?.let { n -> c to n.label()!! }
        }?.takeIf { it.second.length > labelPrefix.length }

    /**
     * The drawn picture of reply [key] to click, looked for until the absolute [until]. One pass ([sweep], a bounded
     * best effort) goes through the transcript: on screen first, then after each page down to the list's end, then
     * after each page up to its other end. The picture labelled [preferred] ends the search as soon as a look sees it
     * drawn. One of another name is only noted as seen while the pass goes on. A row that shows no picture and is not
     * loading is passed; on a viewport with a row still loading the look stays for [DWELL_MS].
     *
     * After a pass the search goes back to a row that is still loading and keeps it on screen until that row is through
     * (drawn, or showing another status) or the asked picture is drawn: the one named [preferred] when its tile tells
     * the name, else one whose name could not be read (it may be the asked one), else the first by index (the only one
     * when there is one). A row's fetch runs only while the row is on screen, so a pass that paged on would cancel it
     * every time. The other rows still loading get their hold from the next pass.
     *
     * From the look that first sees a drawn picture of another name, [RETURN_MS] of the budget is kept for taking one:
     * the passes, their dwells, the way back to a held row and the hold all end when only that is left. A drawn picture
     * is taken then, or as soon as no row still loading may be the asked one: from the last look when it holds one,
     * with no new read, else from the first look on a way through the transcript that shows one. The asked picture goes
     * first wherever a look shows it. [onStates] hears the names of the tile strings the rows showed so far whenever
     * one is added. Null when no picture was taken by [until]; nothing here reads or sleeps past it.
     */
    fun pictureTileBy(
        key: String, labelPrefix: String, preferred: String, until: Long, onStates: (List<String>) -> Unit = {},
    ): Pair<AccessibilityNodeInfo, String>? {
        val status = TILE_STATES.associateWith { str(it) }
        val fileLabel = str("attachment_file", "")
        val prefix = "attachment:$key/"
        val asked = preferred.removePrefix(labelPrefix)
        val seen = sortedSetOf<String>()
        val loading = HashMap<String, String?>() // the reply's rows last seen loading: by tag, the names their tiles show
        var otherSeen = false // a drawn picture of another name was seen: the end of the time is kept for taking one
        var lastTiles = emptyList<Tile>() // the pictures of the last whole look

        /** The time left to look for the asked picture: to [until], less [RETURN_MS] once a picture of another name was seen drawn. */
        fun askedLeft(): Long = (if (otherSeen) until - RETURN_MS else until) - SystemClock.uptimeMillis()
        fun askedOver(): Boolean = askedLeft() <= 0

        /**
         * One look at the viewport; [loading], [otherSeen] and [lastTiles] follow what it showed. A tile cut by an edge
         * of the band (its status line hidden: it reads as a file row, or shows nothing) tells nothing: what was known
         * of the row stays.
         */
        fun look(): Look {
            val rows = mutableListOf<String>()
            val loadingHere = mutableListOf<String>()
            val tiles = mutableListOf<Tile>()
            for (row in tagged(until, prefix).filter { it.isVisibleToUser }) {
                val tag = row.viewIdResourceName ?: continue
                rows += tag
                val state = tileState(until, row, status, fileLabel)
                if (state != null && seen.add(state)) onStates(seen.toList())
                if (state == "attachment_loading") {
                    loadingHere += tag
                    loading[tag] = tileName(until, row, fileLabel)
                    continue
                }
                val tile = pictureTile(until, row, labelPrefix)
                if (tile != null) {
                    tiles += Tile(tile.first, tile.second)
                    loading.remove(tag)
                } else if (state != null && state != "attachment_file") {
                    loading.remove(tag) // a status line of another state: the row is through
                }
            }
            if (tiles.any { it.label != preferred }) otherSeen = true
            lastTiles = tiles
            return Look(rows, loadingHere, tiles)
        }

        /**
         * From the look [first], another one twice a second while [stays] holds for the last one and it shows no asked
         * picture, to [stop] and to the end of the asked picture's time ([askedLeft]) at the latest: the last look.
         */
        fun watch(first: Look, stop: Long, stays: (Look) -> Boolean): Look {
            var view = first
            while (view.tiles.none { it.label == preferred } && stays(view)) {
                val left = minOf(stop - SystemClock.uptimeMillis(), askedLeft())
                if (left <= 0) break
                SystemClock.sleep(minOf(500L, left)) // never past the deadline
                if (SystemClock.uptimeMillis() > until) break // no look after the deadline
                view = look()
            }
            return view
        }

        /** The pass's look at one viewport: the asked picture when it is drawn there; while a row on screen is seen loading, the look stays for [DWELL_MS]. */
        fun visit(): Tile? =
            watch(look(), SystemClock.uptimeMillis() + DWELL_MS) { it.loading.isNotEmpty() }.tiles.firstOrNull { it.label == preferred }

        /**
         * Row [row] back on screen, to a viewport where it is seen loading (past one that shows a cut of it only), then
         * the look kept there until that row is through or off the screen, whatever other rows still load, or [watch]
         * ends it: the last look. A way back that sees the row through, or the asked picture, ends there. Null when no
         * such viewport was reached in the asked picture's time.
         */
        fun hold(row: String): Look? {
            val first = sweep(until, ::transcriptList, over = ::askedOver) {
                look().takeIf { v -> row in v.loading || row !in loading || v.tiles.any { it.label == preferred } }
            } ?: return null
            return watch(first, until) { row in it.rows && row in loading }
        }

        /** The asked picture of these, else the first. */
        fun List<Tile>.pick(): Tile? = firstOrNull { it.label == preferred } ?: firstOrNull()

        /**
         * A drawn picture to take, once one of another name was seen and the asked one is not waited for: one of the
         * last look, with no new read, else one of the first look on a way through the transcript that shows any. In
         * time, the last look is still what the screen shows: every scroll the list took was followed by a whole look.
         * Past [until] a scroll may have had none, so nothing of the last look is used then.
         */
        fun otherTile(): Tile? {
            if (!otherSeen) return null
            return lastTiles.pick()?.takeIf { SystemClock.uptimeMillis() <= until }
                ?: sweep(until, ::transcriptList) { look().tiles.pick() }
        }

        while (SystemClock.uptimeMillis() < until) {
            sweep(until, ::transcriptList, over = ::askedOver, visit = ::visit)?.let { return it.box to it.label }
            // The pass is over. A row still loading is held on screen: the asked name when a tile tells it, else one
            // whose name could not be read (it may be the asked one), else the first by index.
            val row = loading.filterValues { it == asked }.keys.minByOrNull(::attachmentIndex)
                ?: loading.filterValues { it == null }.keys.minByOrNull(::attachmentIndex)
                ?: loading.keys.minByOrNull(::attachmentIndex)
            // No hold once only the kept time is left: it would read again what the last look may already show.
            if (row != null && !askedOver()) {
                hold(row)?.tiles?.firstOrNull { it.label == preferred }?.let { return it.box to it.label }
            }
            // No row loads any more, no row that does may still be the asked picture (its name is another one's), or
            // only the kept time is left: the asked one was not found, and another drawn picture is taken. The other
            // rows still loading get their hold from the next pass.
            val askedMayCome = loading.any { it.value == null || it.value == asked }
            if (!askedMayCome || askedOver()) otherTile()?.let { return it.box to it.label }
            SystemClock.sleep((until - SystemClock.uptimeMillis()).coerceIn(0, 500))
        }
        return null
    }

    /** The app's own windows on screen, each with its root (a dialog is a window of its own); empty when none is listed. Fetched only by [until], as [roots]. */
    private fun appWindows(until: Long = Long.MAX_VALUE): List<Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>> = instrumentation.uiAutomation.let { ua ->
        ua.clearCache() // as [roots] does: nodes from another process can be stale otherwise
        inTime(until)
        ua.windows.mapNotNull { w ->
            inTime(until)
            w.root?.let { w to it }
        }.filter { it.second.packageName == APP }
    }

    /** Whether [n] is the chat screen's own root: a node tagged `chat.key:`. */
    private fun isChatScreen(n: AccessibilityNodeInfo): Boolean = n.viewIdResourceName?.startsWith("chat.key:") == true

    /**
     * The id of the window that holds the chat screen (a node tagged `chat.key:`), read before a click may open a
     * window of its own over the chat; [viewerPicture] tells the viewer's window from the chat's by it. Fails naming
     * [step] unless exactly one app window holds the chat screen, so no click is made whose viewer could not be told
     * apart. With no app window listed at all ([appWindows] is empty) the failure says that instead; there is no
     * fallback to the active window's root, as the viewer is looked for in the same list.
     */
    fun chatWindowId(step: String): Int =
        appWindows().ifEmpty { fail("No app window is listed before the click: $step") }
            .filter { (_, r) -> nodesIn(r, ::isChatScreen).isNotEmpty() }.singleOrNull()?.first?.id ?: fail("The chat screen is not in one window before the click: $step")

    /**
     * The open viewer, read by the absolute [until]: the app window, other than the chat's ([chatWindow], read before
     * the picture was clicked), that holds no chat screen (no tag `chat.key:`) and holds the viewer's close button as a
     * real button (visible, enabled, clickable, labelled `viewer_close`). The chat's own content (a data image whose
     * alt text is that label) lies in the chat's window and never qualifies. Null while no such window, or more than
     * one, is on screen.
     */
    private fun viewerRoot(chatWindow: Int, until: Long): AccessibilityNodeInfo? {
        val close = str("viewer_close")
        return appWindows(until).filter { (w, r) -> w.id != chatWindow && nodesBy(until, listOf(r), ::isChatScreen).isEmpty() }.mapNotNull { it.second }
            .singleOrNull { r -> nodesBy(until, listOf(r)) { it.isVisibleToUser && it.isEnabled && it.isClickable && it.contentDescription?.toString() == close }.isNotEmpty() }
    }

    /**
     * The decoded picture in the open viewer (its node labelled `md_image`), visible; null while no viewer is open
     * or it shows nothing yet. Fails when the viewer shows its failure text (a visible text node `md_image_failed`).
     * Both are read in the viewer's own window only ([chatWindow] is the chat's, read before the click): the same
     * labels in the chat, under a data image's alt text, decide nothing here. Read by the absolute [until]: a look
     * that runs out of time is no observation.
     */
    fun viewerPicture(chatWindow: Int, until: Long): AccessibilityNodeInfo? {
        val viewer = viewerRoot(chatWindow, until) ?: return null
        val all = nodesBy(until, listOf(viewer)) { true }
        if (all.any { it.isVisibleToUser && it.text?.toString() == str("md_image_failed") }) fail("The viewer could not show the picture")
        return all.firstOrNull { it.isVisibleToUser && it.contentDescription?.toString() == str("md_image") }
    }

    /**
     * What a reply's rows establish about a Markdown table: DRAWN is the app's own table bar (its title beside its
     * Copy button) with no raw pipe line on screen, RAW is an on-screen raw pipe line, and anything else is
     * INCONCLUSIVE. The check proves that a table was drawn, not how many columns it has.
     */
    enum class TableShown { DRAWN, RAW, INCONCLUSIVE }

    /**
     * What the rows of reply [key] establish about a Markdown table by the absolute [until], using the same bounded
     * sweep as the other picture searches. RAW requires an on-screen text node of this reply holding a raw pipe line.
     * With no raw pipe line on screen, DRAWN requires the table bar, by structure ([tableBar]), in one of this reply's
     * visible text rows; a node that merely carries the Copy button's label is not one. Anything else, including a
     * read out of time, is INCONCLUSIVE.
     */
    fun tableShown(key: String, until: Long): TableShown =
        sweep(until, ::transcriptList) { tableOnScreen(key, until) } ?: TableShown.INCONCLUSIVE

    /** What the rows of reply [key] on screen establish ([TableShown]), read by the absolute [until]; null when they establish nothing. */
    private fun tableOnScreen(key: String, until: Long): TableShown? {
        val rows = tagged(until, "reply:$key/").filter { it.isVisibleToUser }
        val raw = rows.firstOrNull { row ->
            nodesBy(until, listOf(row)) { true }.any { n -> n.isVisibleToUser && n.text?.toString()?.lines()?.any { it.trimStart().startsWith("|") } == true }
        }
        return when {
            raw != null -> TableShown.RAW
            rows.any { tableBar(it, until) } -> TableShown.DRAWN
            else -> null
        }
    }

    /**
     * Whether the text [row] holds the app's table bar, by structure and not by a label alone: among the row's own
     * nodes in order, a visible text node with the table's title (`md_table`) and right after it the Copy button
     * (visible, enabled, clickable, labelled `md_table_copy`) on the title's line ([onOneLine]). The app draws the two
     * so only in a parsed table's bar; a data image whose alt text is the label has no such title on its line, and is
     * not a table. Read by the absolute [until]: the row's children are not read past it.
     */
    private fun tableBar(row: AccessibilityNodeInfo, until: Long): Boolean {
        val title = str("md_table")
        val copy = str("md_table_copy")
        return (0 until row.childCount - 1).any { i ->
            inTime(until)
            val a = row.getChild(i)
            inTime(until)
            val b = row.getChild(i + 1)
            a != null && b != null && a.isVisibleToUser && a.text?.toString() == title &&
                b.isVisibleToUser && b.isEnabled && b.isClickable && b.contentDescription?.toString() == copy && onOneLine(a, b)
        }
    }

    /**
     * Whether the title [a] lies on the button's [b] line: its middle within the button's height, as the bar centres
     * them. The blocks of a reply are stacked one above another, so a text above or below a node is never on its line.
     */
    private fun onOneLine(a: AccessibilityNodeInfo, b: AccessibilityNodeInfo): Boolean {
        val ta = Rect().also { a.getBoundsInScreen(it) }
        val tb = Rect().also { b.getBoundsInScreen(it) }
        return ta.centerY() in tb.top..tb.bottom
    }

    /** Fills the Connect screen and waits for the new chat; returns its id. Nothing is journaled: nothing was sent. */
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
        // earlier scenarios' chats not yet deleted. None of them may be local only.
        val local = shell("run-as $APP sqlite3 databases/apofis.db", "SELECT count(*) FROM SessionEntity WHERE existsOnServer = 0;\n").trim()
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

    /** The app's database row of chat [key], and no other row; null when there is none. Fails on anything it cannot parse. */
    fun chatRow(key: String): ChatRow? {
        if (!SESSION_ID.matches(key)) fail("Not an app session id")
        val out = shell("run-as $APP sqlite3 databases/apofis.db", "SELECT currentId, lineageIds, existsOnServer FROM SessionEntity WHERE key = '$key';\n")
        val lines = out.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val cols = lines.single().split('|')
        val lineage = cols.getOrNull(1)?.split(',')?.filter(String::isNotEmpty).orEmpty()
        if (lines.size != 1 || cols.size != 3 || !SESSION_ID.matches(cols[0]) || lineage.any { !SESSION_ID.matches(it) } || cols[2] !in setOf("0", "1")) {
            fail("Unexpected output reading the app's chat")
        }
        return ChatRow(cols[0], lineage, cols[2] == "1")
    }

    /** Whether the app has created chat [key] (the chat this test opened) on the server. Reads only that chat's row. */
    fun chatOnServer(key: String): Boolean = (chatRow(key) ?: fail("The chat $key is gone from the app's database")).onServer

    /** The chat this scenario sent a message in, if any; [journalSent] writes its one completing line at the end. */
    private var sentChat: String? = null

    /**
     * Writes the scenario's one completing journal line when it sent a message: "chat <scenario> <key> <ids>", the
     * chat's server ids (current first, then earlier ones), or "none" when the app never created it on the server. The
     * build host requires exactly one such line for every scenario with a send line. Call once, at the scenario's end.
     * [ids]: the chat's ids as read before it was left (a left temporary chat has no row to read).
     */
    fun journalSent(ids: List<String>? = null) {
        val key = sentChat ?: return
        sentChat = null
        val line = if (ids != null) {
            if (ids.size !in 1..8 || !ids.all(SESSION_ID::matches)) fail("Not 1 to 8 app session ids")
            ids.joinToString(",")
        } else {
            val row = chatRow(key)
            if (row?.onServer == true) (listOf(row.currentId) + row.lineage).distinct().joinToString(",") else "none"
        }
        journal("chat $scenario $key $line")
    }

    /**
     * Before leaving chat [key]: the exact ids the app deletes for it ([deleteTargets]), checked (1 to 8 app ids),
     * journaled as the scenario's chat line, then each proved this run's by a GET of that very id ([ownedAnswer]). Fails
     * unless every one is proved: the caller then does not leave. Logs each id with a fixed verdict only.
     */
    fun proveLeave(key: String): List<String> {
        val row = chatRow(key)?.takeIf { it.onServer } ?: fail("The chat is not on the server")
        val targets = deleteTargets(key, row.currentId, row.lineage)
        if (targets.size !in 1..8 || !targets.all(SESSION_ID::matches)) fail("The ids the leave deletes are not 1 to 8 app ids")
        journalSent(targets)
        val proofs = targets.map { id -> http("GET", "api/sessions/$id").let { (code, body) -> ownedAnswer(id, code, body, nonce) } }
        targets.zip(proofs).forEach { (id, ok) -> log("leave proof $id: ${if (ok) "this run's" else "not proved"}") }
        if (!leaveAllowed(proofs)) fail("Not every id the leave deletes is proved this run's; not leaving")
        return targets
    }

    /**
     * How the one send of fresh chat [key] ended, within [timeoutMs]: from the phone's own records (the run it follows,
     * its send's run id, or the finish it settled: [RUN_IDS]), then the server's session-matched record of that run once
     * it is terminal; or the send's own failure. Never journals the run.
     */
    fun awaitSendEnd(key: String, timeoutMs: Long): SendEnd {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var session: String? = null // the session id frozen into the send's own body, once read
        var unreadable = false // the last read of the run's record failed transiently
        while (SystemClock.uptimeMillis() < end) {
            if (session == null) session = query("SELECT requestBody FROM PendingSendEntity WHERE sessionKey = '$key';")?.singleOrNull()
                ?.let { runCatching { JSONObject(it).getString("session_id") }.getOrNull() }?.takeIf(SESSION_ID::matches)
            val ids = query(RUN_IDS(key))?.distinct()
            if (ids != null && ids.size > 1) return SendEnd.Unknown("more than one run id for the chat")
            val id = ids?.singleOrNull()
            if (id != null) {
                if (!RUN_ID.matches(id)) return SendEnd.Unknown("a malformed run id")
                // The body's session id; once its row is gone (settled first), the chat's id at that moment.
                val left = end - SystemClock.uptimeMillis()
                if (left <= 0) break
                val r = readRun(id, session ?: chatRow(key)?.currentId ?: key, left.toInt()) // its timeouts: the time left
                decideRunRead(id, r, SystemClock.uptimeMillis(), end, timeoutMs)?.let { return it } // the clock read after the answer
                unreadable = r == null // a timeout, a dropped connection or a 5xx: read again while time is left
            } else if (ids != null) {
                when (query("SELECT state || '|' || attempted FROM PendingSendEntity WHERE sessionKey = '$key';")?.singleOrNull()) {
                    "failed|0" -> return SendEnd.NotAdmitted
                    "failed|1" -> return SendEnd.Unknown("the send failed after it may have reached the server")
                }
            }
            SystemClock.sleep((end - SystemClock.uptimeMillis()).coerceIn(0, 1_000))
        }
        return if (unreadable) SendEnd.RecordUnreadable else SendEnd.Unknown(notSettled(timeoutMs))
    }

    /**
     * The record of run [id] if it is [session]'s; null on a transient failure; [INVALID_RUN] for any other answer.
     * Its connect and read timeouts are [timeoutMs] at most. Never logged.
     */
    private fun readRun(id: String, session: String, timeoutMs: Int): JSONObject? {
        val (code, body) = try {
            http("GET", "v1/runs/$id", timeoutMs)
        } catch (e: java.io.IOException) {
            return null
        }
        if (code >= 500) return null
        val r = if (code == 200) runCatching { JSONObject(body) }.getOrNull() else null
        return r?.takeIf { it.optString("run_id") == id && it.optString("session_id") == session } ?: INVALID_RUN
    }

    /** Waits, bounded, until the phone itself has settled chat [key]: no run it follows and no pending send for it. */
    fun awaitLocalSettlement(key: String, timeoutMs: Long = 60_000) {
        if (!SESSION_ID.matches(key)) fail("Not an app session id")
        waitFor("the phone's own settlement of the chat", timeoutMs) {
            query("SELECT (SELECT count(*) FROM ActiveRunEntity WHERE sessionKey = '$key') + (SELECT count(*) FROM PendingSendEntity WHERE sessionKey = '$key');")?.singleOrNull() == "0"
        }
    }

    /** Whether the app's database has no row for chat [key], by the checked query: an unreadable answer fails, never "no row". */
    fun chatGone(key: String): Boolean {
        if (!SESSION_ID.matches(key)) fail("Not an app session id")
        return when (query("SELECT count(*) FROM SessionEntity WHERE key = '$key';")?.singleOrNull()) {
            "0" -> true
            "1" -> false
            else -> fail("Could not read the app's row of the chat")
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

    /** Journals the id of the run the app is following for chat [sessionKey] (exactly one), with that chat's id. */
    fun journalRun(sessionKey: String): String {
        if (!SESSION_ID.matches(sessionKey)) fail("Not an app session id")
        val ids = shell("run-as $APP sqlite3 databases/apofis.db", "SELECT runId FROM ActiveRunEntity WHERE sessionKey = '$sessionKey';\n").lines().filter(String::isNotBlank)
        val id = ids.singleOrNull()?.takeIf(RUN_ID::matches) ?: fail("Expected one active run for the chat, found ${ids.size}")
        journal("run $id $sessionKey")
        return id
    }

    /**
     * Appends [line] to the device's session journal (once) and reads it back. run-e2e.sh pulls the journal even when
     * this process dies, and the build host reads or deletes on the server only what it names, after checking each
     * session's own record.
     */
    fun journal(line: String) {
        val p = line.split(' ')
        val ok = when (p[0]) {
            "send" -> p.size == 3 && SESSION_ID.matches(p[1]) && SCENARIO.matches(p[2])
            "chat" -> p.size == 4 && SCENARIO.matches(p[1]) && SESSION_ID.matches(p[2]) &&
                (p[3] == "none" || p[3].split(',').let { ids -> ids.size in 1..8 && ids.all(SESSION_ID::matches) })
            "run" -> p.size == 3 && RUN_ID.matches(p[1]) && SESSION_ID.matches(p[2])
            "pushintent" -> PUSH_INTENT.matches(line)
            "pushintent-missing" -> p.size == 2 && SCENARIO.matches(p[1])
            else -> false
        }
        if (!ok) fail("Not a journal line")
        val r = sh("[ -f $SESSIONS ] && { grep -qx '$line' $SESSIONS || echo '$line' >> $SESSIONS; } && grep -qx '$line' $SESSIONS && echo journaled").trim()
        if (r != "journaled") fail("Could not journal \"$line\": $r")
        log("journaled $line")
    }

    /**
     * Sends [text] in the open chat, which must be [chat] (read from the chat screen's tag first): journals "send <chat>
     * <scenario>" before pressing the button showing [button] (Send, or Send to the running reply), so the build host
     * knows a message may have created a session. When [online], waits until the app has created the chat on the server.
     */
    fun send(chat: String, text: String, button: String = str("chat_send"), online: Boolean = true) {
        if (openChatKey() != chat) fail("The open chat is not the one this test opened")
        val composer = composerField() ?: fail("No composer. Screen: ${screen()}")
        setField(composer, text)
        device.waitForIdle()
        if (sentChat != null && sentChat != chat) fail("A scenario sends in one chat only")
        sentChat = chat
        journal("send $chat $scenario")
        clickTag("composer.send", button)
        log("sent: $text")
        if (online) waitFor("the chat on the server", 15_000) { chatOnServer(chat) }
    }

    /**
     * The harness never approves anything: an approval block on screen fails the test at once, without touching it
     * (the owner's server does not ask for approval for these commands).
     */
    fun failOnApproval() {
        if (snapshot().approvalShown(str("chat_approval_title"))) {
            log("APPROVAL requested by the server; not answered")
            fail("The server asked for approval; the harness never approves, so the scenario fails")
        }
    }

    fun screenshot(name: String) {
        sh("mkdir -p $OUT_DIR && screencap -p $OUT_DIR/$name.png")
        log("screenshot $name.png")
    }

    /** Writes the test's own result file next to the screenshots: run-e2e.sh requires one per test in full mode. */
    fun result(d: Description, outcome: String) {
        sh("mkdir -p $OUT_DIR/results && echo $outcome > $OUT_DIR/results/${d.testClass.simpleName}.${d.methodName}.txt")
    }

    // ---- the server's record (read only; deletion is run-e2e.sh's job)

    /**
     * The rows of session [id] on the server, oldest first. First proves the session is this run's (a GET on [id]
     * names [id], an app id, with this run's nonce in its title); fails unless both answers name exactly [id].
     */
    fun serverMessages(id: String): List<JSONObject> = serverMessagePage(id).rows

    /**
     * One page of the rows of session [id] on the server, oldest first, and whether that page was full
     * ([ServerPage]): for the picture method, which takes a line missing from a reply as a verdict only when the page
     * cannot have cut the reply. The same proof, requests, checks and failures as [serverMessages]; one request of
     * the first page, and no further page is asked for. A page is full when it holds as many rows as the answer's
     * `pagination.limit` says ([SERVER_PAGE] when it says nothing usable).
     */
    fun serverMessagePage(id: String): ServerPage {
        if (!SESSION_ID.matches(id)) fail("Not an app session id")
        val (sc, sb) = http("GET", "api/sessions/$id")
        val s = if (sc == 200) runCatching { JSONObject(sb).getJSONObject("session") }.getOrNull() else null
        if (s?.optString("id") != id || !s.optString("title").contains(nonce)) fail("GET $id returned $sc without this run's identity")
        val (code, body) = http("GET", "api/sessions/$id/messages?order=oldest&include_compacted=true")
        if (code != 200) fail("GET messages of $id returned $code")
        val json = JSONObject(body)
        if (json.optString("session_id") != id) fail("The server answered for ${json.optString("session_id")}, not $id")
        val rows = json.getJSONArray("data")
        val limit = json.optJSONObject("pagination")?.optInt("limit")?.takeIf { it > 0 } ?: SERVER_PAGE
        return ServerPage((0 until rows.length()).map(rows::getJSONObject), rows.length() >= limit)
    }

    private fun http(method: String, path: String, timeoutMs: Int = 20_000): Pair<Int, String> {
        val c = URL(url.trimEnd('/') + "/" + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = minOf(10_000, timeoutMs).coerceAtLeast(1)
        c.readTimeout = timeoutMs.coerceAtLeast(1)
        c.setRequestProperty("Authorization", "Bearer $key")
        return try {
            val code = c.responseCode
            code to ((if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } ?: "")
        } finally {
            c.disconnect()
        }
    }
}

/** One page of a session's rows on the server ([AppDriver.serverMessagePage]): the rows, oldest first, and whether the page was full, so that rows may follow it that this page does not hold. */
class ServerPage(val rows: List<JSONObject>, val full: Boolean)

/** How a send ended ([AppDriver.awaitSendEnd]). */
sealed interface SendEnd {
    /** The run the phone recorded for the send, terminal on the server, its record session-matched. */
    data class Run(val id: String, val record: JSONObject) : SendEnd

    /** Failed and never attempted: the app's own flag says no run request of it may have reached the server. */
    object NotAdmitted : SendEnd

    /** The phone holds the run's id, but every read of its record failed transiently until the time was up. */
    object RecordUnreadable : SendEnd

    /** Anything else; [why] is a fixed phrase. */
    data class Unknown(val why: String) : SendEnd
}

/** The placeholder [AppDriver.quiet] puts where the screen would be. */
const val QUIET = "(not shown: fixed diagnostics)"

/** [AppDriver]'s marker for a run record that answered but is not to be trusted. */
val INVALID_RUN = JSONObject()

/** The reason given for a send whose run did not settle within [timeoutMs]. */
fun notSettled(timeoutMs: Long) = "no settled run within ${timeoutMs / 1000} s"

/**
 * One read of run [id]'s record, decided: [record] answered at [answeredAt] never counts after [deadline] (the run did
 * not settle in time, whatever the record says); within it, a terminal record is the send's end, an invalid one
 * ([INVALID_RUN]) ends it unknown, and anything else (not terminal, or a transient failure: null) means read again.
 */
fun decideRunRead(id: String, record: JSONObject?, answeredAt: Long, deadline: Long, timeoutMs: Long): SendEnd? = when {
    answeredAt > deadline -> SendEnd.Unknown(notSettled(timeoutMs))
    record === INVALID_RUN -> SendEnd.Unknown("the run record is invalid or not this send's")
    record != null && record.optString("status") in PushE2eTest.TERMINAL_RUN -> SendEnd.Run(id, record)
    else -> null
}

/**
 * Every run id the phone recorded for chat [key]: the run it follows, its send's run id, and a settled finish (the
 * outbox row written with the settlement, then the notice state it moves to). Read only.
 */
fun RUN_IDS(key: String): String {
    require(SESSION_ID.matches(key)) { "Not an app session id" }
    return "SELECT runId FROM ActiveRunEntity WHERE sessionKey = '$key' UNION SELECT runId FROM PendingSendEntity WHERE sessionKey = '$key' " +
        "AND runId IS NOT NULL UNION SELECT runId FROM NoticeOutboxEntity WHERE sessionKey = '$key' UNION SELECT runId FROM NoticeStateEntity WHERE sessionKey = '$key';"
}

/** The server ids the app deletes for chat [key] (ChatRepository.deleteTargets): current, lineage newest first, the key last. */
fun deleteTargets(key: String, currentId: String, lineage: List<String>): List<String> =
    (listOf(currentId) + lineage.asReversed()).filter { it != key }.distinct() + key

/** A GET of session [id] answered [code] with [body]: this run's only when it names [id], an app id, with [nonce] in its title. */
fun ownedAnswer(id: String, code: Int, body: String, nonce: String): Boolean =
    code == 200 && runCatching { JSONObject(body).getJSONObject("session") }.getOrNull()?.let { s ->
        s.optString("id") == id && id.startsWith("apofis-") && s.optString("title").contains(nonce)
    } == true

/** A leave may start only when every id it deletes was proved this run's. */
fun leaveAllowed(proofs: List<Boolean>): Boolean = proofs.isNotEmpty() && proofs.all { it }

/** Saves a screenshot when a test fails and writes every test's own result file. */
class Evidence(private val app: AppDriver) : TestWatcher() {
    override fun succeeded(description: Description) = app.result(description, "PASS")

    override fun failed(e: Throwable?, description: Description) {
        runCatching { app.screenshot("failed-${description.methodName}") }
        app.result(description, "FAIL")
    }
}
