package pl.rycerz.apofis.ui.drawer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
import pl.rycerz.apofis.sync.newSessionId

private const val REFRESH_INTERVAL_MS = 30_000L
private const val LEAVE_TIMEOUT_MS = 10_000L

enum class PromptKind { ACTIONS, RENAME, DELETE }

/** The bar's new-chat button: on a never-created empty chat it makes it temporary ([TEMPORARY_OFF]) or ordinary again. */
enum class NewChatState { NEW, TEMPORARY_OFF, TEMPORARY_ON }

/** Why an action failed, shown (wrapping, never cut) in the sheet or dialog that started it. */
enum class ActionError { NETWORK, KEY_REJECTED, NOT_FOUND, CLOSED, FAILED }

/**
 * The one open long-press sheet or dialog, for the chat [key]. It is a modal window and a busy one cannot be dismissed, so
 * an action's outcome is always for the prompt on screen. [running]: a reply is in progress and Delete stops it.
 */
data class Prompt(
    val kind: PromptKind,
    val key: String,
    val title: String,
    val pinned: Boolean,
    val archived: Boolean,
    val running: Boolean,
    val error: ActionError? = null,
    val busy: Boolean = false,
    val readOnly: Boolean = false,
)

/**
 * The chat list and the open chat ([selected]). The open chat lives here so the drawer can reuse it for a new chat and
 * replace it when it is deleted, archived or gone after a refresh. New chat, selection and the actions that replace the
 * open chat run one at a time ([ops]). [lastChat] is the chat to restore; [onSelected] stores each new selection.
 */
class DrawerViewModel(
    private val connection: Connected,
    private val lastChat: String? = null,
    private val onSelected: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : ViewModel(), DrawerActions, PromptActions {
    private val repo = connection.repo
    private val follower = connection.follower
    private val sendQueue = connection.sendQueue
    private val composer = connection.composer
    private val db = connection.db
    private val ops = Mutex()

    /** What the drawer lists of the cache: a blank chat is left out until the composer holds something of it. Null until read. */
    private val listed: StateFlow<List<SessionEntity>?> = combine(repo.listing(), composer.protectedKeys) { rows, held ->
        rows.filter { !it.pristine || it.session.key in held }.map { it.session }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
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
    val prompt: StateFlow<Prompt?> = combine(promptFlow, runs) { p, r -> p?.copy(running = r[p.key] != null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val tick = MutableStateFlow(0) // bumped on open, so "Today" follows the date even without a data change

    /** Temporary chats whose leave is in flight: not listed and not selectable until it ends ([leaveIf]). */
    private val leavingFlow = MutableStateFlow<Set<String>>(emptySet())

    val rows: StateFlow<List<DrawerRow>> = combine(listed, runs, queryFlow, combine(selectedFlow, leavingFlow, ::Pair), tick) { all, r, q, (sel, leaving), _ ->
        val zone = zone()
        val today = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        groupSessions(all.orEmpty().filter { it.key !in leaving }, q, sel, today, zone).map { if (it is DrawerRow.Chat) it.withRuns(r[it.key]) else it }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Archived chats, most recently active first. */
    val archived: StateFlow<List<DrawerRow.Chat>> = combine(archivedSessions, runs, leavingFlow) { all, r, leaving ->
        all.filter { it.key !in leaving }.sortedByDescending { it.lastActiveAt ?: it.startedAt }.map { it.toRow().withRuns(r[it.key]) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Leaving the open chat deletes it ([leaveIf]): it is a temporary chat this phone made. True for one not read yet. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val leaveDeletes: StateFlow<Boolean> = selectedFlow.flatMapLatest { key ->
        if (key == null || !isTemporaryKey(key)) flowOf(false) else repo.session(key).map { it == null || it.madeHere() }.onStart { emit(true) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The bar's new-chat button for the open chat; New chat until that chat's state is known. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val newChatButton: StateFlow<NewChatState> = selectedFlow.flatMapLatest { key ->
        // The toggle applies only to a never-created empty chat (messages need no observer: such a chat is never synced).
        if (key == null) flowOf(NewChatState.NEW) else combine(repo.session(key), db.pendingSendDao().observe(key), composer.state(key)) { s, pending, c ->
            when {
                s == null || s.existsOnServer || s.createStarted || pending.isNotEmpty() || c.sending -> NewChatState.NEW
                isTemporaryKey(key) -> NewChatState.TEMPORARY_ON
                else -> NewChatState.TEMPORARY_OFF
            }
        }.onStart { emit(NewChatState.NEW) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NewChatState.NEW)

    private var lastRefresh: Long? = null
    private var refreshing = false

    init {
        load()
        viewModelScope.launch { selectedFlow.filterNotNull().collect { if (connection.isOpen) onSelected(it) } }
        // A chat removed from this phone (a refresh, another screen) must not stay open. Every list Room delivers counts:
        // a StateFlow would swallow an empty list equal to its first value, which can be the removal itself.
        viewModelScope.launch { repo.sessions().collect { reconcile() } }
        // Nor may a sheet or dialog for it, whoever removed the chat or emptied it; one that is busy or shows a failure
        // stays, to show its outcome.
        viewModelScope.launch {
            combine(listed.filterNotNull(), archivedSessions, promptFlow) { here, archived, p ->
                p?.takeIf { !it.busy && it.error == null && (here + archived).none { s -> s.key == it.key } }
            }.collect { gone -> if (gone != null) promptFlow.compareAndSet(gone, null) }
        }
    }

    fun retryLoad() = load()

    private fun load() {
        loadFailedFlow.value = false
        viewModelScope.launch {
            try {
                ops.withLock {
                    if (selectedFlow.value != null) return@withLock
                    val chosen = if (connection.fresh) null else lastChat?.takeIf { usable(it) } ?: newestHistory()
                    if (chosen == null) {
                        openBlank()
                    } else {
                        listed.first { it != null } // [readOnly] must know the chat before its screen is made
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
        if (refreshing || (!listed.value.isNullOrEmpty() && last != null && t - last < REFRESH_INTERVAL_MS)) return
        lastRefresh = t
        refreshing = true
        refreshJob = viewModelScope.launch {
            val failed = try {
                repo.refreshSessions()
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
                        !usable -> if (selectedFlow.value == key) openBlank()
                        selectedFlow.value == key -> reopen(key)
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
            if (!usable(key) || !connection.isOpen || !current()) return@withLock false
            val previous = selectedFlow.value
            if (previous == key) reopen(key) else selectedFlow.value = key
            leaveIf(previous, key)
            onSelected(key) // stored now, not later by the collector of a graph that may be closing
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false // closed by a server switch
    }

    private fun reopen(key: String) {
        reopenedFlow.value = Reopen(key, (reopenedFlow.value?.n ?: 0) + 1)
    }

    /** Known at once for a listed chat, so that its screen never shows a message field for a moment. */
    fun readOnly(key: String): Boolean = subject(key)?.readOnly == true

    /** A chat that can be shown: its row exists here, is not hidden and is not being left. */
    private suspend fun usable(key: String) = key !in leavingFlow.value && db.sessionDao().get(key)?.hidden == false

    /**
     * The newest chat to go on with, so none that is read only. The composer is read first: a chat whose send is being
     * stored is then in it or in the list.
     */
    private suspend fun newestHistory(): String? {
        val held = composer.protectedKeys.first()
        return repo.listing().first().filter {
            !it.session.readOnly && (!it.pristine || it.session.key in held) && it.session.key !in leavingFlow.value
        }.maxByOrNull { it.session.lastActiveAt ?: it.session.startedAt }?.session?.key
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
    suspend fun toggleTemporary(shown: NewChatState): String? = ops.withLock {
        val old = selectedFlow.value
        if (old == null || shown == NewChatState.NEW || newChatButton.value != shown || composer.current(old).sending) {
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
     * A chat for a share: a blank one, filled by [fill] and opened in place of [selected], only while [selected] is still
     * open and [claim] holds. Nothing suspends from the claim on, so no draft is left half filled. The new key, or null.
     */
    suspend fun openFreshChatIf(selected: String, claim: () -> Boolean, fill: (newKey: String) -> Unit): String? = ops.withLock {
        if (selectedFlow.value != selected) return@withLock null
        val key = try {
            repo.reuseOrCreate(::taken)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock null // closed by a server switch
        }
        if (!connection.isOpen || !claim()) return@withLock null
        selectedFlow.value = key
        fill(key)
        leaveIf(selected, key)
        key
    }

    /**
     * New chat. With [shown] (the bar's button), a toggle state toggles the open chat instead, and [onToggled] runs once
     * when that changed the key; a stale toggle does nothing. Without it (the drawer's row, /new), always a new chat. A
     * failure leaves the open chat as it is.
     */
    fun newChat(shown: NewChatState? = null, onToggled: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                if (shown == null || shown == NewChatState.NEW) onNewChat() else if (toggleTemporary(shown) != null) onToggled()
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
        if (open(PromptKind.ACTIONS, key)) pin(pinned)
    }

    /** Like [onPin], for Archive and Unarchive. */
    override fun onArchive(key: String, archived: Boolean) {
        if (open(PromptKind.ACTIONS, key)) archive(archived)
    }

    // From the sheet to a dialog for the same chat.
    override fun openRename() {
        promptFlow.value?.let { open(PromptKind.RENAME, it.key) }
    }

    override fun openDelete() {
        promptFlow.value?.let { open(PromptKind.DELETE, it.key) }
    }

    override fun dismiss() {
        if (promptFlow.value?.busy == false) promptFlow.value = null
    }

    override fun confirmRename(title: String) {
        val clean = cleanTitle(title) ?: return
        act(PromptKind.RENAME) { repo.rename(it.key, clean) }
    }

    override fun pin(pinned: Boolean) = act(PromptKind.ACTIONS) { repo.setPinned(it.key, pinned) }

    override fun archive(archived: Boolean) = act(PromptKind.ACTIONS) { p ->
        ops.withLock {
            repo.setArchived(p.key, archived)
            if (archived && selectedFlow.value == p.key) openBlank() // its draft stays for when it is unarchived
        }
    }

    /**
     * Deletes the chat of the open delete dialog. A chat that was never sent to the server needs no request and waits for
     * none (`ChatRepository.deleteNeverSent`). Every other chat goes the server-first way ([deleteChat]): the chat stops
     * starting runs (queued sends wait), every active run is stopped, then DELETE is sent. If a step fails, the chat can
     * send again and what waited goes out.
     */
    override fun confirmDelete() = act(PromptKind.DELETE) { p ->
        ops.withLock {
            if (p.key in leavingFlow.value) throw IllegalArgumentException("being left") // its leave owns the Delete
            if (repo.deleteNeverSent(p.key)) composer.remove(p.key) else deleteChat(p.key)
            if (selectedFlow.value == p.key) openBlank()
        }
    }

    /**
     * The drawer's Delete of [key], for [confirmDelete] and a leave; true once it is deleted. When [leaving], it waits
     * after the stop until the stored runs of the chat are gone (the follower removes each when it ends), so the DELETE
     * does not meet the running turn, and gives up [LEAVE_TIMEOUT_MS] after the delete mark was taken: the wait for the
     * mark, behind another chat's request, does not count.
     */
    private suspend fun deleteChat(key: String, leaving: Boolean = false): Boolean {
        repo.beginDelete(key)
        var deleted = false
        suspend fun delete() {
            if (db.activeRunDao().allForSession(key).isNotEmpty()) follower.stopAll(key)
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
        return deleted
    }

    /**
     * Leaving the temporary chat [previous] for [newKey] deletes it: once, without a dialog, in a job of its own that
     * holds no selection lock (the next selection never waits for it, a cancelled caller does not stop it). One that was
     * never sent goes at once, on this phone alone; any other with [deleteChat]'s time limit. If that fails the chat
     * stays, listed as it is no longer open, and [newKey] gets a note. One this phone did not make (another phone's, or a
     * client that chose such an id) is a chat like any other: leaving it deletes nothing.
     */
    private fun leaveIf(previous: String?, newKey: String) {
        if (previous == null || previous == newKey || !isTemporaryKey(previous)) return
        leavingFlow.update { it + previous } // before anything suspends: from now on it cannot be listed or reopened
        viewModelScope.launch {
            val kept = try {
                val row = db.sessionDao().get(previous)
                when {
                    row == null || !row.madeHere() -> false
                    repo.deleteNeverSent(previous) -> false.also { composer.remove(previous) }
                    else -> !deleteChat(previous, leaving = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            // Nothing is written for a closed connection: its composer is the next one's.
            if (kept && connection.isOpen) composer.setNote(newKey, ComposerNote(NoteKind.TEMPORARY_NOT_DELETED))
        }.invokeOnCompletion { leavingFlow.update { it - previous } }
    }

    /** For tests: returns once no leave is in flight, so after each one's note decision (the set empties on completion). */
    internal suspend fun leavesEnded() {
        leavingFlow.first { it.isEmpty() }
    }

    /** For tests: the last drawer refresh, to join. */
    internal var refreshJob: Job? = null
        private set

    /** Under [ops]: a new local chat, opened. */
    private suspend fun openBlank(): String =
        repo.reuseOrCreate(::taken).also {
            check(connection.isOpen) { "closed" }
            composer.setNote(it, null) // a reused one may still show what went wrong in it before
            selectedFlow.value = it
        }

    /** No blank chat to reuse: the composer holds something of it, or it is being left. */
    private fun taken(key: String) = composer.isProtected(key) || key in leavingFlow.value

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

    /** Opens a prompt for a chat the drawer or the archive lists, unless one is busy. True when it did. */
    private fun open(kind: PromptKind, key: String): Boolean {
        if (promptFlow.value?.busy == true) return false
        val s = subject(key) ?: return false
        promptFlow.value = Prompt(kind, key, s.title.orEmpty(), s.pinned, s.archived, running = runs.value[key] != null, readOnly = s.readOnly)
        return true
    }

    /** The listed or archived row of [key]; null for one being left. */
    private fun subject(key: String): SessionEntity? =
        if (key in leavingFlow.value) null else listed.value?.firstOrNull { it.key == key } ?: archivedSessions.value.firstOrNull { it.key == key }

    /** Runs [block] for the open, idle prompt of [kind]: success closes it, a failure shows in it. */
    private fun act(kind: PromptKind, block: suspend (Prompt) -> Unit) {
        val prompt = promptFlow.value?.takeIf { it.kind == kind && !it.busy } ?: return
        promptFlow.value = prompt.copy(busy = true, error = null)
        viewModelScope.launch {
            promptFlow.value = try {
                block(prompt)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                prompt.copy(error = e.toActionError())
            }
        }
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
