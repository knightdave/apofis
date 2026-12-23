package pl.rycerz.apofis

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import androidx.work.WorkManager
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.RUN_INSTRUCTIONS
import pl.rycerz.apofis.api.RUN_INSTRUCTIONS_READY
import pl.rycerz.apofis.chat.Composer
import pl.rycerz.apofis.chat.ComposerNote
import pl.rycerz.apofis.chat.NoteKind
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.openAppDatabase
import pl.rycerz.apofis.images.Encoded
import pl.rycerz.apofis.images.ImageInput
import pl.rycerz.apofis.images.ImageLimits
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.images.clearDecodeTemps
import pl.rycerz.apofis.images.toUploadJpeg
import pl.rycerz.apofis.media.AgentFiles
import pl.rycerz.apofis.notify.NOTIFY_PREFS
import pl.rycerz.apofis.notify.Notifier
import pl.rycerz.apofis.notify.chatUri
import pl.rycerz.apofis.push.HermesRecordApi
import pl.rycerz.apofis.push.PublishWorker
import pl.rycerz.apofis.push.PushStore
import pl.rycerz.apofis.push.PushRegistrar
import pl.rycerz.apofis.push.RealUnifiedPush
import pl.rycerz.apofis.push.UnifiedPushPort
import pl.rycerz.apofis.push.Wake
import pl.rycerz.apofis.push.WakeRequest
import pl.rycerz.apofis.push.TestPush
import pl.rycerz.apofis.ui.settings.PushCommands
import pl.rycerz.apofis.push.pushPolicy
import pl.rycerz.apofis.push.pushPrefs
import pl.rycerz.apofis.push.validateEndpoint
import pl.rycerz.apofis.run.RunFollower
import pl.rycerz.apofis.settings.CredentialStore
import pl.rycerz.apofis.settings.Credentials
import pl.rycerz.apofis.settings.Preferences
import pl.rycerz.apofis.share.Share
import pl.rycerz.apofis.share.SHARE_NOTE_ORDER
import pl.rycerz.apofis.share.ShareIntent
import pl.rycerz.apofis.share.readShare
import pl.rycerz.apofis.sync.ApiOtherReads
import pl.rycerz.apofis.sync.ChatRepository
import pl.rycerz.apofis.sync.News
import pl.rycerz.apofis.sync.OtherIndex
import pl.rycerz.apofis.sync.OtherReadSource
import pl.rycerz.apofis.sync.OtherRef
import pl.rycerz.apofis.sync.RunStarter
import pl.rycerz.apofis.sync.SendQueue
import pl.rycerz.apofis.sync.SendWorker
import pl.rycerz.apofis.sync.quarantineAttemptedSends
import pl.rycerz.apofis.sync.withRepositoryLock
import pl.rycerz.apofis.ui.chat.onlineFlow
import pl.rycerz.apofis.ui.connect.ConnectBack
import pl.rycerz.apofis.ui.image.ThumbCache

/**
 * Everything bound to one server and key. Closed as a whole when the credentials change. After [close]:
 * [api], [repo] and [follower] throw IllegalStateException("closed"); every request of the instance fails before it
 * leaves the phone; [sendQueue] refuses writes and drains nothing; its coroutines are cancelled.
 */
class Connected internal constructor(
    val credentials: Credentials,
    api: HermesApi,
    val db: AppDatabase,
    repo: ChatRepository,
    val sendQueue: SendQueue,
    follower: RunFollower,
    private val open: AtomicBoolean,
    private val scope: CoroutineScope,
    /** The composer of the cached chats: the container's one, shared by its connections. */
    val composer: Composer = Composer(scope),
    /** The connection epoch this graph was built under. */
    val generation: Long = 0,
    /** Where [attachImages] stores converted photos: the container's one store. */
    private val imageStore: ImageStore? = null,
    /** One picked photo to its upload JPEG; slow, it may ignore cancellation for a while. */
    private val convert: suspend (Uri) -> Encoded = { error("no converter") },
    /** Decoded thumbnails of this connection's chats; dropped with it. */
    val thumbs: ThumbCache = ThumbCache(),
    /** This connection's admission authority for other clients' chats: in memory, closed with the connection. */
    val others: OtherIndex = OtherIndex(db),
    /** Nothing of this server was cached when it was connected and no chat was opened since: the first one is new, however early the list arrives. */
    @Volatile internal var fresh: Boolean = false,
    /** Tells what other programs did in this server's chats ([look]). */
    private val news: News? = null,
) {
    private val liveApi = api

    /** The server's models as last read, in memory only; null until the first read that succeeds. */
    val models = MutableStateFlow<ModelOptions?>(null)

    /** The picture add-on status and the agent picture bindings of this connection; null without an image store. */
    val agentFiles: AgentFiles? = imageStore?.let { AgentFiles(liveApi, db, it, scope, isOpen = open::get) }

    /** The reader's one network capability: bounded message GETs of an admitted listed conversation of this graph. */
    val otherReads: OtherReadSource = ApiOtherReads(api, others.issuer)

    /** The drawer's one change to a chat of another source ([OtherIndex.setArchived]). */
    internal suspend fun archiveOther(ref: OtherRef, archived: Boolean) = others.setArchived(ref, archived) { api.patchSession(it, archived = archived) }
    private val liveRepo = repo
    private val liveFollower = follower

    val isOpen: Boolean get() = open.get()

    /** Runs [block] in the connection's scope: it outlives any screen and ends with the connection. */
    internal fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)
    val api: HermesApi get() = liveApi.also { checkOpen() }
    val repo: ChatRepository get() = liveRepo.also { checkOpen() }
    val follower: RunFollower get() = liveFollower.also { checkOpen() }

    /** Only from the container's serialized lifecycle path; the follower's own gate decides what may stream. */
    internal suspend fun resume() {
        liveFollower.resumeAll()
        agentFiles?.checkIfStale() // not awaited: it launches in the connection's scope
        scope.launch { sendQueue.drain() } // may outlast a stop: the follower's closed gate then attaches no stream
        refresh() // other clients may have changed chats meanwhile
    }

    // One refresh at a time per connection; asks made while one runs fold into one more after it.
    private val asks = Channel<Unit>(Channel.CONFLATED)
    private val collector by lazy { scope.launch { for (ask in asks) refreshQuietly(liveRepo, composer) } }

    /** Asks for a quiet session refresh in the connection's scope (on return to the foreground, after a run). */
    internal fun refresh() {
        collector
        asks.trySend(Unit)
    }

    /**
     * One look at what other programs did in this server's chats: the newest ones are listed again (all chats when the short
     * list cannot tell), then every new end is told. True while one of them is still being answered.
     */
    internal suspend fun look(): Boolean {
        if (!liveRepo.refreshNewest()) liveRepo.refreshSessions(onCached = composer::retain)
        return news?.tell() == true
    }

    internal fun pause() = liveFollower.pauseAll()

    internal fun close() {
        open.set(false)
        others.close()
        liveFollower.pauseAll()
        scope.cancel()
    }

    private fun checkOpen() = check(isOpen) { "closed" }

    // Picked photos are converted one at a time, in order within a pick (two picks may convert in either order), in this
    // connection's scope: closing it cancels them without waiting, and nothing a cancelled job finishes later is stored.
    private val converting = Mutex()

    /**
     * Adds a processing photo to [sessionKey]'s draft for each of [uris] that fits, then converts and stores them one
     * at a time and sets each by id: ready, or failed (on any failure, a switch included). Returns the job, null when
     * nothing fit.
     */
    fun attachImages(sessionKey: String, uris: List<Uri>): Job? {
        val store = checkNotNull(imageStore) { "no image store" }
        val picked = uris.take(ImageLimits.MAX_IMAGES + 1) // a bounded snapshot; the extra one tells an overflow
        val ids = composer.addImages(sessionKey, picked.size) { open.get() }
        if (ids.isEmpty()) return null
        // ATOMIC: a close between the admission and here still runs the body, so its finally settles the placeholders.
        return scope.launch(start = CoroutineStart.ATOMIC) {
            val job = coroutineContext.job
            try {
                converting.withLock {
                    for ((id, uri) in ids.zip(picked)) {
                        val digest = try {
                            (convert(uri) as? Encoded.Ok)?.let { store.put(it.jpeg) { open.get() && job.isActive } }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null // an IO failure or bytes over the store's cap
                        }
                        composer.setImage(id, digest)
                    }
                }
            } finally {
                ids.forEach { composer.setImage(it, null) } // only those still processing: cancelled before their turn
            }
        }
    }
}

private const val TAG = "Apofis"
internal const val CACHE_PREFS = "cache"
private const val CACHE_URL = "cache_base_url" // the server the cached rows came from
internal const val SWITCH_MARKER = "switch_in_progress" // present from the first write of a switch until its last
// +1 in the one commit that writes SWITCH_MARKER (in AppContainer.connect, inside the notifier's lane and the push lock):
// every connection gets a new epoch. Notices, taps, push registrations and wakes carry it.
internal const val CONNECTION_EPOCH = "connection_epoch"

/** The one reader of the persisted connection epoch. */
internal fun connectionEpoch(c: Context) = c.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).getLong(CONNECTION_EPOCH, 0)

private val CACHED_TABLES = listOf("SessionEntity", "MessageEntity", "PendingSendEntity", "ActiveRunEntity", "ReplyOutcomeEntity", "ImageBindingEntity", "AgentFileEntity", "ArchivedOtherEntity")
private val ANY_CACHED_ROW = "SELECT " + CACHED_TABLES.joinToString(" OR ") { "EXISTS(SELECT 1 FROM $it)" }

/** Session metadata from the server; a failure changes nothing (no send rolled back, no history evicted). */
private suspend fun refreshQuietly(repo: ChatRepository, composer: Composer) {
    try {
        repo.refreshSessions(onCached = composer::retain)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // the next foreground, drawer open or finished run tries again
    }
}

// ApiError causes can carry server or transport text, so only the class name is ever logged.
private fun logFailure(e: Throwable) = Log.w(TAG, "Background task failed: ${e.javaClass.name}")
private val logOnly = CoroutineExceptionHandler { _, e -> logFailure(e) }

/** The app's single object graph, owned by [ApofisApp]. [credentials] and [openDatabase] are replaceable for tests. */
@SuppressLint("UseKtx") // the KTX edit drops commit()'s result, which every write here must check
class AppContainer(
    private val app: Application,
    val credentials: CredentialStore = CredentialStore(app),
    pushPort: UnifiedPushPort = RealUnifiedPush,
    private val pushStore: SharedPreferences = pushPrefs(app),
    openDatabase: () -> AppDatabase = { openAppDatabase(app) },
) {
    val preferences = Preferences(app)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + logOnly)

    /** Device connectivity, one network callback for the whole app, registered only while someone listens. */
    val online: Flow<Boolean> by lazy { app.onlineFlow().shareIn(scope, SharingStarted.WhileSubscribed(5_000), replay = 1) }

    /** Back during a connect check; here so it outlives rotation. */
    val connectBack = ConnectBack()

    // One database for the app's lifetime; it outlives credential changes.
    private val db by lazy(openDatabase)
    private val cachePrefs = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
    private val reconcile = WakeRequest.Reconcile { connected() != null } // read by the wake lane when it acts

    /** Image files: part of the cache, emptied only with the cached tables (see [connect]). */
    val imageStore = ImageStore(File(app.filesDir, "images"), System::currentTimeMillis)

    /** Test hook: one picked photo to its upload JPEG. */
    internal var convertImage: suspend (Uri) -> Encoded = { toUploadJpeg(app, ImageInput.Content(it)) }

    /** Test hook: runs in [collectImages] after the composer's references are read, before the database's. */
    internal var beforeImageRows: suspend () -> Unit = {}

    // Guarded by this.
    @Volatile private var current: Connected? = null
    private var loaded = false
    private var switching = false
    private var switchFailedBefore = false
    private val published = MutableStateFlow<Connected?>(null)
    private val switchLock = Mutex()

    // Incremented when a switch starts: push work begun on the old connection stops at its next step.
    private val connectionGeneration = AtomicLong()

    /** Push registration on the current server; its records live there, revocation debt per server. */
    val push by lazy {
        PushRegistrar(app, pushStore, api = { connected()?.let { HermesRecordApi(it.credentials.baseUrl, it.api) } },
            connectionGeneration = connectionGeneration::get, clock = System::currentTimeMillis, scope = scope, port = pushPort,
            scheduleWork = { PublishWorker.recover(app, pushStore) }, epoch = { connectionEpoch(app) })
    }
    val testPush by lazy { TestPush(SystemClock::elapsedRealtime, OkHttpClient()) { validateEndpoint(it, pushPolicy.origins(app), pushPolicy.loopbackOrigin(app)) } }
    val pushCommands = PushCommands(scope) // Settings' one push command at a time, for the life of the running job

    /** The current connection's generation: persisted, so a restart keeps it; every switch moves it on. */
    fun epoch(): Long = connectionEpoch(app)

    val notifyPrefs: SharedPreferences = app.getSharedPreferences(NOTIFY_PREFS, Context.MODE_PRIVATE)
    private val visibleChats = ConcurrentHashMap<Any, Pair<Long, String>>() // by the activity's lifecycle: (epoch of its graph, key)
    val notifier by lazy { Notifier(app, notifyPrefs, db, ::epoch, { key -> epoch() to key in visibleChats.values }, scope) }

    /**
     * From the UI: [key]'s chat screen of the graph built under [generation] is shown in a started activity ([shown])
     * or no longer is. Showing it cancels its notification, in the notifier's lane: nothing here waits for disk or the
     * notification service. A late callback of an old graph never touches the new one's chat of the same key. Each activity
     * has its own entry, [by] its lifecycle: two overlap when the system starts the app again, in any order.
     */
    fun chatShown(generation: Long, key: String, shown: Boolean, by: Any) {
        if (shown) {
            if (generation != epoch()) return // an old graph's chat starting late
            visibleChats[by] = generation to key
            notifier.cancel(key, generation)
        } else {
            visibleChats.remove(by, generation to key)
        }
    }

    private val chatRequest = MutableStateFlow<Pair<Long, String>?>(null)

    /** A tapped chat as (epoch, key); the chat route of the connection with that epoch selects it, then [chatOpened]. */
    val chatToOpen: StateFlow<Pair<Long, String>?> = chatRequest.asStateFlow()

    fun chatOpened(request: Pair<Long, String>) {
        chatRequest.compareAndSet(request, null)
    }

    /**
     * The one consumer of taps for [conn]: each request is selected through [select] (checked against this live graph
     * in the same step), and only then acknowledged, in one step; [opened] runs when a selection happened.
     */
    suspend fun consumeTaps(conn: Connected, select: suspend (key: String, current: () -> Boolean) -> Boolean, opened: () -> Unit) {
        chatRequest.filterNotNull().collect { request ->
            if (request.first != conn.generation) {
                // Another connection's tap: left for that connection's drawer, unless this is the current connection,
                // which proves it stale (an older epoch) and drops it.
                if (conn.generation == epoch() && conn.isOpen) chatOpened(request)
                return@collect
            }
            val selected = select(request.second) { tapTarget(request, conn) != null }
            chatOpened(request)
            if (selected) opened()
        }
    }

    /** The key a tap [request] may open in [conn], checked at the moment of navigation; null: stale, ignore it. */
    fun tapTarget(request: Pair<Long, String>, conn: Connected?): String? =
        request.second.takeIf { conn != null && conn.isOpen && request.first == conn.generation && request.first == epoch() }

    /** A notification tap: only `apofis://chat/<current epoch>/<chat on this phone>` opens it; anything else is ignored. */
    suspend fun openChat(intent: Intent?): Boolean {
        val epoch = epoch()
        val key = chatKey(intent, epoch) ?: return false
        if (db.sessionDao().get(key)?.hidden != false) return false
        notifier.cancel(key, epoch)
        if (epoch() != epoch) return false // switched during the lookup; the route compares the epoch again anyway
        chatRequest.value = epoch to key
        return true
    }

    /** Test hook: reads an offered share into memory. */
    internal var readSharedItems: suspend (ShareIntent) -> Share = { readShare(app, it) }

    // The one share slot, in memory only (a process death drops it). Guarded by shareLock: the version, the read job
    // and every write of the slot.
    private val shareLock = Any()
    private var shareVersion = 0L
    private val shareSlot = MutableStateFlow<Share?>(null)

    /** The read of the newest offered share; for tests. */
    internal var shareJob: Job? = null
        private set

    /** The share waiting for Accept or Cancel; it waits across a switch and while not connected. */
    val pendingShare: StateFlow<Share?> = shareSlot.asStateFlow()

    /** A new share: the older read is cancelled and an unaccepted older share goes; this one shows once it is read. */
    fun offerShare(share: ShareIntent) = synchronized(shareLock) {
        val version = ++shareVersion
        shareJob?.cancel()
        shareSlot.value = null
        shareJob = scope.launch {
            startup.join() // the start-up sweep of decode temps must not take a live one
            val read = readSharedItems(share)
            synchronized(shareLock) { if (shareVersion == version) shareSlot.value = read.copy(version = version) }
        }
    }

    /** Cancel of the sheet that showed [version]: a newer share it did not show stays. */
    fun cancelShare(version: Long) = synchronized(shareLock) {
        if (shareSlot.value?.version == version) shareSlot.value = null
    }

    /**
     * One atomic step: true, and the slot emptied, only while the slot holds [token]'s share and the connection that
     * showed it is still the current, open one. Never throws (the drawer calls it with a fresh row not yet decided).
     */
    fun claimShare(token: ShareToken): Boolean = try {
        synchronized(shareLock) {
            (live(token) && shareSlot.value?.version == token.version).also { if (it) shareSlot.value = null }
        }
    } catch (_: Exception) {
        false
    }

    // The checks of tapTarget: the connection that showed the share is open, current and of the current epoch.
    private fun live(token: ShareToken): Boolean {
        val c = connection.value
        return c != null && c.isOpen && c.generation == token.generation && token.generation == epoch()
    }

    /**
     * Accept of what the sheet showed ([token]): stores the images, then [open] (the drawer's openFreshChatIf) creates
     * and selects a fresh chat only if [claimShare] holds and fills its draft: the text as a user edit, the images ready,
     * one note. False with nothing changed when the share, the connection or the open chat is no longer the one shown;
     * files already stored are then unreferenced and collected later.
     */
    suspend fun acceptShare(token: ShareToken, open: suspend (selected: String, claim: () -> Boolean, fill: suspend (String) -> Unit) -> String?): Boolean {
        val share = shareSlot.value?.takeIf { it.version == token.version } ?: return false
        val notes = share.notes.toHashSet()
        val digests = ArrayList<String>()
        for (jpeg in share.images) {
            try {
                // A fresh put is too young for any collection until the draft names it.
                digests += imageStore.put(jpeg) { live(token) } ?: return false
            } catch (_: IOException) {
                notes += NoteKind.SHARE_IMAGES_FAILED
            }
        }
        return open(token.selectedKey, { claimShare(token) }) { k ->
            // Nothing suspends here: a cancelled caller cannot leave half a draft.
            composer.edit(k, share.text, composer.current(k).revision)
            composer.addImages(k, digests.size).zip(digests).forEach { (id, digest) -> composer.setImage(id, digest) }
            SHARE_NOTE_ORDER.firstOrNull { it in notes }?.let { composer.setNote(k, ComposerNote(it)) }
        } != null
    }

    /**
     * Drafts, sends being stored and unsent text of the cached chats: shared by every connection, emptied only in the
     * step that clears the cached tables. Its own scope, so closing a connection does not cancel a send being stored.
     */
    internal val composer = Composer(CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default + logOnly))

    /** Temp files of decodes a killed process left, then the first image collection; joined by tests. */
    internal val startup: Job = scope.launch {
        clearDecodeTemps(app.cacheDir)
        collectImages()
    }

    /**
     * The one image collection: deletes every image file that no draft, unsent message, pending send, binding or agent
     * picture binding names, once it is ten minutes old. The composer is read first (so a send that stores its row and
     * then empties the draft is seen in one of the two), then, in one transaction, orphaned bindings go and pending rows
     * and bindings are read (so a confirmation moving digests from one to the other hides nothing). Under the store's lock: a second call
     * waits for the first, then makes its own full pass. A failure to read the references is logged and skips the run;
     * a file that cannot be listed or deleted is skipped silently and tried again by the next run. Only cancellation
     * is rethrown.
     */
    suspend fun collectImages() {
        try {
            imageStore.collect({
                val keep = composer.referencedImages().toHashSet()
                beforeImageRows()
                val rows = db.withTransaction {
                    db.imageBindingDao().deleteOrphans()
                    db.agentFileDao().deleteOrphans()
                    db.pendingSendDao().allImages() + db.imageBindingDao().allDigests() + db.agentFileDao().digests()
                }
                rows.flatMapTo(keep) { it.split(',') } // one comma-separated list per row
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure(e)
        }
    }

    /**
     * Test hooks: [beforeResume] runs on the lifecycle path after the started check, before the follower opens its gate;
     * [afterResume] once it has opened it; [beforeSwitch] at the start of a switch; [afterSwitchMarker] right after its marker.
     */
    internal var beforeResume: suspend () -> Unit = {}
    internal var afterResume: suspend () -> Unit = {}
    internal var beforeSwitch: () -> Unit = {}
    internal var afterSwitchMarker: () -> Unit = {}

    private val foreground = Foreground(scope, resume = { stillStarted ->
        val c = connected()
        if (c != null && stillStarted()) {
            beforeResume()
            c.resume()
            afterResume()
        }
    }, pause = { current?.pause() }, onError = ::logFailure)

    /** The current graph for the UI; null when not connected. Changes only when a switch has finished. */
    val connection: StateFlow<Connected?> = published.asStateFlow()

    /**
     * The current graph, reading the stored credentials on first use (call [load] from the main thread instead).
     * Null when not connected or while a switch is in progress. For SendQueueProvider: never a cached instance.
     */
    fun connected(): Connected? = synchronized(this) {
        if (switching) return null
        loadLocked()
        published.value = current
        current
    }

    /** [connected] off the main thread: the first call decrypts the stored key. */
    suspend fun load(): Connected? = withContext(Dispatchers.IO) { connected() }

    /** True once if the last process died during a switch (the app then starts disconnected); for the Connect screen. */
    fun consumeSwitchFailure(): Boolean = synchronized(this) {
        loadLocked()
        switchFailedBefore.also { switchFailedBefore = false }
    }

    /**
     * True when saving [baseUrl] needs the user's consent: a saved server exists and differs, or anything is cached
     * whose owner is unknown or differs. Saving then deletes that cache. Never cleared silently.
     */
    suspend fun willClearCache(baseUrl: String): Boolean = withContext(Dispatchers.IO) {
        val owner = cachePrefs.getString(CACHE_URL, null)
        val saved = connected()?.credentials?.baseUrl ?: owner
        (saved != null && saved != baseUrl) || (owner != baseUrl && db.query(ANY_CACHED_ROW, null).use { it.moveToFirst() && it.getInt(0) == 1 })
    }

    /**
     * Switches to tested credentials: let sends being stored finish and close the old graph, mark the switch, clear
     * every table and the composer when the server changes, write the credentials, build the new graph, record the
     * cache owner, unmark. Any failure after the mark
     * ends disconnected with the credentials erased, and a mark left by process death forces that state on the next
     * start. Throws on failure. Not cancellable once started.
     */
    suspend fun connect(c: Credentials): Unit = withContext(NonCancellable + Dispatchers.IO) {
        switchLock.withLock {
            // The old registration's revocation is committed first. If that fails, nothing else has changed: the old
            // connection stays as it was.
            push.prepareSwitch()
            var old: Connected? = null
            var next: Connected? = null
            var done = false
            try {
                old = synchronized(this@AppContainer) {
                    loadLocked()
                    switching = true
                    current
                }
                PushStore.locked { connectionGeneration.incrementAndGet() } // ordered with the receiver's wake hand-off
                beforeSwitch()
                composer.settle() // sends being stored finish (or come back as unsent) before the old graph closes
                old?.close()
                WorkManager.getInstance(app).cancelUniqueWork(SendWorker.WORK_NAME)
                // The one place the epoch advances: with the marker, in one commit, inside the notifier's lane (so no
                // notice, clear or tap of the old one is accepted afterwards, and its notifications and rows go) and
                // under the push lock (so no wake or registration check falls between). A death here is finished by
                // the start sweep and by push recovery.
                notifier.switchEpoch {
                    PushStore.locked { commitOrThrow(cachePrefs.edit().putBoolean(SWITCH_MARKER, true).putLong(CONNECTION_EPOCH, epoch() + 1)) }
                }
                chatRequest.value = null
                afterSwitchMarker()
                // Only now, under the new epoch, push work: the local job unregisters the old registration (never this
                // switch itself) and registers anew; the switch does not claim a revocation it has not done.
                runCatching { PublishWorker.recover(app, pushStore) }.onFailure(::logFailure)
                val fresh = cachePrefs.getString(CACHE_URL, null) != c.baseUrl
                if (fresh) {
                    commitOrThrow(cachePrefs.edit().remove(CACHE_URL))
                    withRepositoryLock {
                        // Not clearAllTables(): it commits the deletes, then can fail in VACUUM before the composer is cleared.
                        db.runInTransaction { CACHED_TABLES.forEach { db.openHelper.writableDatabase.execSQL("DELETE FROM `$it`") } }
                        composer.clear() // right after the commit: no draft outlives its chat, nothing survives into the new server
                        imageStore.collect({ emptySet() }, minAgeMs = 0) // image files are part of the cache
                    }
                    // Best effort: only shrinks the file; the cache counts as cleared whatever happens here.
                    runCatching {
                        db.query("PRAGMA wal_checkpoint(FULL)", null).close()
                        db.openHelper.writableDatabase.execSQL("VACUUM")
                    }.onFailure(::logFailure)
                } else if (old?.credentials?.apiKey != c.apiKey) {
                    // An unknown old key (an interrupted switch erased it) counts as changed. Under the marker, so a
                    // death before this commit forces another switch, which quarantines again.
                    quarantineAttemptedSends(db)
                }
                if (!credentials.save(c)) throw IOException("credentials not written")
                next = build(c, fresh)
                commitOrThrow(cachePrefs.edit().putString(CACHE_URL, c.baseUrl))
                commitOrThrow(cachePrefs.edit().remove(SWITCH_MARKER))
                publish(next)
                done = true
            } finally {
                if (!done) {
                    // Whatever failed (cancellation included, rethrown after this), the end state is disconnected with
                    // the credentials erased: published first, so no cleanup step can leave the container switching.
                    publish(null)
                    runCatching { old?.close() }.onFailure(::logFailure)
                    runCatching { next?.close() }.onFailure(::logFailure)
                    runCatching { WorkManager.getInstance(app).cancelUniqueWork(SendWorker.WORK_NAME) }.onFailure(::logFailure)
                    disconnect()
                }
                afterSwitch()
            }
        }
    }

    /** App is visible: follow active runs, then send what is queued. Failures are logged, never thrown. */
    fun onStart() = foreground.start()

    /** Returns once all lifecycle work queued so far has run; for tests. */
    internal suspend fun awaitLifecycle() = foreground.idle()

    /** Test hook: the pause before each look of [keepLooking]. */
    internal var lookEveryMs = 10_000L

    /** While the app is on the screen: what other programs write shows up by itself. A refused key is not tried again. */
    suspend fun keepLooking(): Unit = withContext(Dispatchers.Default) {
        connection.collectLatest { conn ->
            while (conn != null) {
                delay(lookEveryMs)
                try {
                    conn.look()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: ApiError.Unauthorized) {
                    break
                } catch (_: Exception) {
                    // not reachable now: the next look tries again
                }
            }
        }
    }

    /** App left the screen: stop every stream; the runs continue on the server. */
    fun onStop() = foreground.stop()

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        current = if (cachePrefs.contains(SWITCH_MARKER)) {
            switchFailedBefore = true
            disconnect()
            null
        } else {
            credentials.load()?.let(::build)?.also {
                scope.launch { scheduleQueuedSends() }
                scope.launch { notifier.replayOutbox(it.generation) } // notices a process death left between the commit and the post
                Wake.post(app, reconcile) // the periodic check exists as long as a connection does, push on or off
            }
        }
        // Another epoch's leftovers (a switch a death interrupted); reads nothing about chats, posts nothing.
        scope.launch { notifier.cleanup() }
    }

    /** Erases the credentials; the switch mark is removed only once that reached the disk, so a restart stays disconnected. */
    private fun disconnect() {
        val erased = runCatching { credentials.clear() }.getOrDefault(false)
        // A mark that cannot be removed is harmless: it only forces this same disconnected state again.
        if (erased && !runCatching { cachePrefs.edit().remove(SWITCH_MARKER).commit() }.getOrDefault(false)) Log.w(TAG, "Switch mark not removed")
    }

    private fun publish(next: Connected?) {
        synchronized(this) {
            current = next
            loaded = true
            switching = false
        }
        published.value = next
    }

    /** Durable send work was cancelled for the switch: schedule it again for what is still queued, then resume. */
    private suspend fun afterSwitch() {
        runCatching { PublishWorker.recover(app) }.onFailure(::logFailure) // push work skipped while the switch ran
        if (current != null) scheduleQueuedSends()
        if (current != null) Wake.recover(app) // a wake pending for the new epoch is served now, with no further push
        Wake.post(app, reconcile) // the periodic check of the new epoch, or none
        collectImages()
        foreground.refresh()
    }

    // On every start with a connection and after every switch, so a process death between cancelling the durable
    // work and enqueueing it again cannot strand queued sends or stored steers. Idempotent: unique work, KEEP.
    private suspend fun scheduleQueuedSends() {
        runCatching { if (db.pendingSendDao().needsDrain()) SendWorker.ensureScheduled(app) }.onFailure(::logFailure)
    }

    private fun commitOrThrow(editor: SharedPreferences.Editor) {
        if (!editor.commit()) throw IOException("preferences not written")
    }

    private fun build(c: Credentials, fresh: Boolean = false): Connected {
        val open = AtomicBoolean(true)
        // Every request of a closed instance fails here, so a retained repository or follower cannot reach any server.
        val client = HermesApi.defaultClient().newBuilder()
            .addInterceptor { chain -> if (open.get()) chain.proceed(chain.request()) else throw IOException("connection closed") }
            .build()
        val api = HermesApi(c.baseUrl, c.apiKey, client)
        val runScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default + logOnly)
        // Cycle: the queue needs a RunStarter (the follower), the follower needs the repository, the repository the
        // queue. The queue only calls the starter after a send, by which time the follower exists.
        lateinit var follower: RunFollower
        lateinit var connected: Connected // set before the follower can finish a run: it calls back only after following one
        // The follower's own gate refuses a stream while the app is stopped; the run stays stored for the next start.
        val starter = RunStarter { session, run -> if (open.get()) follower.onRunStarted(session, run) }
        val queue = SendQueue(
            api, db, starter, System::currentTimeMillis, { SendWorker.schedule(app) }, active = open::get,
            settle = { if (open.get()) follower.settle(it) }, readImage = imageStore::read, imageSize = imageStore::size,
            instructions = { if (connected.agentFiles?.readyNow() == true) RUN_INSTRUCTIONS_READY else RUN_INSTRUCTIONS },
        )
        val others = OtherIndex(db)
        val repo = ChatRepository(api, db, System::currentTimeMillis, queue, active = open::get, afterDelete = { scope.launch { collectImages() } }, others = others)
        val generation = epoch()
        follower = RunFollower(api, db, repo, runScope, onRunFinished = {
            if (open.get()) {
                queue.drain()
                connected.refresh() // not on the follower's own, non-cancellable path
            }
        }, active = open::get, onNotice = notifier, onControlsCleared = { key, run, ended ->
            notifier.clearNeedsAnswer(key, run, generation, ended)
        }, generation = { generation })
        return Connected(c, api, db, repo, queue, follower, open, runScope, composer, generation, imageStore, {
            startup.join() // the start-up sweep of decode temps finishes before the first conversion makes one
            convertImage(it)
        }, others = others, fresh = fresh, news = News(api, db, notifier, generation, active = open::get)).also { connected = it }
    }
}

/** What a share sheet showed: the share's version, the connection's generation and the open chat. */
data class ShareToken(val version: Long, val generation: Long, val selectedKey: String)

/** The chat key of a notification's tap intent for [generation], or null for anything else (checked by round trip). */
internal fun chatKey(intent: Intent?, generation: Long): String? {
    val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return null
    val key = uri.pathSegments.takeIf { it.size == 2 }?.get(1) ?: return null
    return key.takeIf { uri.toString() == chatUri(generation, it).toString() }
}
