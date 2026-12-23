package pl.rycerz.apofis.push

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.unifiedpush.android.connector.UnifiedPush
import pl.rycerz.apofis.api.ApiError

internal fun recordId(installId: String, seq: Int) = "apofis-push-$installId-$seq"
internal const val VERIFY_EVERY_MS = 3_600_000L
internal const val ROTATE_AFTER_MS = 30L * 24 * 3_600_000L
private const val SERVER_TIMEOUT_MS = 15_000L // a hung server must not hold a switch or Off for the client's 120 s
private const val TAG = "Apofis"

/** The connector calls the registrar needs; every one passes [PlainKeyManager]. */
interface UnifiedPushPort {
    fun distributors(c: Context): List<String>
    fun register(c: Context, distributor: String, instance: String)
    fun unregister(c: Context, instance: String)
}

object RealUnifiedPush : UnifiedPushPort {
    override fun distributors(c: Context): List<String> = UnifiedPush.getDistributors(c)
    override fun register(c: Context, distributor: String, instance: String) {
        UnifiedPush.saveDistributor(c, distributor)
        UnifiedPush.register(c, instance, null, null, PlainKeyManager)
    }
    override fun unregister(c: Context, instance: String) = UnifiedPush.unregister(c, instance, PlainKeyManager)
}

/**
 * Registers this install with an allowed distributor and keeps its endpoint in one hidden record on the connected
 * server. Off and a server switch take effect on the phone: the old instance is committed for revocation, then
 * unregistered at the distributor, so its endpoint leads nowhere. The app never deletes a record; old ones stay hidden
 * on their server and the hook prefers the newest per install. Operations run one at a time, off the main thread.
 */
class PushRegistrar(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val api: () -> RecordApi?,
    private val clock: () -> Long,
    private val policy: PushPolicy = pushPolicy,
    private val port: UnifiedPushPort = RealUnifiedPush,
    /** Schedules PublishWorker, which finishes what is left. */
    private val scheduleWork: () -> Unit = {},
    /** The registration is gone: what was learned about it no longer counts. */
    private val cleared: () -> Unit = {},
) {
    private val mutex = Mutex()
    private val state = MutableStateFlow(compute())
    val ui: StateFlow<PushState> = state.asStateFlow()

    /** The published record's endpoint (for the test push); null without a record. */
    val endpoint: String? get() = prefs.getString(Keys.ENDPOINT, null)?.takeIf { prefs.contains(Keys.RECORD) }

    suspend fun enableNow() {
        locked {
            try {
                if (!enabled()) {
                    if (allowed() == null) return@locked
                    prefs.write { putBoolean(Keys.ENABLED, true).putLong(Keys.GENERATION, prefs.getLong(Keys.GENERATION, 0) + 1).remove(Keys.FAILED) }
                }
                unregisterRevoked()
                register()
            } catch (e: Exception) {
                logFailure(e) // the job tries again
            }
        }
        scheduleWork()
    }

    /** True when Off is on disk; the unregistering may still fail and be retried. */
    suspend fun disable(): Boolean = withContext(NonCancellable) { // the user confirmed Off: a cancelled caller does not undo it
        val applied = locked {
            try {
                if (enabled()) {
                    revoke(prefs, off = true)
                    cleared()
                }
            } catch (e: Exception) {
                logFailure(e)
                return@locked false
            }
            runCatching { unregisterRevoked() }.onFailure(::logFailure)
            true
        }
        scheduleWork()
        applied
    }

    /**
     * First half of a server switch, before its marker: the current registration is revoked and the next instance is a
     * new topic. Throws when that cannot be committed; the switch must not go on without it.
     */
    suspend fun prepareSwitch() = locked {
        if (enabled()) {
            revoke(prefs, off = false)
            cleared()
        }
        runCatching { unregisterRevoked() }.onFailure(::logFailure) // the next sync tries again
        Unit
    }

    /**
     * The one job: unregisters what was revoked, registers (again: the connector keeps the token, and a subscription the
     * distributor lost comes back), and keeps the server's record current. The record is read hourly, or when [force]d.
     * False when something is left to retry.
     */
    suspend fun sync(force: Boolean = false): Boolean = locked {
        try {
            unregisterRevoked()
            if (!enabled()) return@locked true
            if (allowed() == null) {
                revoke(prefs, off = true) // the distributor was uninstalled
                cleared()
                unregisterRevoked()
                return@locked true
            }
            register()
            val a = api() ?: return@locked false
            withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                verify(a, force)
                publish(a)
            } ?: throw IOException("push record request timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(e)
            false
        }
    }

    /** Recomputes the shown state in turn with the operations. */
    suspend fun refreshNow() = locked {}

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                block()
            } finally {
                state.value = compute()
            }
        }
    }

    private fun enabled() = prefs.getBoolean(Keys.ENABLED, false)

    /** The first installed distributor of the policy, in its order; read at every use. */
    private fun allowed(): String? = port.distributors(context).let { installed -> policy.distributors(context).firstOrNull { it in installed } }

    private fun register() {
        allowed()?.let { port.register(context, it, instanceOf(prefs)) }
    }

    private fun unregisterRevoked() {
        val pending = revocationsOf(prefs)
        if (pending.isEmpty()) return
        for (instance in pending) if (instance != instanceOf(prefs)) port.unregister(context, instance)
        prefs.write { remove(Keys.REVOKE) }
    }

    /** Hourly: is the record still there and hidden? */
    private suspend fun verify(a: RecordApi, force: Boolean) {
        val record = prefs.getString(Keys.RECORD, null) ?: return
        val last = prefs.getLong(Keys.VERIFIED_AT, 0)
        if (!force && prefs.contains(Keys.VERIFIED_AT) && clock() - last in 0 until VERIFY_EVERY_MS) return
        val row = a.read(record) // a read that throws proves nothing: the last proof stands
        if (row == null) {
            prefs.write { remove(Keys.RECORD).remove(Keys.VERIFIED_AT) }
            return
        }
        if (!row.hidden || row.pinned) {
            prefs.write { remove(Keys.VERIFIED_AT) } // first: a failed hide must not show as On
            a.hide(record)
        }
        prefs.write { putLong(Keys.VERIFIED_AT, clock()) }
    }

    /** Puts the distributor's endpoint into a record, when none holds it or the record is 30 days old. True when done. */
    private suspend fun publish(a: RecordApi): Boolean {
        val target = prefs.getString(Keys.ENDPOINT_NEW, null) // none yet: its arrival schedules the job
        if (target != null) {
            val checked = checkEndpoint(target, policy.origins(context), policy.loopbackOrigin(context))
            val endpoint = checked.url ?: return refused("endpoint refused: ${checked.reason}")
            val current = prefs.contains(Keys.RECORD) && prefs.getString(Keys.ENDPOINT, null) == endpoint &&
                clock() - prefs.getLong(Keys.PUBLISHED_AT, 0) in 0 until ROTATE_AFTER_MS
            if (!current) create(a, endpoint)
        }
        prefs.write { remove(Keys.FAILED) }
        return true
    }

    private suspend fun create(a: RecordApi, endpoint: String) {
        // An unfinished create of the same endpoint is finished under its id, so a lost answer leaves one record.
        var id = prefs.getString(Keys.PENDING_ID, null)?.takeIf { prefs.getString(Keys.PENDING_ENDPOINT, null) == endpoint } ?: reserve(endpoint)
        // The form `<id> op-<16 hex>`, the same for every try of one id.
        fun title(id: String) = "$id op-%016x".format(id.hashCode().toLong() and 0xffffffffL)
        val prompt = buildJsonObject { put("v", 1); put("endpoint", endpoint) }.toString()
        try {
            a.create(id, title(id), prompt)
        } catch (e: ApiError.Conflict) {
            if (e.code != "session_deleted") throw e
            id = reserve(endpoint) // retired: never reused
            a.create(id, title(id), prompt)
        }
        a.hide(id)
        prefs.write {
            putString(Keys.RECORD, id).putString(Keys.RECORD_TITLE, title(id)).putString(Keys.ENDPOINT, endpoint)
            putLong(Keys.PUBLISHED_AT, clock()).putLong(Keys.VERIFIED_AT, clock()) // created and hidden: proven
            remove(Keys.PENDING_ID).remove(Keys.PENDING_ENDPOINT)
        }
    }

    private fun reserve(endpoint: String): String {
        val seq = prefs.getInt(Keys.SEQ, 0) + 1
        val install = prefs.getString(Keys.INSTALL_ID, null) ?: UUID.randomUUID().toString()
        val id = recordId(install, seq)
        prefs.write {
            putString(Keys.INSTALL_ID, install).putInt(Keys.SEQ, seq)
            putString(Keys.PENDING_ID, id).putString(Keys.PENDING_ENDPOINT, endpoint)
        }
        return id
    }

    private fun refused(reason: String): Boolean {
        Log.w(TAG, "Push not published: $reason")
        prefs.write { putBoolean(Keys.FAILED, true) }
        return false
    }

    // A server that is only unreachable (a proxy's 502 and 504 included) proves nothing while the last proof stands.
    private fun failed(e: Exception) {
        logFailure(e)
        val unreachable = e is ApiError.Network || e is ApiError.Unavailable || e is IOException ||
            (e is ApiError.Http && e.status in setOf(502, 504))
        if (enabled() && (!unreachable || !prefs.contains(Keys.VERIFIED_AT))) runCatching { prefs.write { putBoolean(Keys.FAILED, true) } }
    }

    private fun compute(): PushState {
        val distributor = allowed()
        if (!enabled()) return if (distributor == null) PushState.NoDistributor else PushState.Off
        val shown = distributor ?: NTFY_PACKAGE
        val endpoint = prefs.getString(Keys.ENDPOINT, null)
        return when {
            prefs.contains(Keys.FAILED) -> PushState.ServerError(shown)
            !prefs.contains(Keys.RECORD) -> PushState.Registering
            !prefs.contains(Keys.VERIFIED_AT) -> PushState.ServerError(shown) // the server last said the record is not usable
            prefs.contains(Keys.PENDING_ID) || endpoint == null || endpoint != prefs.getString(Keys.ENDPOINT_NEW, null) -> PushState.Registering
            validateEndpoint(endpoint, policy.origins(context), policy.loopbackOrigin(context)) != null -> PushState.On(shown)
            else -> PushState.ServerError(shown) // the running policy refuses the stored endpoint
        }
    }

    // Server and transport text can carry the endpoint or ids: only the class name is ever logged.
    private fun logFailure(e: Throwable) = Log.w(TAG, "Push step failed: ${e.javaClass.name}")
}
