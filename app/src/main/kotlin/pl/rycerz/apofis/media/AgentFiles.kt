package pl.rycerz.apofis.media

import android.database.SQLException
import android.os.SystemClock
import androidx.room.withTransaction
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import pl.rycerz.apofis.api.ApiError
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AgentFileEntity
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.images.ImageStore
import pl.rycerz.apofis.images.PICTURE_SUFFIXES
import pl.rycerz.apofis.media.AttachmentState.Bound
import pl.rycerz.apofis.media.AttachmentState.Failed
import pl.rycerz.apofis.media.AttachmentState.Loading
import pl.rycerz.apofis.media.AttachmentState.Off

private const val FRESH_MS = 600_000L
private val REPLY_KEY = Regex("r([0-9]+)")

/**
 * The picture add-on of one connection: its status (one shared ping, fresh for 10 minutes) and the pictures that stored
 * replies name. Collecting [Attachments.state] is the demand; at most two file requests run at a time. Logs nothing: a
 * path never reaches a log.
 */
class AgentFiles(
    private val api: HermesApi,
    private val db: AppDatabase,
    private val imageStore: ImageStore,
    private val scope: CoroutineScope,
    private val isOpen: () -> Boolean = { scope.isActive },
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    val status = MutableStateFlow(AddonStatus.CHECKING)

    /** Turning speech into text, and reading aloud, as the add-on last said; an answer that never came changes nothing. */
    val speech = MutableStateFlow(ServerSpeech.UNKNOWN)
    val voice = MutableStateFlow(ServerSpeech.UNKNOWN)
    @Volatile private var limits: AddonLimits? = null
    @Volatile private var settledAt = 0L
    @Volatile private var pinging = false

    /** Why a picture could not be fetched, until its Retry. */
    private val failed = MutableStateFlow<Map<Id, AttachmentState>>(emptyMap())
    private val slots = Semaphore(2) // the add-on serves two reads at a time

    private data class Id(val chat: String, val messageId: Long, val path: String)

    /** Null for any key that is not a stored reply's: `r` and its row id. */
    private fun idOf(chat: String, replyKey: String, path: String) =
        REPLY_KEY.matchEntire(replyKey)?.groupValues?.get(1)?.toLongOrNull()?.let { Id(chat, it, path) }

    /** Pings the add-on unless a ping is running; nothing on a closed connection. */
    @Synchronized
    fun check() {
        if (pinging || !isOpen()) return
        pinging = true
        status.value = AddonStatus.CHECKING
        scope.launch {
            val answer = api.mediaPing()
            limits = answer.limits
            answer.speech?.let { speech.value = it }
            answer.voice?.let { voice.value = it }
            settledAt = now()
            pinging = false
            status.value = answer.status
        }
    }

    /** As [check], when there is no answer yet, the last one failed, or it is no longer fresh. */
    fun checkIfStale() {
        val s = status.value
        if (s == AddonStatus.CHECKING || s == AddonStatus.ERROR || now() - settledAt >= FRESH_MS) check()
    }

    fun readyNow(): Boolean = isOpen() && status.value == AddonStatus.READY && now() - settledAt < FRESH_MS

    fun forChat(sessionKey: String): Attachments = object : Attachments {
        override fun state(replyKey: String, path: String) = stateOf(idOf(sessionKey, replyKey, path))

        override fun retry(replyKey: String, path: String) {
            val id = idOf(sessionKey, replyKey, path) ?: return
            scope.launch {
                db.agentFileDao().delete(id.chat, id.messageId, id.path) // a Retry on a stored picture: its copy is bad
                failed.update { it - id }
                if (status.value == AddonStatus.ERROR) check()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun stateOf(id: Id?): Flow<AttachmentState> {
        val format = id?.let { PICTURE_SUFFIXES[it.path.substringAfterLast('.').lowercase()] } ?: return flowOf(Off)
        val bound = db.agentFileDao().observe(id.chat).map { rows -> rows.firstOrNull { it.messageId == id.messageId && it.path == id.path }?.digest }
        return combine(bound, failed.map { it[id] }, status) { digest, failure, s ->
            val offer = limits
            when {
                digest != null -> Bound(digest)
                s == AddonStatus.NEEDED || s == AddonStatus.NOT_READY || s == AddonStatus.APP_OLD -> Off
                failure != null -> failure
                s == AddonStatus.ERROR -> Failed
                s == AddonStatus.CHECKING || offer == null -> Loading
                format !in offer.types -> Off
                else -> null // to be fetched
            }
        }
            .distinctUntilChanged()
            .onStart { checkIfStale() }
            .transformLatest {
                if (it != null) {
                    emit(it)
                } else {
                    emit(Loading)
                    load(id) // cancelled when the row leaves or what it shows changes
                }
            }
            .catch { emit(Failed) }
    }

    private suspend fun load(id: Id) = slots.withPermit {
        try {
            val file = api.mediaFile(id.path, limits ?: return@withPermit)
            val digest = imageStore.put(file.bytes, isOpen) ?: return@withPermit
            // A switch closes the connection before it clears the tables, so a row written here is cleared or refused.
            db.withTransaction { if (isOpen()) db.agentFileDao().insert(AgentFileEntity(id.chat, id.messageId, id.path, digest)) }
        } catch (e: ApiError) {
            val http = e as? ApiError.Http
            val gone = http?.status == 404 && http.code == "file_unavailable"
            fail(
                id,
                when {
                    gone -> AttachmentState.Unavailable
                    http?.status == 413 -> AttachmentState.TooLarge
                    http?.status == 415 -> AttachmentState.NotPicture
                    else -> Failed
                },
            )
            if (http?.status == 404 && !gone) check() // the route itself may be gone
        } catch (_: IOException) {
            fail(id, Failed)
        } catch (_: SQLException) {
            fail(id, Failed)
        }
    }

    private fun fail(id: Id, why: AttachmentState) = failed.update { it + (id to why) }
}
