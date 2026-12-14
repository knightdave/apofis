package xyz.rycerz.apofis.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.MessageDto
import xyz.rycerz.apofis.chat.ChatItem
import xyz.rycerz.apofis.chat.buildTranscript
import xyz.rycerz.apofis.sync.OtherAdmission
import xyz.rycerz.apofis.sync.OtherLease
import xyz.rycerz.apofis.sync.OtherReadChanged
import xyz.rycerz.apofis.sync.OtherReadSource
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.READ_BUDGET_BYTES
import xyz.rycerz.apofis.sync.READ_MAX_PAGES
import xyz.rycerz.apofis.sync.READ_PAGE
import xyz.rycerz.apofis.sync.ReadPage

enum class ReadFailure { UNREACHABLE, KEY_REJECTED, SERVER, GONE, CHANGED }

/** One page lifetime: ended synchronously by whatever closes the page, before its composition is disposed. */
class ReadLife {
    private val open = AtomicBoolean(true)
    val isOpen: Boolean get() = open.get()
    fun end() = open.set(false)
}

/** What a shown body is bound to: its attempt, its lease and its page lifetime. */
class ReadTag internal constructor(val attempt: Long, internal val lease: OtherLease, internal val life: ReadLife) {
    /** Still the live offer and the open page; the view model compares the attempt as well, at the write. */
    val live: Boolean get() = !lease.retired && life.isOpen
}

/** The reader body. [Shown] compares by identity: a long transcript is never compared item by item. */
sealed interface ReaderBody {
    data object Loading : ReaderBody
    /** Connectivity was lost while the page was open: the transcript is dropped and its lease retired; no Retry. */
    data object Offline : ReaderBody
    data object TooLarge : ReaderBody
    data class Failed(val reason: ReadFailure) : ReaderBody
    /** The offer was withdrawn (omitted, disputed, claimed by an own row, a failed or closed admission): blank, no Retry. */
    data object Withdrawn : ReaderBody
    class Shown(val items: List<ChatItem>, val tag: ReadTag) : ReaderBody
}

/** The page: [title] is the admitted entry's label; "" for the neutral fallback, and always "" once withdrawn or offline. */
data class ReaderUiState(val title: String, val body: ReaderBody)

/**
 * The whole read of [ref] under [tag]: a current decision before and after every page and
 * after mapping, at most [READ_MAX_PAGES] pages of [READ_PAGE] rows, success only on a short page, every page's bytes counted
 * against [budget]; then the complete rows mapped on [mapping] by buildTranscript (no bindings, cuts, pending rows, outcomes
 * or live state), refused when two items share a key (counted on [mapping] too). Never a partial result. A denial wins over
 * a page's error and over duplicate keys, and no page is requested once [tag]'s page lifetime has ended.
 */
internal suspend fun readOther(
    ref: OtherRef, tag: ReadTag, admission: OtherAdmission, source: OtherReadSource, mapping: CoroutineContext, budget: Long = READ_BUDGET_BYTES,
): ReaderBody {
    val lease = tag.lease
    val rows = ArrayList<MessageDto>()
    var left = budget
    for (page in 1..READ_MAX_PAGES + 1) {
        if (page > READ_MAX_PAGES) return ReaderBody.TooLarge // 100 full pages: never a 101st request, never a cut success
        if (!admission.confirm(ref, lease)) return ReaderBody.Withdrawn
        if (!tag.life.isOpen) return ReaderBody.Withdrawn // read on Main right after the decision: an ended page starts no request
        val answer: Result<ReadPage> = try {
            Result.success(source.page(ref, lease, rows.size, left))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e) // mapped only after the decision below: a denial wins over an error
        }
        if (!admission.confirm(ref, lease)) return ReaderBody.Withdrawn // changed while in flight: its rows or its error are dropped
        val got = answer.getOrElse { return failureOf(it) }
        left -= got.bytes
        rows += got.messages
        if (got.messages.size < READ_PAGE) break
    }
    val items = withContext(mapping) { buildTranscript(rows).takeIf { all -> all.mapTo(HashSet()) { it.key }.size == all.size } }
    if (!admission.confirm(ref, lease)) return ReaderBody.Withdrawn // after mapping, before the result: a denial wins over duplicate keys
    return if (items == null) ReaderBody.Failed(ReadFailure.SERVER) else ReaderBody.Shown(items, tag)
}

private fun failureOf(e: Throwable): ReaderBody = when (e) {
    is ApiError.Http -> if (e.status == 413) ReaderBody.TooLarge else ReaderBody.Failed(ReadFailure.SERVER)
    is ApiError.Network -> ReaderBody.Failed(ReadFailure.UNREACHABLE)
    ApiError.Unauthorized -> ReaderBody.Failed(ReadFailure.KEY_REJECTED)
    ApiError.NotFound -> ReaderBody.Failed(ReadFailure.GONE)
    OtherReadChanged -> ReaderBody.Failed(ReadFailure.CHANGED)
    else -> ReaderBody.Failed(ReadFailure.SERVER)
}

/**
 * The reader page's view model: reads [ref] when created (an explicit open or reopen) and on [retry] only; no
 * subscription, polling or follow. It holds only [admission], [source], [online] and the page's [life].
 * Cleared with its page (Back, a switch): every read is cancelled and nothing is published after.
 */
class OtherReaderViewModel(
    private val ref: OtherRef,
    private val admission: OtherAdmission,
    private val source: OtherReadSource,
    private val online: Flow<Boolean> = flowOf(true),
    private val mapping: CoroutineContext = Dispatchers.Default,
    private val life: ReadLife = ReadLife(),
) : ViewModel() {
    private val body = MutableStateFlow<ReaderBody>(ReaderBody.Loading)
    private var attempts = 0L // Main only
    private var retired = false // Main only: set once, never cleared

    /** The running or last attempt; tests join it. */
    @Volatile
    internal var attempt: Job? = null
        private set

    /** Rendering follows the authority's publication (repaint only): no entry, no title and no transcript, whatever was read. */
    val state: StateFlow<ReaderUiState> = combine(admission.watch(ref), body) { entry, b ->
        when {
            b is ReaderBody.Offline -> ReaderUiState("", b)
            entry == null || b is ReaderBody.Withdrawn -> ReaderUiState("", ReaderBody.Withdrawn)
            else -> ReaderUiState(entry.label, b)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderUiState("", ReaderBody.Loading))

    /**
     * The page's state for an action, read at the action: [state] while it projects the body this view model holds; a denial
     * (Withdrawn, no title) once the private body has moved on from the Shown body [state] still projects, so an observed loss,
     * a withdrawal or a new attempt refuses every action at once, before the page repaints. Main only, like every body write.
     */
    internal fun actionState(): ReaderUiState {
        val ui = state.value
        return if (ui.body is ReaderBody.Shown && body.value !== ui.body) ReaderUiState("", ReaderBody.Withdrawn) else ui
    }

    init {
        // A known loss of connectivity or a withdrawal retires this page for good: the attempt is cancelled, the
        // body and its items are dropped, and no later Retry reads.
        viewModelScope.launch { online.firstOrNull { !it } ?: return@launch; retire(ReaderBody.Offline) }
        viewModelScope.launch { admission.watch(ref).first { it == null }; retire(ReaderBody.Withdrawn) }
        load()
    }

    /** The page's Retry, for a live offer's transport or tip failure; after a retirement (a denial included) or once the page has ended, it reads nothing. */
    fun retry() = load()

    private fun retire(next: ReaderBody) {
        if (retired) {
            if (next == ReaderBody.Offline) body.value = next // a loss of connectivity is what the page says, either order
            return
        }
        retired = true
        body.value = next // first: from here every action of the shown body is refused, before its attempt is cancelled
        attempt?.cancel()
    }

    private fun load() {
        if (retired || !life.isOpen) return // an ended page starts no attempt, even for a Retry queued before its end
        body.value = ReaderBody.Loading // first: the shown attempt stops being actionable before its job is cancelled
        attempt?.cancel()
        val tag = ReadTag(++attempts, ref.lease, life)
        attempt = viewModelScope.launch {
            val next = readOther(ref, tag, admission, source, mapping)
            ensureActive()
            // The commit decision, on Main with the write: this attempt, its live lease and the open page, compared now.
            if (tag.attempt == attempts && tag.live && !retired) {
                if (next == ReaderBody.Withdrawn) retired = true // a denial retires the page for good: no later Retry reads
                body.value = next
            }
        }
    }

    override fun onCleared() = life.end()
}
