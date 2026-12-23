package pl.rycerz.apofis.ui

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.time.ZoneOffset
import org.robolectric.Shadows.shadowOf
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.ui.chat.FIELD_TAG
import pl.rycerz.apofis.ui.drawer.ActionError
import pl.rycerz.apofis.ui.drawer.ArchivedScreen
import pl.rycerz.apofis.ui.drawer.DrawerActions
import pl.rycerz.apofis.ui.drawer.DrawerContent
import pl.rycerz.apofis.ui.drawer.DrawerRow
import pl.rycerz.apofis.ui.drawer.Prompt
import pl.rycerz.apofis.ui.drawer.PromptActions
import pl.rycerz.apofis.ui.drawer.PromptHost
import pl.rycerz.apofis.ui.drawer.PromptKind
import pl.rycerz.apofis.ui.drawer.PushDrawer
import pl.rycerz.apofis.ui.drawer.PushDrawerValue
import pl.rycerz.apofis.ui.drawer.rememberPushDrawerState
import pl.rycerz.apofis.ui.drawer.groupSessions
import androidx.compose.runtime.Composable
import kotlinx.coroutines.test.runTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ComposeError
import pl.rycerz.apofis.chat.UnsentText
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.ReplyOutcome
import pl.rycerz.apofis.chat.SendState
import pl.rycerz.apofis.chat.ToolStep
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.run.Connection
import pl.rycerz.apofis.run.LiveReply
import pl.rycerz.apofis.settings.ThemeMode
import pl.rycerz.apofis.ui.chat.ChatActions
import pl.rycerz.apofis.ui.chat.ChatScreen
import pl.rycerz.apofis.ui.chat.ChatUiState
import pl.rycerz.apofis.ui.chat.ComposerMode
import pl.rycerz.apofis.ui.chat.StatusLine
import pl.rycerz.apofis.ui.chat.withLive
import pl.rycerz.apofis.ui.connect.ConnectScreen
import pl.rycerz.apofis.ui.connect.ConnectState
import pl.rycerz.apofis.ui.connect.ConnectViewModel
import pl.rycerz.apofis.ui.settings.SettingsScreen
import pl.rycerz.apofis.notify.NotificationAccess
import pl.rycerz.apofis.notify.Runtime
import pl.rycerz.apofis.push.PushState
import pl.rycerz.apofis.push.PushUi
import pl.rycerz.apofis.ui.settings.NotificationsRow
import pl.rycerz.apofis.ui.settings.NotificationsUi
import pl.rycerz.apofis.ui.theme.SeedSchemes
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import pl.rycerz.apofis.chat.Answer
import pl.rycerz.apofis.ui.theme.ApofisTheme
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasClickAction
import org.junit.Assert.assertFalse
import pl.rycerz.apofis.R
import androidx.compose.ui.semantics.SemanticsNode
import kotlin.math.roundToInt
import pl.rycerz.apofis.ui.theme.ApofisColors
import pl.rycerz.apofis.ui.theme.contrastRatio
import pl.rycerz.apofis.api.MessageDto
import pl.rycerz.apofis.chat.buildTranscript
import pl.rycerz.apofis.sync.OtherEntry
import pl.rycerz.apofis.sync.OtherLease
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.otherKey
import pl.rycerz.apofis.ui.chat.OtherReaderScreen
import pl.rycerz.apofis.ui.chat.ReadLife
import pl.rycerz.apofis.ui.chat.ReadTag
import pl.rycerz.apofis.ui.chat.ReaderBody
import pl.rycerz.apofis.ui.chat.ReaderUiState

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ScreenshotTest {
    @get:Rule
    val rule = createComposeRule()
    private fun connectVm() = ConnectViewModel(current = null, willClearCache = { false }, save = {})

    @Test
    fun connect_light() {
        val vm = connectVm()
        rule.shot("connect_light", ThemeMode.LIGHT) { ConnectScreen(vm, onBack = null) }
    }

    @Test
    fun connect_dark() {
        val vm = connectVm().apply { onUrlChange("http://[200:1234::1]:8642") }
        rule.shot("connect_dark", ThemeMode.DARK) { ConnectScreen(vm, onBack = null) }
    }

    @Test
    fun connect_error() = runTest {
        val vm = connectVm()
        vm.onUrlChange("hermes.local:8642")
        vm.onKeyChange("sk-123")
        vm.connect()?.join()
        rule.shot("connect_error", ThemeMode.LIGHT) { ConnectScreen(vm, onBack = null) }
    }

    @Test
    fun connect_server_change() {
        val vm = ConnectViewModel(current = null, willClearCache = { true }, save = {}, check = {}) // the server answers at once
        vm.onUrlChange("https://hermes.example:8642")
        vm.onKeyChange("sk-123")
        val check = vm.connect()!!
        shadowOf(Looper.getMainLooper()).idle() // runs what is queued now, then returns
        assertTrue(check.isCompleted)
        assertEquals(ConnectState.ConfirmServerChange, vm.state)
        rule.windowShot("connect_server_change", hasText("Switch server?")) { ConnectScreen(vm, onBack = null) }
    }

    @Composable
    private fun Settings() = SettingsScreen(
        serverUrl = "https://hermes.example:8642/",
        themeMode = ThemeMode.SYSTEM,
        dynamicColor = true,
        pureBlack = false,
        blur = false,
        chatFontScale = 1f,
        enterToSend = false,
        haptics = true,
        versionName = "0.1.0",
        notifications = { NotificationsRow(NotificationsUi(NotificationAccess(Runtime.GRANTED, true, true, true), PushUi(PushState.NoDistributor), null)) {} },
        onConnection = {},
        onThemeMode = {},
        onDynamicColor = {},
        onPureBlack = {},
        onBlur = {},
        onChatFontScale = {},
        onEnterToSend = {},
        onHaptics = {},
        onLicenses = {},
        onBack = {},
    )

    @Test
    fun settings_light() = rule.shot("settings_light", ThemeMode.LIGHT) { Settings() }

    @Test
    fun settings_dark() = rule.shot("settings_dark", ThemeMode.DARK) { Settings() }

    // ---- chat ----

    private val now = FIXED_NOW
    private val utc = ZoneOffset.UTC

    private val question = UserMessage("u1", "How do I find the largest files in my home directory?", steered = false, timestamp = now)
    private val listing = ToolStep("c1", "terminal", "command=du -ah ~ | sort -rh | head", "4.0G  /home/user", false, error = false, running = false, durationSeconds = 1.3)
    private val answer = AssistantReply(
        "r2",
        listOf(listing),
        "Use du and sort:\n\n```sh\ndu -ah ~ | sort -rh | head -n 10\n```\n\nThe biggest entry is your Downloads folder, at 4 GB.",
        now,
    )

    private fun chat(
        items: List<ChatItem>,
        status: StatusLine = StatusLine.IDLE,
        composer: ComposerMode = ComposerMode.SEND_DISABLED,
        draft: String = "",
        live: LiveReply? = null,
        title: String = "Largest files",
    ) = ChatUiState("apofis-1", title, status, withLive(items, live) { now }, composer, draft, "hermes.example", live)

    private fun live(text: String = "", steps: List<ToolStep> = emptyList(), status: String = "running", pending: PendingControl? = null) =
        LiveReply("run_1", status, text, steps, pending, Connection.LIVE)

    /** [routeButtons]: the route's Drawer and New chat buttons in the bar, as the app shows them. */
    private fun chatShot(name: String, state: ChatUiState, mode: ThemeMode = ThemeMode.LIGHT, seed: SeedSchemes? = null, routeButtons: Boolean = false, act: () -> Unit = {}) =
        rule.shot(name, mode, seed, act = act) {
            ChatScreen(
                state, object : ChatActions {}, onOpenConnection = {}, zone = utc, today = FIXED_TODAY,
                navigationIcon = { if (routeButtons) DrawerButton {} }, appBarActions = { if (routeButtons) NewChatButton {} },
            )
        }

    @Test
    fun chat_empty() = chatShot("chat_empty", chat(emptyList(), title = ""))

    @Test
    fun chat_conversation_light() = chatShot("chat_conversation_light", chat(listOf(question, answer)), routeButtons = true)

    @Test
    fun chat_conversation_dark() = chatShot("chat_conversation_dark", chat(listOf(question, answer)), ThemeMode.DARK)

    @Test
    fun chat_streaming() = chatShot(
        "chat_streaming",
        chat(listOf(question), StatusLine.WORKING, ComposerMode.STOP, live = live("Use du and sort. The command below lists the ten")),
    )

    // The conversation under dynamic color, with fixed seeds through the real derivation path.
    @Test
    fun chat_seed_purple_light() = chatShot("chat_seed_purple_light", chat(listOf(question, answer)), seed = PurpleSeed)

    @Test
    fun chat_seed_purple_dark() = chatShot("chat_seed_purple_dark", chat(listOf(question, answer)), ThemeMode.DARK, PurpleSeed)

    @Test
    fun chat_seed_green_light() = chatShot("chat_seed_green_light", chat(listOf(question, answer)), seed = GreenSeed)

    @Test
    fun chat_seed_green_dark() = chatShot("chat_seed_green_dark", chat(listOf(question, answer)), ThemeMode.DARK, GreenSeed)

    /** The field has the focus: the text moves up and the model button shows. */
    @Test
    fun chat_typing_dark() = chatShot(
        "chat_typing_dark", chat(listOf(question, answer)).copy(choice = ChatModel("gpt-6.1-terra-900k", "home", "high")), ThemeMode.DARK, GreenSeed,
        act = {
            rule.onNodeWithTag(FIELD_TAG).performClick()
            rule.mainClock.advanceTimeBy(600) // no keyboard comes here
        },
    )

    @Test
    fun chat_tool_running() = chatShot(
        "chat_tool_running",
        chat(listOf(question), StatusLine.WORKING, ComposerMode.STEER, draft = "Skip hidden folders", live = live(steps = listOf(listing.copy(result = null, running = true, durationSeconds = null)))),
    )

    @Test
    fun chat_tool_error() = chatShot(
        "chat_tool_error",
        chat(listOf(question, answer.copy(steps = listOf(listing.copy(result = "du: cannot read directory", error = true)), text = "I could not read some folders, so the sizes may be too small."))),
    )

    @Test
    fun chat_queued_and_failed() = chatShot(
        "chat_queued_and_failed",
        chat(
            listOf(
                question,
                answer,
                UserMessage("pa", "And in /var?", false, now, SendState.FAILED, "a", error = "unconfirmed", attempted = true),
                UserMessage("pb", "Also sort them by date", false, now, SendState.QUEUED, "b"),
            ),
        ),
    )

    private val approval = chat(listOf(question), StatusLine.WORKING, ComposerMode.STOP, live = live(steps = listOf(listing), pending = PendingControl("approval", "ctl_1", 2, "rm -rf ~/Downloads/old-isos", null)))

    @Test
    fun chat_approval() = chatShot("chat_approval", approval)

    private val app: Application = ApplicationProvider.getApplicationContext()

    /** Prints `seen|<what>|<value>` to the XML's system-out and returns [value]: every run records what each assertion decides on. */
    private fun <T> seen(what: String, value: T): T = value.also { println("seen|$what|$it") }

    /** Pixels of [b] inside [r]; [r] must be nonempty and lie wholly inside the image (the whole intended sample, never silently clipped). */
    private fun pixels(b: Bitmap, r: Rect): IntArray {
        assertTrue("region $r is nonempty and wholly inside the ${b.width}x${b.height} image", !r.isEmpty && Rect(0, 0, b.width, b.height).contains(r))
        return IntArray(r.width() * r.height()).also { b.getPixels(it, 0, r.width(), r.left, r.top, r.width(), r.height()) }
    }
    private fun Bitmap.all() = pixels(this, Rect(0, 0, width, height))
    private fun IntArray.count(color: Color) = count { it == color.toArgb() }
    private fun IntArray.majority() = groupBy { it }.maxBy { it.value.size }.key

    /** The layout of the one composed text [text] (unmerged: the label inside its button), as TextFit.kt reads it. */
    private fun layoutOf(text: String): TextLayoutResult {
        val node = rule.onNode(hasText(text) and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNode()
        return ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
    }

    /**
     * The element [node] as drawn in [root]: its intended rectangle in root pixels, from its unclipped layout bounds (its
     * position in the root and its size), and the pixels of that rectangle taken from [root]. The rectangle must be
     * nonempty, lie wholly inside the image and equal the node's clipped bounds in the root (no ancestor cut any of it);
     * it is never intersected with the screen.
     */
    private fun wholeOf(root: Bitmap, node: SemanticsNode): Pair<Rect, IntArray> {
        fun inPixels(left: Float, top: Float, right: Float, bottom: Float) = Rect(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt())
        val at = node.positionInRoot
        val whole = inPixels(at.x, at.y, at.x + node.size.width, at.y + node.size.height)
        val shown = node.boundsInRoot.let { inPixels(it.left, it.top, it.right, it.bottom) }
        assertTrue(
            "element $whole is nonempty, wholly inside the ${root.width}x${root.height} image and not clipped by an ancestor (clipped bounds $shown)",
            !whole.isEmpty && Rect(0, 0, root.width, root.height).contains(whole) && whole == shown,
        )
        return whole to pixels(root, whole)
    }

    /** The control card's glyph column, left of its [heading] rectangle as [wholeOf] validated it (ApprovalBlock.kt:206-208: 24 dp column, 8 dp gap). */
    private fun glyphOf(root: Bitmap, heading: Rect): IntArray {
        val dp = rule.density.density
        val centerY = heading.exactCenterY()
        return pixels(root, Rect((heading.left - 32 * dp).toInt(), (centerY - 10 * dp).toInt(), (heading.left - 8 * dp).toInt(), (centerY + 10 * dp).toInt()))
    }

    /** The clarify card with [choices]. */
    private fun clarifyState(choices: List<String>) = chat(
        listOf(question), StatusLine.WORKING, ComposerMode.ANSWER,
        live = live(pending = PendingControl("clarify", "q_a", 3, null, "Which folder should I clean up first?", choices)),
    ).copy(answer = Answer("run_1", "q_a", 3, ""))

    // Calibrated at w360dp-h760dp-xhdpi: three lines with at least two words to spare; CUT is eight words past the last three-line count
    private val THREE_LINES = "Move the old phone backups from the Downloads folder into the archive on the external drive, then"
    private val CUT = "Move the old phone backups from the Downloads folder into the archive on the external drive, then remove the duplicate copies that are more than one year old"

    @Test
    fun chat_approval_dark() {
        lateinit var c: ApofisColors
        lateinit var s: ColorScheme
        rule.shot("chat_approval_dark", ThemeMode.DARK) {
            c = ApofisTheme.colors
            s = MaterialTheme.colorScheme
            ChatScreen(approval, object : ChatActions {}, onOpenConnection = {}, zone = utc, today = FIXED_TODAY)
        }
        val root = rule.onRoot().captureToImage().asAndroidBitmap()
        val title = app.getString(R.string.chat_approval_title)
        val (heading, headingPixels) = wholeOf(root, rule.onNodeWithText(title).fetchSemanticsNode())
        val warning = seen("approval warning glyph pixels", glyphOf(root, heading).count(c.warning))
        assertTrue("warning glyph drawn in colors.warning: $warning", warning >= 10)
        val ratio = seen("approval warning contrast", contrastRatio(c.warning, c.timelineFill))
        assertTrue("warning glyph readable on the card: $ratio", ratio >= 3.0)
        val fill = seen("approval heading majority", headingPixels.majority())
        assertEquals("card fill", c.timelineFill.toArgb(), fill)
        val once = wholeOf(root, rule.onNode(hasText(app.getString(R.string.chat_approval_once)) and hasClickAction()).fetchSemanticsNode()).second
        val primary = seen("approval once primary pixels", once.count(s.primary))
        assertTrue("Allow once filled in primary: $primary", primary > 0)
        val onPrimary = seen("approval once onPrimary pixels", once.count(s.onPrimary))
        assertTrue("Allow once text in onPrimary: $onPrimary", onPrimary > 0)
    }

    @Test
    fun chat_clarify_choices_dark() {
        lateinit var c: ApofisColors
        lateinit var s: ColorScheme
        rule.shot("chat_clarify_choices_dark", ThemeMode.DARK) {
            c = ApofisTheme.colors
            s = MaterialTheme.colorScheme
            ChatScreen(clarifyState(listOf(THREE_LINES, CUT)), object : ChatActions {}, onOpenConnection = {}, zone = utc, today = FIXED_TODAY)
        }
        val whole = layoutOf(THREE_LINES)
        seen("THREE_LINES lines|ellipsized|overflow", "${whole.lineCount}|${whole.isLineEllipsized(whole.lineCount - 1)}|${whole.didOverflowHeight}")
        assertTrue("THREE_LINES lays out in exactly three lines, none cut: ${whole.lineCount}", whole.lineCount == 3 && !whole.didOverflowHeight && !whole.isLineEllipsized(2))
        val cut = layoutOf(CUT)
        seen("CUT lines|ellipsized|overflow", "${cut.lineCount}|${cut.isLineEllipsized(cut.lineCount - 1)}|${cut.didOverflowHeight}")
        assertTrue("CUT stops at three lines with an ellipsis: ${cut.lineCount}", cut.lineCount == 3 && cut.isLineEllipsized(2))
        val clipped = rule.clippedTexts()
        assertTrue("the cut label counts as clipped", seen("CUT clipped", CUT in clipped))
        assertFalse("the three-line label is not clipped", seen("THREE_LINES clipped", THREE_LINES in clipped))
        val root = rule.onRoot().captureToImage().asAndroidBitmap()
        val title = app.getString(R.string.chat_clarify_title)
        val (heading, headingPixels) = wholeOf(root, rule.onNodeWithText(title).fetchSemanticsNode())
        val info = seen("clarify info glyph pixels", glyphOf(root, heading).count(c.timelineStrong))
        assertTrue("info glyph drawn in colors.timelineStrong: $info", info >= 10)
        val fill = seen("clarify heading majority", headingPixels.majority())
        assertEquals("card fill", c.timelineFill.toArgb(), fill)
        val choice = wholeOf(root, rule.onNode(hasText(CUT) and hasClickAction()).fetchSemanticsNode()).second
        val onSurface = seen("clarify CUT onSurface pixels", choice.count(s.onSurface))
        assertTrue("choice text in onSurface: $onSurface", onSurface > 0)
    }

    @Test
    fun chat_stopped_notice() = chatShot(
        "chat_stopped_notice",
        chat(listOf(question, answer.copy(steps = emptyList(), text = "Use du and sort. The command", outcome = ReplyOutcome.STOPPED))),
    )

    @Test
    fun chat_unknown_notice() = chatShot(
        "chat_unknown_notice",
        chat(listOf(question), StatusLine.WORKING, ComposerMode.STOP, live = live("Use du and sort.", status = "unknown")),
    )

    @Test
    fun chat_offline() = chatShot(
        "chat_offline",
        chat(listOf(question, answer), StatusLine.OFFLINE, ComposerMode.SEND, draft = "What about /var?"),
    )

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun chat_polish_locale() = chatShot(
        "chat_polish_locale",
        chat(
            listOf(
                UserMessage("u1", "Jak znaleźć największe pliki w katalogu domowym?", false, now),
                AssistantReply("r2", listOf(listing), "Użyj du i sort:\n\n```sh\ndu -ah ~ | sort -rh | head -n 10\n```", now, outcome = ReplyOutcome.INTERRUPTED),
                UserMessage("pb", "A w /var?", false, now, SendState.QUEUED, "b"),
            ),
            StatusLine.KEY_REJECTED,
            title = "Największe pliki",
        ),
    )

    @Test
    fun chat_approval_without_command() = chatShot(
        "chat_approval_without_command",
        chat(listOf(question), StatusLine.WORKING, ComposerMode.STOP, live = live(pending = PendingControl("approval", "ctl_1", 2, null, null))),
    )

    @Test
    fun chat_unsent_notice() = chatShot(
        "chat_unsent_notice",
        chat(listOf(question, answer), composer = ComposerMode.SEND, draft = "And hidden files too?")
            .copy(unsent = UnsentText(1, "Which of these can I safely delete?", ComposeError.NOT_STORED)),
    )

    @Test
    fun chat_load_failed() = chatShot("chat_load_failed", ChatUiState("", "", StatusLine.LOAD_FAILED, emptyList(), ComposerMode.SEND_DISABLED, ""))

    // ---- drawer ----

    private val today = FIXED_TODAY

    private fun at(daysAgo: Long, hour: Int) = today.minusDays(daysAgo).atTime(hour, 0).toEpochSecond(utc).toDouble()

    private fun session(key: String, title: String?, active: Double, pinned: Boolean = false) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = title, pinned = pinned, archived = false, startedAt = active,
        lastActiveAt = active, messageCount = 4, preview = null, stale = false, existsOnServer = true,
    )

    private val sessions = listOf(
        session("apofis-1", "Largest files", at(0, 11)),
        session("apofis-2", "Kubernetes upgrade checklist", at(30, 9), pinned = true),
        session("apofis-3", "Trip to Lisbon: three days, mostly on foot, with a list of bakeries", at(0, 9)),
        session("apofis-4", "Sourdough starter schedule", at(1, 22)),
        session("apofis-5", null, at(1, 8)),
        session("apofis-6", "Birthday gift ideas", at(6, 18)),
        session("apofis-7", "Plan the garden beds", at(9, 12)),
    )

    private fun rows(query: String = "") = groupSessions(sessions, query, "apofis-1", today, utc).map {
        when ((it as? DrawerRow.Chat)?.key) {
            "apofis-3" -> it.copy(running = true)
            "apofis-4" -> it.copy(needsInput = true)
            else -> it
        }
    }

    @Composable
    private fun DrawerOpen(rows: List<DrawerRow>, query: String = "", hasArchived: Boolean = true, refreshFailed: Boolean = false) {
        PushDrawer(
            rememberPushDrawerState(PushDrawerValue.Open),
            drawerContent = { DrawerContent(rows, query, refreshFailed, hasArchived, object : DrawerActions {}, {}, {}, {}, {}) },
        ) { dragArea ->
            ChatScreen(chat(listOf(question, answer)), object : ChatActions {}, onOpenConnection = {}, zone = utc, today = FIXED_TODAY, dragArea = dragArea)
        }
    }

    private fun prompt(kind: PromptKind, running: Boolean = false, error: ActionError? = null) =
        Prompt(kind, "apofis-3", "Trip to Lisbon: three days, mostly on foot, with a list of bakeries", pinned = false, archived = false, running = running, token = 1, error = error)

    @Test
    fun drawer_groups_light() = rule.shot("drawer_groups_light", ThemeMode.LIGHT) { DrawerOpen(rows()) }

    @Test
    fun drawer_groups_dark() = rule.shot("drawer_groups_dark", ThemeMode.DARK) { DrawerOpen(rows(), refreshFailed = true) }

    private fun other(id: String, label: String, active: Double, pinned: Boolean = false) =
        OtherEntry(OtherRef(id, OtherLease(Any()), otherKey(id)), label, pinned, false, active, active)

    private val others = listOf(
        other("f_1", "Backup notes", at(0, 10)),
        other("f_2", "Check the backup job", at(3, 9)),
        other("f_3", "", at(0, 8)),
        other("f_4", "Router settings", at(40, 9), pinned = true),
    )

    @Test
    fun drawer_others_light() = rule.shot("drawer_others_light", ThemeMode.LIGHT) {
        DrawerOpen(groupSessions(sessions, "", "apofis-1", today, utc, others = others, fallback = "Conversation"))
    }

    @Test
    fun drawer_others_dark() = rule.shot("drawer_others_dark", ThemeMode.DARK) {
        DrawerOpen(groupSessions(sessions, "", "apofis-1", today, utc, others = others, fallback = "Conversation"))
    }

    @Test
    fun drawer_search() = rule.shot("drawer_search", ThemeMode.LIGHT) { DrawerOpen(rows("plan"), query = "plan", hasArchived = false) }

    @Test
    fun drawer_empty() = rule.shot("drawer_empty", ThemeMode.LIGHT) { DrawerOpen(emptyList(), hasArchived = false) }

    @Test
    fun drawer_actions_sheet() = rule.windowShot("drawer_actions_sheet", hasText("Rename")) {
        DrawerOpen(rows())
        PromptHost(prompt(PromptKind.ACTIONS, error = ActionError.NETWORK), object : PromptActions {})
    }

    @Test
    fun drawer_delete_confirm() = rule.windowShot("drawer_delete_confirm", hasText("The chat will be deleted permanently from the server.")) {
        DrawerOpen(rows())
        PromptHost(prompt(PromptKind.DELETE, running = true), object : PromptActions {})
    }

    @Test
    fun archived_list() = rule.shot("archived_list", ThemeMode.LIGHT) {
        ArchivedScreen(
            listOf(
                DrawerRow.Chat("apofis-8", "Old apartment search", selected = false, running = false, needsInput = false),
                DrawerRow.Chat("apofis-9", "Conference talk outline", selected = false, running = false, needsInput = false),
                DrawerRow.Chat("apofis-10", "", selected = false, running = false, needsInput = false),
            ),
            object : DrawerActions {},
            onBack = {},
        )
    }

    @Test
    fun reader_light() = rule.shot("reader_light", ThemeMode.LIGHT) {
        OtherReaderScreen(
            ReaderUiState(
                "Backup notes",
                ReaderBody.Shown(
                    buildTranscript(
                        listOf(
                            MessageDto(1, "user", null, "Show the chart\n\n[Image attached at: /x/api_0123456789abcdef0123456789abcdef.jpg]\n[screenshot]", null, null, null, null, FIXED_NOW, null),
                            MessageDto(2, "assistant", null, "Saved it.\nMEDIA:/tmp/chart.png", null, null, null, null, FIXED_NOW, null),
                            MessageDto(3, "user", null, "Thanks", null, null, null, null, FIXED_NOW, null),
                            MessageDto(4, "assistant", null, "- first\n- second\n\nSee https://example.com/notes for more.", null, null, null, null, FIXED_NOW, null),
                        ),
                    ),
                    ReadTag(1, OtherLease(Any()), ReadLife()),
                ),
            ),
            {},
            {},
            zone = utc,
            today = FIXED_TODAY,
        )
    }
}
