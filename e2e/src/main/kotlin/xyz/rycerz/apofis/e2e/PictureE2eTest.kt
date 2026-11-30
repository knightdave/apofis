package xyz.rycerz.apofis.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.Closeable
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Milestone 5: a picture the agent saves and names in its reply shows under that reply and opens in the viewer. One
 * model turn, entered only through --m5-model: before anything is reserved, run-e2e.sh asks the add-on whether it is
 * READY, then it reserves the one start in its own ledger, and at the end it keeps the chat for the owner's phone
 * check. The method asks the server only for the run and for the chat's stored rows, and leaves the chat in place.
 *
 * It runs with the driver's fixed diagnostics on for its whole length: a failure or a log names its step, never a
 * label, a file name, a path, a reply text or a body. Three results, each on its own line: "picture shows" is the pass
 * (its absence fails the method); "name matched" and "instructions followed" are recorded only (true, false, or "A15
 * not shown" when the result cannot be judged: also when their own reading failed), and a missing one never fails the
 * method nor repeats the run. "name matched" is true only when the viewer showed the opened picture and its name is
 * the asked one. The scenario owns the three lines: a step writes the line it found, and however the scenario ends,
 * also before anything was sent, its last block writes each line not written yet in its fixed words (false, or "A15
 * not shown": what was not seen), before the journal's completing line. Nothing is sent, clicked or waited for a
 * second time.
 */
@RunWith(AndroidJUnit4::class)
class PictureE2eTest {
    private val app = AppDriver()

    /** Whether each result line was written by its step; [unsaid] writes the others at the scenario's end. */
    private var shows = false
    private var named = false
    private var judged = false

    @get:Rule val evidence = Evidence(app)

    @Test
    fun agentPictureShows() {
        app.quiet = true // first: every failure text and log of this method names its step only
        app.scenario = "agentPictureShows"
        app.log("scenario agentPictureShows starts")
        // The scenario's last block, run once however it ends. By [use], a later failure never replaces an earlier one: the
        // first is thrown with the later one suppressed in it, so the scenario's own failure stays the one thrown.
        Closeable {
            // The result lines come first, as the journal's line may itself fail. By its own [use], the journal's line is
            // written also when writing a result line fails.
            Closeable {
                app.journalSent() // the completing journal line, also when the scenario failed: the harness keeps that chat
            }.use { unsaid() }
            app.log("scenario agentPictureShows ends")
        }.use { show() }
    }

    /** Each result line its step did not write, in its fixed words: what was not seen says false, or "A15 not shown". */
    private fun unsaid() {
        if (!shows) app.log("picture shows: false")
        if (!named) app.log("name matched: false")
        if (!judged) app.log("instructions followed: A15 not shown")
    }

    private fun show() {
        val nonce = app.nonce
        val name = "apofis-e2e-$nonce.png"
        val prompt = "Test $nonce: make a 64 by 64 PNG in one colour with Python's standard library, name it $name and show it to me in this chat. " +
            "Then compare PNG and JPEG for small charts in a short table with two columns."

        // 1. Ready before any send: Settings, Pictures says Ready (the run instructions name the picture folder only then).
        // The row is found and brought into view once; the wait for Ready then only reads its value. Both share one
        // deadline, and a Ready read after it authorizes no send.
        app.freshStart()
        val chat = app.connect(app.directUrl)
        app.openSettings()
        val title = app.str("settings_pictures")
        val settingsBy = app.deadline(60_000)
        app.awaitBy("Pictures row", 60_000, settingsBy) { app.settingsRowBy(title, it) }
        val ready = app.str("settings_pictures_ready")
        app.awaitBy("Pictures row Ready", 60_000, settingsBy) { until -> app.settingsRowValueOnScreen(title, until).takeIf { value -> value == ready } }
        if (app.backToChat() != chat) fail("The chat after Settings is not the one this method opened")

        // 2 and 3. The one send, and its completed run.
        app.send(chat, prompt)

        val end = app.awaitSendEnd(chat, 300_000)
        if (end !is SendEnd.Run || end.record.optString("status") != "completed") fail("The run did not complete")
        // The phone has settled the chat itself (no run it follows, no pending send), as the other model methods wait for.
        app.awaitLocalSettlement(chat)

        // 4. This turn's reply by the app's tags: a stored key only (r and digits), never the live reply's, and waited
        //    for, since the stored reply lands after the run's record does; and what the reply shows of a table, read
        //    before the viewer covers it (a drawn table is the app's own table bar, by its structure).
        val reply = app.awaitBy("this turn's stored reply", 60_000) { app.storedReplyAfter(prompt, it) }
        val table = recorded { app.tableShown(reply, app.deadline(60_000)) }

        // 5. Picture shows: a drawn picture among the reply's attachment rows, also those below the fold, searched for
        //    within the time and progress bounds (a best effort, not a proof that every row was seen). The asked
        //    picture is preferred to one of another name, and a row still loading is kept on screen after a pass; once
        //    a picture of another name was seen drawn, the end of the bound is kept for taking one: the one on screen,
        //    else one met on the way back. The picture is clicked once, and only the viewer's own window showing it
        //    proves the click: the chat's window is noted before the click, and the viewer is a different app window.
        //    "name matched" is about the opened picture only: it is written after the viewer showed it, so a refused
        //    click or a viewer without the picture says false.
        val prefix = app.str("attachment_image", "")
        val wanted = app.str("attachment_image", name)
        app.awaitBy("reply attachment rows", 60_000) { app.attachmentRowsBy(reply, it) }
        val tile = app.awaitBy("picture tile", 120_000) { until ->
            app.pictureTileBy(reply, prefix, wanted, until) { seen -> app.log("tile states: ${seen.joinToString(" ")}") } // fixed names only
        }
        val chatWindow = app.chatWindowId("picture tile")
        app.clickNode("picture tile", tile.first)
        app.awaitBy("viewer picture", 60_000) { until -> app.viewerPicture(chatWindow, until) } // the clock is read after each probe: a late picture does not pass
        app.log("picture shows: true")
        shows = true
        app.log("name matched: ${tile.second == wanted}") // only now: this tile's picture was opened and the viewer showed it
        named = true

        // Instructions followed (recorded). The shown attachment's path is the app's own binding of this chat, this
        // reply and the shown name: exactly one row, else the result cannot be judged (no other path is substituted).
        // The MEDIA line is looked for once, in the text the app itself scanned for this reply. A line missing from a
        // page that may have cut the reply is no verdict.
        val id = reply.removePrefix("r").toLongOrNull()
        val shown = tile.second.removePrefix(prefix)
        val path = recorded {
            id?.let { app.query("SELECT path FROM AgentFileEntity WHERE sessionKey = '$chat' AND messageId = $it;") }
                ?.filter { it.substringAfterLast('/') == shown }?.singleOrNull()
        }
        val media = recorded {
            path?.let { p ->
                if ("/cache/generated/images/" in p) id?.let { mediaLineNamed(app.serverMessagePage(chat), it, p) } else false
            }
        }
        app.log("instructions followed: ${verdict(path, media, table)}")
        judged = true
    }
}

/** [block]'s value, or null when it failed: a recorded result never fails the method. */
private inline fun <T> recorded(block: () -> T): T? = try {
    block()
} catch (e: Exception) {
    null
} catch (e: AssertionError) {
    null
}

/** The fixed verdict, in its required precedence: no unique path first, then the MEDIA facts, then the table. */
private fun verdict(path: String?, media: Boolean?, table: AppDriver.TableShown?): String = when {
    path == null -> "A15 not shown"
    "/cache/generated/images/" !in path -> "false"
    media == false -> "false"
    media == null -> "A15 not shown"
    table == AppDriver.TableShown.DRAWN -> "true"
    table == AppDriver.TableShown.RAW -> "false"
    else -> "A15 not shown"
}

/**
 * Whether the reply the app shows as `r[replyId]` has, outside fenced blocks, a line that is exactly `MEDIA:` followed
 * by [path], read from the server's [page] as the app read that reply. Null when that is not judged: the page holds no
 * row of the reply; or the line is missing from a page that was full while nothing on it ended the reply, so that the
 * reply may go on past the page (the method reads one page and asks for no other). A line that is found is a finding
 * on any page: the app's fence state at a line depends on the lines before it, and those are all on the page.
 */
private fun mediaLineNamed(page: ServerPage, replyId: Long, path: String): Boolean? {
    val reply = foldedReply(page.rows, replyId) ?: return null
    return when {
        mediaLineIn(reply.text, path) -> true
        page.full && !reply.ended -> null
        else -> false
    }
}

/** A reply as the app folded it ([foldedReply]): its text, and whether the row that ends it was read. */
private class ReplyText(val text: String, val ended: Boolean)

/**
 * The reply the app shows as `r[replyId]`, as `buildTranscript` folds it (`chat/Transcript.kt`): from the row of that
 * id on, the content of each assistant row that is a string and not blank, in order, joined by two line feeds. A
 * `session_meta` row and a row of the display kind `hidden` are left out and change nothing. A user row of any kind (the
 * row that starts a turn, a steer) or a row of any other display kind (a notice) ends the reply. Any other row (a tool
 * result, a system row) is a step or nothing, never text. Null when [rows] hold no row of that id.
 */
private fun foldedReply(rows: List<JSONObject>, replyId: Long): ReplyText? {
    val first = rows.indexOfFirst { it.optLong("id") == replyId }
    if (first < 0) return null
    val texts = mutableListOf<String>()
    var ended = false
    loop@ for (row in rows.drop(first)) {
        val kind = row.str("display_kind")
        when {
            row.str("role") == "session_meta" || kind == "hidden" -> Unit
            row.str("role") == "user" || kind != null -> {
                ended = true
                break@loop
            }
            row.str("role") == "assistant" -> (row.opt("content") as? String)?.takeIf(String::isNotBlank)?.let(texts::add)
            else -> Unit
        }
    }
    return ReplyText(texts.joinToString("\n\n"), ended)
}

/**
 * Whether [text], the text of one reply as the app scans it (`scanAttachments`), has a line that is exactly `MEDIA:`
 * followed by [path] outside fenced blocks. One fence state for the whole text, as the app keeps one for the reply: a
 * fence a row leaves open is still open where the next row's text begins. The first three backticks after whitespace
 * open a fence, also with a language after them. Inside a fence only three backticks followed by whitespace alone
 * close it, and another opener does not.
 */
private fun mediaLineIn(text: String, path: String): Boolean {
    var fenced = false
    return text.lines().any { line ->
        val first = line.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) line.length else it }
        val backticks = line.startsWith("```", first)
        if (fenced) {
            if (backticks && (first + 3 until line.length).all { line[it].isWhitespace() }) fenced = false
            false
        } else if (backticks) {
            fenced = true
            false
        } else {
            line == "MEDIA:$path"
        }
    }
}
