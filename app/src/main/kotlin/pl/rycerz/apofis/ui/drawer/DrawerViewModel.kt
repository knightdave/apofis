package pl.rycerz.apofis.ui.drawer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pl.rycerz.apofis.Connected
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.SessionEntity
import pl.rycerz.apofis.sync.cleanTitle
import pl.rycerz.apofis.sync.isTemporaryKey
import pl.rycerz.apofis.sync.ListRead
import pl.rycerz.apofis.sync.OtherEntry
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.isProvisional
import pl.rycerz.apofis.sync.provisionalHolds
import pl.rycerz.apofis.sync.settleProvisional
import pl.rycerz.apofis.sync.tryHoldProvisional
import pl.rycerz.apofis.sync.newSessionId

/**
 * The one switch of the public entry. While false no production drawer shows another client's chat, current or
 * archived, so nothing in the app can open the reader. Only a change of this line turns it on.
 */
internal const val OTHERS_SHOWN = true

/** The default of [DrawerViewModel]'s `others`: no Others, and no host attached. */
private val NO_OTHERS: Flow<List<OtherEntry>> = flowOf(emptyList())

/**
 * The drawer AppNav builds for [conn]: the only production construction of the drawer and the only reader of the
 * switch. Closed, it is the base drawer: no Others, no admission host and no connectivity subscription.
 * [now] is the drawer's clock: production leaves it at its default; the route fixture passes a fixed one.
 */
internal fun productionDrawer(conn: Connected, lastChat: String?, onSelected: (String) -> Unit, online: Flow<Boolean>, fallbackTitle: () -> String, now: () -> Long = System::currentTimeMillis) =
    if (OTHERS_SHOWN) {
        DrawerViewModel(conn, lastChat, onSelected, now = now, others = conn.others.shown(online), fallbackTitle = fallbackTitle)
    } else {
        DrawerViewModel(conn, lastChat, onSelected, now = now)
    }

private const val REFRESH_INTERVAL_MS = 30_000L
private const val LEAVE_TIMEOUT_MS = 10_000L

enum class PromptKind { ACTIONS, RENAME, DELETE }

/** The bar's new-chat button: on a never-created empty chat it makes it temporary ([TEMPORARY_OFF]) or ordinary again. */
enum class NewChatState { NEW, TEMPORARY_OFF, TEMPORARY_ON }

/** The bar's button [state], computed for the chat [key]: a tap acts only on what it showed. */
data class NewChat(val key: String?, val state: NewChatState)

/** Why an action failed, shown (wrapping, never cut) in the sheet or dialog that started it. */
enum class ActionError { NETWORK, KEY_REJECTED, NOT_FOUND, CLOSED, FAILED }

/**
 * The one open long-press sheet or dialog, for the chat [key]. [token] is new each time a prompt opens: every command
 * and every late completion names it, so nothing acts on a prompt the user no longer sees. [running]: the dialog says a
 * reply is in progress and will be stopped. [other]: the sheet is for this read-only chat, and [key] is its list key.
 */
data class Prompt(
    val kind: PromptKind,
    val key: String,
    val title: String,
    val pinned: Boolean,
    val archived: Boolean,
    val running: Boolean,
    val token: Long,
    val error: ActionError? = null,
    val busy: Boolean = false,
    val gone: Boolean = false, // the chat is gone from this phone; kept only to show a running action's outcome
    val other: OtherRef? = null,
)

/** A run started after the delete dialog opened: the dialog now says so and needs confirming again. */
private class RunAppeared : Exception()

/** One value of Composer.protectedKeys, for the drawer's publisher. */
private class Held(val keys: Set<String>)

/**
 * The chat list and the open chat ([selected]). The open chat lives here so the drawer can reuse it for a new chat and
 * replace it when it is deleted, archived or gone after a refresh. New chat, selection and the actions that replace the
 * open chat run one at a time ([ops]). [lastChat] is the chat to restore; [onSelected] stores each new selection;
 * [reads]: the drawer's list reads, `ChatRepository.listReads` in production; a test passes a decorator that
 * delegates to it. [others]: other clients' chats to show, display only: the authority's `OtherIndex.shown(online)`, whose
 * collection attaches the admission host and feeds it connectivity, so none is shown offline; [fallbackTitle]: the
 * localized label an untitled one is searched by.
 */
class DrawerViewModel(
    private val connection: Connected,
    private val lastChat: String? = null,
    private val onSelected: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val reads: (Flow<Unit>, () -> Long) -> Flow<ListRead> = connection.repo::listReads,
    private val others: Flow<List<OtherEntry>> = NO_OTHERS,
    private val fallbackTitle: () -> String = { "" },
) : ViewModel(), DrawerActions, PromptActions {
    private val repo = connection.repo
    private val follower = connection.follower
    private val sendQueue = connection.sendQueue
    private val composer = connection.composer
    private val db = connection.db
    private val ops = Mutex()
    private val tokens = AtomicLong()
    private val inFlight = AtomicInteger()

    /** True when this drawer was given Others to show: its search field is then transient. */
    internal val othersEnabled: Boolean get() = others !== NO_OTHERS

    private val sessions = repo.sessions().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val archivedSessions = repo.sessions(archived = true).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Session key to the statuses of its active runs. */
    private val runs = db.activeRunDao().observeAll()
        .map { all -> all.groupBy({ it.sessionKey }, { it.status }) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val queryFlow = MutableStateFlow("")
    val query: StateFlow<String> = queryFlow.asStateFlow()

    private val selectedFlow = MutableStateFlow<String?>(null)
    val selected: StateFlow<String?> = selectedFlow.asStateFlow()

    private val loadFailedFlow = MutableStateFlow(false)

    /** No chat could be chosen at start; [retryLoad] tries again. */
    val loadFailed: StateFlow<Boolean> = loadFailedFlow.asStateFlow()

    private val refreshFailedFlow = MutableStateFlow(false)
    val refreshFailed: StateFlow<Boolean> = refreshFailedFlow.asStateFlow()

    /** A tap on the row of the chat already shown; [n] makes every tap a new value. */
    data class Reopen(val key: String, val n: Long)

    private val reopenedFlow = MutableStateFlow<Reopen?>(null)

    /** The chat on screen was opened again: it should run its "needs history?" check (see ChatViewModel.onOpened). */
    val reopened: StateFlow<Reopen?> = reopenedFlow.asStateFlow()

    private val promptFlow = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = promptFlow.asStateFlow()

    private val tick = MutableStateFlow(0) // bumped on open, so "Today" follows the date even without a data change

    /** Temporary chats whose leave is in flight: not listed and not selectable until it ends ([leaveIf]). */
    private val leavingFlow = MutableStateFlow<Set<String>>(emptySet())

    /**
     * What the drawer lists of the cache, one value: [rows] the listed chats of the newest list read, [placeholders]
     * the keys that read left out as blank (pristine in Room, nothing in the composer). Rows and prompts both follow it.
     */
    private data class Shown(val rows: List<SessionEntity> = emptyList(), val placeholders: Set<String> = emptySet())
    private val shownFlow = MutableStateFlow(Shown())

    /** Bumped to ask for one more list read: a chat just lost its last composer protection. */
    private val relist = MutableStateFlow(0L)

    /** Orders list reads against composer changes: taken before each read and at each loss. */
    private val stamps = AtomicLong()

    /** Completed by the publisher's first publication of a list read: [load] shows no restored or listed chat before it. */
    private val firstShown = CompletableDeferred<Unit>()

    // Other clients' chats for display only, as the authority publishes them (none offline); own rows never wait for them.
    private val othersShown = others.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val rows: StateFlow<List<DrawerRow>> = combine(shownFlow, runs, queryFlow, combine(selectedFlow, leavingFlow, ::Pair), combine(tick, othersShown, ::Pair)) { shown, r, q, (sel, leaving), (_, o) ->
        val zone = zone()
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        // Other clients' records join after every own filter (the placeholders, the leave filter); they never enter Shown.
        groupSessions(shown.rows.filter { it.key !in leaving }, q, sel, today, zone, o, fallbackTitle()).map { if (it is DrawerRow.Chat) it.withRuns(r[it.key]) else it }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Archived chats, most recently active first. */
    val archived: StateFlow<List<DrawerRow.Chat>> = combine(archivedSessions, runs, leavingFlow) { all, r, leaving ->
        all.filter { it.key !in leaving }.sortedByDescending { it.lastActiveAt ?: it.startedAt }
            .map { DrawerRow.Chat(it.key, it.title.orEmpty(), selected = false, running = false, needsInput = false).withRuns(r[it.key]) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Archived as shown: own archived chats and archived Others, most recently active first ([archived] stays own only). */
    val archivedRows: StateFlow<List<DrawerRow>> = combine(archivedSessions, runs, leavingFlow, othersShown) { all, r, leaving, o ->
        val own = all.filter { it.key !in leaving }.map { (it.lastActiveAt ?: it.startedAt) to DrawerRow.Chat(it.key, it.title.orEmpty(), selected = false, running = false, needsInput = false).withRuns(r[it.key]) }
        val other = o.filter { it.archived }.map { (it.lastActive ?: it.startedAt) to DrawerRow.Other(it.ref, it.label) }
        (own + other).sortedByDescending { it.first }.map { it.second }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Leaving the open chat deletes it ([leaveIf]): it is a temporary chat this phone made. True for one not read yet. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val leaveDeletes: StateFlow<Boolean> = selectedFlow.flatMapLatest { key ->
        if (key == null || !isTemporaryKey(key)) flowOf(false) else repo.session(key).map { it == null || it.madeHere() }.onStart { emit(true) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val newChatFlow = MutableStateFlow(NewChat(null, NewChatState.NEW))
    val newChatButton: StateFlow<NewChat> = newChatFlow.asStateFlow()

    private var lastRefresh: Long? = null
    private var refreshing = false

    init {
        load()
        // The one publisher of what the drawer lists and of the prompts that follow from it. A chat is left out only while
        // the newest list read says it is pristine and the composer holds nothing of it. One that just lost its last composer
        // protection stays listed until a list read that began after the loss decides: Stored.stored() can empty the field right
        // after its pending row commits, before an older read could show that row. Such a read is asked for at once.
        viewModelScope.launch {
            var read = ListRead(Long.MIN_VALUE, emptyList())
            var held = emptySet<String>()
            val lostAt = HashMap<String, Long>() // a chat's last protection lost at this stamp, while no read begun after it arrived
            merge(reads(relist.map { }) { stamps.incrementAndGet() }, composer.protectedKeys.map(::Held)).collect { e ->
                if (e is ListRead) {
                    read = e
                    lostAt.values.removeAll { it < e.stamp } // this read began after those losses: it decides them now
                } else {
                    val now = (e as Held).keys
                    val lost = held - now
                    if (lost.isNotEmpty()) {
                        val at = stamps.incrementAndGet()
                        val listedNow = shownFlow.value.rows.mapTo(HashSet()) { it.key }
                        lost.forEach { if (it in listedNow) lostAt[it] = at } // only a chat the last projection listed stays listed
                        relist.update { it + 1 } // a fresh read on every loss
                    }
                    held = now
                }
                val (listed, left) = read.rows.partition { !it.pristine || it.session.key in held || it.session.key in lostAt }
                val shown = Shown(listed.map { it.session }, left.mapTo(HashSet()) { it.session.key })
                shownFlow.value = shown
                if (e is ListRead) firstShown.complete(Unit) // the first ordinary authority snapshot exists
                // A prompt whose chat just became a placeholder: an idle one closes, a busy one keeps its outcome and offers
                // nothing more, as for a removed chat (the watcher below).
                promptFlow.update { p ->
                    when {
                        p == null || p.key !in shown.placeholders -> p
                        p.busy || p.error != null -> p.copy(gone = true)
                        else -> null
                    }
                }
            }
        }
        viewModelScope.launch { selectedFlow.filterNotNull().collect { if (connection.isOpen) onSelected(it) } }
        // The toggle applies only to a never-created empty chat (messages need no observer: such a chat is never synced).
        viewModelScope.launch {
            selectedFlow.collectLatest { key ->
                if (key == null) {
                    newChatFlow.value = NewChat(null, NewChatState.NEW)
                    return@collectLatest
                }
                combine(repo.session(key), db.pendingSendDao().observe(key), composer.state(key)) { s, pending, c ->
                    NewChat(
                        key,
                        when {
                            s == null || s.existsOnServer || s.createStarted || pending.isNotEmpty() || c.sending -> NewChatState.NEW
                            isTemporaryKey(key) -> NewChatState.TEMPORARY_ON
                            else -> NewChatState.TEMPORARY_OFF
                        },
                    )
                }.collect { newChatFlow.value = it }
            }
        }
        // A chat removed from this phone (a refresh, another screen) must not stay open. Every list Room delivers counts:
        // the sessions StateFlow swallows an empty list equal to its placeholder, which can be the removal itself.
        viewModelScope.launch { repo.sessions().collect { reconcile() } }
        // Nor may a prompt for it, whoever refreshed: it watches its own chat's row (gone: missing or hidden; an
        // archived chat is still here). An idle prompt closes; a busy one, or one showing a failure, stays to show its
        // outcome but offers nothing more. Scoped by token, so a newer prompt is never closed for an older one's chat.
        viewModelScope.launch {
            promptFlow.map { it?.let { p -> Triple(p.token, p.key, p.other) } }.distinctUntilChanged().collectLatest { subject ->
                val (token, key, other) = subject ?: return@collectLatest
                val gone = if (other != null) othersShown.map { shown -> shown.none { it.ref === other } } else repo.session(key).map { it == null || it.hidden }
                gone.collect {
                    if (it) {
                        promptFlow.update { p ->
                            when {
                                p?.token != token -> p
                                p.busy || p.error != null -> p.copy(gone = true)
                                else -> null
                            }
                        }
                    }
                }
            }
        }
    }

    fun retryLoad() = load()

    private fun load() {
        loadFailedFlow.value = false
        viewModelScope.launch {
            try {
                ops.withLock {
                    if (selectedFlow.value != null) return@withLock
                    val chosen = if (connection.fresh) null else lastChat?.takeIf { !isProvisional(it) && usable(it) && !isProvisional(it) } ?: newestHistory()
                    if (chosen == null) {
                        openBlank()
                    } else {
                        firstShown.await()
                        check(connection.isOpen) { "closed" }
                        selectedFlow.value = chosen
                    }
                    connection.fresh = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                loadFailedFlow.value = true
            }
        }
    }

    fun onQuery(q: String) {
        queryFlow.value = q
    }

    /** The drawer opened: refreshes the list at most every 30 s, or always while it is empty; a failure keeps it. */
    fun onOpen() {
        tick.update { it + 1 }
        val t = now()
        val last = lastRefresh
        if (refreshing || (sessions.value.isNotEmpty() && last != null && t - last < REFRESH_INTERVAL_MS)) return
        lastRefresh = t
        refreshing = true
        refreshJob = viewModelScope.launch {
            val failed = try {
                repo.refreshSessions(onCached = composer::retain) // idle drafts of chats gone from the phone are forgotten
                false
            } catch (e: CancellationException) {
                refreshing = false
                throw e
            } catch (_: Exception) {
                true
            }
            refreshing = false
            refreshFailedFlow.value = failed
            if (!failed) reconcile()
        }
    }

    /**
     * The one way a row opens a chat. A chat gone from this phone or hidden is ignored (a stale row), or replaced by a new
     * local chat when it is the one shown; a tap on the chat already shown asks it to check its history again.
     */
    override fun onSelect(key: String) {
        viewModelScope.launch {
            try {
                ops.withLock {
                    val usable = usable(key)
                    when {
                        isProvisional(key) -> Unit
                        !usable -> if (selectedFlow.value == key) openBlank()
                        selectedFlow.value == key -> reopenedFlow.value = Reopen(key, tokens.incrementAndGet())
                        else -> {
                            val previous = selectedFlow.value
                            selectedFlow.value = key
                            leaveIf(previous, key)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // closed by a server switch: this view model is about to go away
            }
        }
    }

    /**
     * A notification tap: under the same lock as every selection, selects and stores [key] only if the row is usable
     * and [current] (the tap still belongs to this live graph) holds, checked in the same step. True when it did.
     */
    suspend fun selectTapped(key: String, current: () -> Boolean): Boolean = try {
        ops.withLock {
            if (!usable(key) || isProvisional(key) || !connection.isOpen || !current()) return@withLock false
            val previous = selectedFlow.value
            if (previous == key) reopenedFlow.value = Reopen(key, tokens.incrementAndGet()) else selectedFlow.value = key
            leaveIf(previous, key)
            onSelected(key) // stored now, not later by the collector of a graph that may be closing
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false // closed by a server switch
    }

    /** A chat that can be shown: its row exists here, is not hidden and is not being left. */
    private suspend fun usable(key: String) = key !in leavingFlow.value && db.sessionDao().get(key)?.hidden == false

    /** A composer loss can hide a send that committed after the Room read began. */
    private suspend fun newestHistory(): String? {
        while (true) {
            val holds = provisionalHolds()
            val before = composer.protectionSnapshot()
            val rows = reads(emptyFlow()) { 0L }.first().rows
            val after = composer.protectionSnapshot()
            if (provisionalHolds().generation != holds.generation) continue
            if (before.lastLoss !== after.lastLoss && rows.any { it.pristine && it.session.key !in after.keys }) continue
            return rows.filter {
                (!it.pristine || it.session.key in after.keys) && !isProvisional(it.session.key) && it.session.key !in leavingFlow.value
            }.maxByOrNull { it.session.lastActiveAt ?: it.session.startedAt }?.session?.key
        }
    }

    /** Opens the newest eligible blank or creates one. */
    suspend fun onNewChat(): String = ops.withLock {
        val previous = selectedFlow.value
        openBlank().also { leaveIf(previous, it) }
    }

    /**
     * The bar's toggle, for what the button showed ([shown]): the open never-created empty chat under a new key,
     * temporary or ordinary again, its draft moved with it. Dropped when [shown] is no longer the button's state for the
     * open chat. The row is replaced first, with the draft still under the old key, so text typed while that waits stays;
     * once replaced, the outcome is completed even if the caller is cancelled. The new key, or null when nothing changed.
     */
    suspend fun toggleTemporary(shown: NewChat): String? = ops.withLock {
        val old = selectedFlow.value
        if (old == null || shown.state == NewChatState.NEW || shown.key != old || newChatFlow.value != shown || composer.current(old).sending) {
            return@withLock null
        }
        withContext(NonCancellable) {
            val new = newSessionId(temporary = !isTemporaryKey(old))
            if (!repo.replaceEmptyLocal(old, new)) return@withContext null
            // A send claimed before the replacement fails on the missing row; its text then moves as the unsent entry.
            // Waits for this chat's own send only, never for other chats' deliveries.
            while (!composer.move(old, new)) composer.state(old).first { !it.sending }
            selectedFlow.value = new
            new
        }
    }

    /**
     * Opens a fresh ordinary chat while [selected] is still the open chat, and only if [claim] holds, checked with no
     * suspension before the selection changes; a lost claim leaves no row behind. Runs [fill] on the new chat, then
     * leaves [selected] ([leaveIf]), also when cancelled. The new key, or null when nothing changed.
     */
    suspend fun openFreshChatIf(selected: String, claim: () -> Boolean, fill: suspend (newKey: String) -> Unit): String? = ops.withLock {
        if (selectedFlow.value != selected) return@withLock null
        val k = newSessionId()
        // Before the insert: no drawer of this cache opens k until this step is decided. Refused: another step owns k;
        // nothing is inserted, claimed, filled, compensated or released.
        if (!tryHoldProvisional(k)) return@withLock null
        try {
            // Not cancellable from the insert to the claim's outcome: a fresh row is either claimed and selected or removed.
            val claimed = withContext(NonCancellable) {
                try {
                    repo.createLocalSession(k)
                } catch (_: Exception) {
                    return@withContext false // closed by a server switch
                }
                if (!claim()) {
                    try {
                        db.sessionDao().delete(k) // the DAO: it works while the repository is closed
                    } catch (_: Exception) {
                        // Kept: pristine and unlisted, reusable once settled; never deleted later (no retry against a reused key).
                    }
                    return@withContext false
                }
                selectedFlow.value = k
                true
            }
            if (!claimed) return@withLock null
            val leave = leaveIf(selected, k, startNow = false) // set aside now, with the selection; deleted after fill
            try {
                fill(k)
            } finally {
                leave?.start()
            }
            k
        } finally {
            settleProvisional(k) // this step's own hold, on every outcome: filled, failed, cancelled, lost, compensated or not
        }
    }

    /**
     * New chat. With [shown] (the bar's button), a toggle state toggles the open chat instead, and [onToggled] runs once
     * when that changed the key; a stale toggle does nothing. Without it (the drawer's row, /new), always a new chat. A
     * failure leaves the open chat as it is.
     */
    fun newChat(shown: NewChat? = null, onToggled: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                if (shown == null || shown.state == NewChatState.NEW) onNewChat() else if (toggleTemporary(shown) != null) onToggled()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // closed by a server switch, or the database refused: nothing changed
            }
        }
    }

    // ---- prompts ----

    override fun onLongPress(key: String) {
        open(PromptKind.ACTIONS, key)
    }

    override fun onRenameRequest(key: String) {
        open(PromptKind.RENAME, key)
    }

    override fun onDeleteRequest(key: String) {
        open(PromptKind.DELETE, key)
    }

    /** An accessibility action: opens the chat's action sheet and pins from it, so an error shows there. */
    override fun onPin(key: String, pinned: Boolean) {
        open(PromptKind.ACTIONS, key)?.let { pin(it, pinned) }
    }

    /** Like [onPin], for Archive and Unarchive. */
    override fun onArchive(key: String, archived: Boolean) {
        open(PromptKind.ACTIONS, key)?.let { archive(it, archived) }
    }

    override fun onOtherLongPress(ref: OtherRef) {
        promptOther(ref)
    }

    /** Like [onArchive], for a read-only chat. */
    override fun onArchiveOther(ref: OtherRef, archived: Boolean) {
        promptOther(ref)?.let { archive(it, archived) }
    }

    override fun openRename(token: Long) = reopen(token, PromptKind.RENAME)

    override fun openDelete(token: Long) = reopen(token, PromptKind.DELETE)

    override fun dismiss(token: Long) {
        promptFlow.update { if (it?.token == token && !it.busy) null else it }
    }

    override fun confirmRename(token: Long, title: String) {
        val clean = cleanTitle(title) ?: return
        act(token, PromptKind.RENAME) { repo.rename(it.key, clean) }
    }

    override fun pin(token: Long, pinned: Boolean) = act(token, PromptKind.ACTIONS) { repo.setPinned(it.key, pinned) }

    override fun archive(token: Long, archived: Boolean) = act(token, PromptKind.ACTIONS) { p ->
        if (p.other != null) connection.archiveOther(p.other, archived)
        else ops.withLock {
            repo.setArchived(p.key, archived)
            if (archived && selectedFlow.value == p.key) openBlank() // its draft stays for when it is unarchived
        }
    }

    /**
     * Deletes the chat of the open delete dialog [token]. A chat that was never sent to the server needs no request and
     * waits for none ([deleteNeverSent]): it is gone at once, replaced when it is the open chat. Every other chat goes
     * the server-first way ([deleteChat]): first the chat stops starting runs (queued sends wait), then its active runs
     * are read again: one the dialog did not mention turns the dialog into a new prompt that says so and needs its own
     * confirmation; otherwise every run is stopped, then DELETE is sent. If any step fails, the chat can send again and
     * what waited goes out.
     */
    override fun confirmDelete(token: Long) = act(token, PromptKind.DELETE) { p ->
        ops.withLock {
            if (p.key in leavingFlow.value) throw IllegalArgumentException("being left") // its leave owns the Delete
            if (deleteNeverSent(p.key)) return@withLock
            deleteChat(p.key, p.running)
            if (selectedFlow.value == p.key) openBlank()
        }
    }

    /**
     * [ChatRepository.deleteNeverSent] for the chat [key], with a fresh ordinary chat in its place when [key] is the
     * open chat. From the transaction that deletes to the published selection and the removed composer entry nothing
     * suspends, and it runs once started even if the action is cancelled: the open chat is never left one that is gone
     * (a cancelled caller finds the replacement selected and its composer ready). True when the chat was never sent and
     * is deleted; false, nothing changed, when it is not such a chat.
     */
    private suspend fun deleteNeverSent(key: String): Boolean = withContext(NonCancellable) {
        if (selectedFlow.value == key) {
            val destination = repo.deleteNeverSentAndLand(key) { composer.isProtected(it) || it in leavingFlow.value }
                ?: return@withContext false
            if (connection.isOpen) selectedFlow.value = destination
        } else if (!repo.deleteNeverSent(key)) return@withContext false
        composer.remove(key)
        true
    }

    /**
     * The drawer's Delete of [key], for [confirmDelete] and a leave: a run [runsMentioned] did not cover throws
     * [RunAppeared]. When [leaving], it waits after the stop until the stored runs of the chat are gone (the follower
     * removes each when it ends), so the DELETE does not meet the running turn, and gives up [LEAVE_TIMEOUT_MS] after the
     * delete mark was taken: the wait for the mark, behind another chat's request, does not count.
     */
    private suspend fun deleteChat(key: String, runsMentioned: Boolean, leaving: Boolean = false) {
        repo.beginDelete(key)
        var deleted = false
        suspend fun delete() {
            if (db.activeRunDao().allForSession(key).isNotEmpty()) {
                if (!runsMentioned) throw RunAppeared()
                follower.stopAll(key)
            }
            if (leaving) db.activeRunDao().observeAll().first { rows -> rows.none { it.sessionKey == key } }
            repo.delete(key)
            deleted = true
            composer.remove(key)
        }
        try {
            if (leaving) withTimeoutOrNull(LEAVE_TIMEOUT_MS) { delete() } else delete()
        } finally {
            // Even when cancelled while waiting for the lock: a mark left behind would block the chat until restart.
            withContext(NonCancellable) { repo.endDelete(key) }
            if (!deleted) connection.launch { sendQueue.drain() }
        }
    }

    /**
     * Leaving the temporary chat [previous] for [newKey] deletes it: once, without a dialog, in a job of its own that
     * holds no selection lock (the next selection never waits for it, a cancelled caller does not stop it). One that was
     * never sent goes at once, on this phone alone; any other with [deleteChat]'s time limit. If that fails the chat
     * stays, listed as it is no longer open, and [newKey] gets a note. One this phone did not make (another phone's, or a
     * client that chose such an id) is a chat like any other: leaving it deletes nothing.
     */
    private fun leaveIf(previous: String?, newKey: String, startNow: Boolean = true): Job? {
        if (previous == null || previous == newKey || !isTemporaryKey(previous)) return null
        leavingFlow.update { it + previous } // before anything suspends: from now on it cannot be listed or reopened
        return viewModelScope.launch(start = if (startNow) CoroutineStart.DEFAULT else CoroutineStart.LAZY) {
            var madeHere = true
            try {
                val row = db.sessionDao().get(previous)
                madeHere = row == null || row.madeHere()
                if (row != null && madeHere && !deleteNeverSent(previous)) deleteChat(previous, runsMentioned = true, leaving = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // kept: the note below says so
            }
            // The row decides, not the timeout: a Delete that committed while its cleanup overran sets no note. Nothing is
            // written into a chat that is gone, or for a closed connection (its composer is the next one's): the open flag
            // is read last, with nothing suspending before the write. A read that fails sets nothing (a database closed by
            // a switch): eligibility could not be established.
            try {
                if (madeHere && db.sessionDao().get(previous) != null && db.sessionDao().get(newKey) != null && connection.isOpen) {
                    composer.setNote(newKey, ComposerNote(NoteKind.TEMPORARY_NOT_DELETED))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // no note
            }
        }.also { job -> job.invokeOnCompletion { leavingFlow.update { it - previous } } }
    }

    /** For tests: actions started and not yet applied. */
    internal fun busyActions(): Int = inFlight.get()

    /** For tests: the selection lock is held now (a reconcile across its Room read, or a call that has taken it). */
    internal val selectionLockHeld: Boolean get() = ops.isLocked

    /** For tests: returns once no leave is in flight, so after each one's note decision (the set empties on completion). */
    internal suspend fun leavesEnded() {
        leavingFlow.first { it.isEmpty() }
    }

    /** For tests: the last drawer refresh, to join. */
    internal var refreshJob: Job? = null
        private set

    /** Under [ops]: a new local chat, opened. */
    private suspend fun openBlank(): String =
        repo.reuseOrCreate { composer.isProtected(it) || it in leavingFlow.value }.also {
            check(connection.isOpen) { "closed" }
            selectedFlow.value = it
        }

    /** The open chat is gone from this phone (not merely archived): a new local chat replaces it. */
    private suspend fun reconcile() {
        try {
            ops.withLock {
                val current = selectedFlow.value ?: return@withLock
                if (!usable(current)) openBlank()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // closed by a server switch: this view model is about to go away
        }
    }

    private fun open(kind: PromptKind, key: String): Long? {
        val prompt = promptFor(kind, key) ?: return null
        promptFlow.value = prompt
        return prompt.token
    }

    /** Opens the sheet of the read-only chat [ref] while it is listed. */
    private fun promptOther(ref: OtherRef): Long? {
        val o = othersShown.value.firstOrNull { it.ref === ref } ?: return null
        val token = tokens.incrementAndGet()
        promptFlow.value = Prompt(PromptKind.ACTIONS, ref.key, o.label.ifEmpty(fallbackTitle), o.pinned, o.archived, running = false, token = token, other = ref)
        return token
    }

    /** From the sheet to a dialog for the same chat, as a new prompt. */
    private fun reopen(token: Long, kind: PromptKind) {
        promptFlow.update { p -> if (p?.token == token && !p.busy && !p.gone) promptFor(kind, p.key) ?: p.takeIf { it.key !in shownFlow.value.placeholders } else p }
    }

    /**
     * The row a prompt or an action may name: a listed own row of the newest unsearched publication ([Shown.rows]) or
     * an archived, non-hidden row ([archivedSessions] holds only those); null for a chat being left, a placeholder, or a
     * row the publisher has not listed yet. Unknown refuses: never a raw ordinary row.
     */
    private fun subject(key: String): SessionEntity? {
        val shown = shownFlow.value
        if (key in leavingFlow.value || key in shown.placeholders) return null
        return shown.rows.firstOrNull { it.key == key } ?: archivedSessions.value.firstOrNull { it.key == key }
    }

    private fun promptFor(kind: PromptKind, key: String): Prompt? {
        if (isProvisional(key)) return null
        val s = subject(key) ?: return null
        return Prompt(kind, key, s.title.orEmpty(), s.pinned, s.archived, running = runs.value[key] != null, token = tokens.incrementAndGet())
    }

    /**
     * Runs [block] for the open prompt [token] of [kind]; nothing happens when another prompt (or none) is open or it
     * is already busy. The outcome is applied only while that prompt is still the open one: success closes it, a
     * failure shows in it. A Delete whose chat is being left is refused in the same step: [ActionError.FAILED] shows in
     * the dialog and nothing is started, because its leave owns the Delete. Every other action needs
     * the prompt's chat to be its current subject ([subject]). The action is retired when its job ends, in every way it
     * can end: one cancelled before its body starts, while it waits or while it runs releases the busy state of its own
     * prompt and of nothing else, once (a prompt whose chat is gone meanwhile closes: nothing is left to show); that
     * prompt then stays open and idle (it can be dismissed, or confirmed again), or its watcher closes it when the chat
     * goes.
     */
    private fun act(token: Long, kind: PromptKind, block: suspend (Prompt) -> Unit) {
        var started: Prompt? = null
        promptFlow.update { p ->
            started = null // a retried evaluation never carries a started action over from a failed compare-and-set
            if (p == null || p.token != token || p.kind != kind || p.busy || p.gone) p
            else when {
                kind == PromptKind.DELETE && p.key in leavingFlow.value -> p.copy(error = ActionError.FAILED) // its leave owns the Delete
                (if (p.other != null) othersShown.value.any { it.ref === p.other } else subject(p.key) != null) -> p.copy(busy = true, error = null).also { started = it }
                else -> p
            }
        }
        val prompt = started ?: return
        inFlight.incrementAndGet()
        // Lazy, so that the retirement stands before the job can end in any way.
        val action = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var error: ActionError? = null
            var runAppeared = false
            try {
                block(prompt)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RunAppeared) {
                runAppeared = true
            } catch (e: Exception) {
                error = e.toActionError()
            }
            val outcome = { p: Prompt ->
                when {
                    runAppeared -> p.copy(busy = false, running = true, token = tokens.incrementAndGet())
                    error != null -> p.copy(busy = false, error = error)
                    else -> null
                }
            }
            promptFlow.update { if (it?.token == token) outcome(it) else it }
        }
        action.invokeOnCompletion { cause ->
            // An action that ended without an outcome (cancelled before it started, while it waited or while it ran)
            // leaves its prompt idle, or closes it when the chat went meanwhile: nothing is left to show.
            if (cause != null) promptFlow.update { p -> if (p?.token != token) p else if (p.gone) null else p.copy(busy = false) }
            inFlight.decrementAndGet()
        }
        action.start()
    }
}

/** This phone started the chat: it asked the server to create it, or has not yet. */
private fun SessionEntity.madeHere() = createStarted || !existsOnServer

private fun Exception.toActionError() = when (this) {
    is ApiError.Network -> ActionError.NETWORK
    ApiError.Unauthorized -> ActionError.KEY_REJECTED
    ApiError.NotFound -> ActionError.NOT_FOUND
    is ApiError -> ActionError.FAILED
    is IllegalStateException -> ActionError.CLOSED
    else -> ActionError.FAILED
}

private fun DrawerRow.Chat.withRuns(statuses: List<String>?): DrawerRow.Chat {
    if (statuses.isNullOrEmpty()) return this
    val asking = "waiting_for_approval" in statuses
    return copy(running = !asking, needsInput = asking)
}
