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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import pl.rycerz.apofis.chat.Answer
import android.app.Application
import androidx.test.core.app.ApplicationProvider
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

    /** The clarify card with [choices]. */
    private fun clarifyState(choices: List<String>) = chat(
        listOf(question), StatusLine.WORKING, ComposerMode.ANSWER,
        live = live(pending = PendingControl("clarify", "q_a", 3, null, "Which folder should I clean up first?", choices)),
    ).copy(answer = Answer("run_1", "q_a", 3, ""))

    // Three lines fit; the second label is cut at three lines with an ellipsis.
    private val THREE_LINES = "Move the old phone backups from the Downloads folder into the archive on the external drive, then"
    private val CUT = "Move the old phone backups from the Downloads folder into the archive on the external drive, then remove the duplicate copies that are more than one year old"

    @Test
    fun chat_clarify_choices_dark() = chatShot("chat_clarify_choices_dark", clarifyState(listOf(THREE_LINES, CUT)), ThemeMode.DARK)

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
