package pl.rycerz.apofis.notify

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.apofis.OPEN_CHAT
import pl.rycerz.apofis.R
import pl.rycerz.apofis.sync.isTemporaryKey
import pl.rycerz.apofis.db.AppDatabase
import pl.rycerz.apofis.db.NoticeStateEntity

const val CHANNEL_REPLIES = "replies"
const val CHANNEL_ANSWERS = "answers"
private const val ID = 1 // one notification per chat: the tag is the chat key, so no two keys can collide
private const val SILENT_GROUP = "silent"
// What a posted notification stands for, read back for exact cancellation.
private const val EXTRA_EPOCH = "pl.rycerz.apofis.epoch"
private const val EXTRA_RUN = "pl.rycerz.apofis.run"
private const val EXTRA_KIND = "pl.rycerz.apofis.kind"

enum class Notice { FINISHED, FAILED, MESSAGE, NEEDS_ANSWER }

/** Where run state hands verified events; [generation] is the connection epoch the event came from. */
fun interface NoticeSink {
    suspend fun notice(sessionKey: String, runId: String, runStartedAt: Long, notice: Notice, eventId: String, generation: Long, replay: Boolean)
}

/** The tap target of a chat's notification; also the PendingIntent's identity, so each chat has its own. */
@SuppressLint("UseKtx") // androidx.core is not a direct dependency
fun chatUri(generation: Long, sessionKey: String): Uri = Uri.parse("apofis://chat/$generation/" + Uri.encode(sessionKey))

/** Creates both channels (private on the lock screen), or renames them in the current language; user settings are kept. */
fun ensureChannels(context: Context) {
    fun channel(id: String, name: Int, importance: Int) = NotificationChannel(id, context.getString(name), importance).apply {
        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
    }
    context.getSystemService(NotificationManager::class.java).createNotificationChannels(
        listOf(
            channel(CHANNEL_REPLIES, R.string.notif_channel_replies, NotificationManager.IMPORTANCE_DEFAULT),
            channel(CHANNEL_ANSWERS, R.string.notif_channel_answers, NotificationManager.IMPORTANCE_HIGH),
        ),
    )
}

private val TERMINAL = setOf("completed", "failed", "cancelled", "interrupted")

/**
 * Posts one generic notification per chat from verified run state, never from a push.
 *
 * Every operation runs one at a time, in call order, off the main thread. Each one reads the current connection epoch
 * when it acts and does nothing on a mismatch but remove its own stale row or notification; a switch commits the new
 * epoch in its own turn, so nothing can pass the check and post after it. Per chat, an event of an older run (start
 * time, then id) is dropped, a finish replaces its own run's request, nothing of a run follows its finish, and the
 * stored event id tells what was told already, shown or not.
 */
class Notifier(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val db: AppDatabase,
    private val generation: () -> Long,
    private val isVisible: (key: String) -> Boolean,
    private val scope: CoroutineScope,
) : NoticeSink {
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val turn = Mutex()

    /** Test-only: runs right before a post, after every check. */
    internal var beforePost: suspend () -> Unit = {}

    init {
        // A chat hidden, deleted or evicted takes its notification with it.
        scope.launch { db.invalidationTracker.createFlow("SessionEntity", emitInitialState = false).collect { logged { sweep() } } }
    }

    private suspend fun <T> inTurn(block: suspend () -> T): T = turn.withLock { withContext(Dispatchers.IO) { block() } }

    /** [inTurn] for a caller that cannot act on a failure. */
    private suspend fun logged(block: suspend () -> Unit) {
        try {
            inTurn(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Apofis", "Notice failed: ${e.javaClass.name}")
        }
    }

    /** Returns once every operation called before has run; for tests. */
    internal suspend fun idle() = turn.withLock {}

    /** Never throws: a finish that failed stays in the outbox, a request is read again by the next check. */
    override suspend fun notice(sessionKey: String, runId: String, runStartedAt: Long, notice: Notice, eventId: String, generation: Long, replay: Boolean) {
        val e = NoticeStateEntity(sessionKey, generation, runStartedAt, runId, notice.name, eventId)
        logged { if (notice == Notice.NEEDS_ANSWER) request(e) else finish(e, replay) }
    }

    /** No request of [runId] is pending: its shown one goes. */
    suspend fun clearNeedsAnswer(sessionKey: String, runId: String, generation: Long) = inTurn {
        if (generation != generation()) return@inTurn
        nm.activeNotifications
            .filter { it.tag == sessionKey && it.extra(EXTRA_KIND) == Notice.NEEDS_ANSWER.name && it.extra(EXTRA_RUN) == runId && it.epoch() == generation }
            .forEach { nm.cancel(sessionKey, it.id) }
    }

    /** Cleanup that reads nothing about chats: rows and notifications of another epoch. Safe while disconnected. */
    suspend fun cleanup() = inTurn {
        val current = generation()
        db.noticeOutboxDao().deleteOlder(current)
        nm.activeNotifications.filter { it.epoch() != current }.forEach { nm.cancel(it.tag, it.id) }
    }

    /**
     * On the connected path, at start and at every background check: stale notifications go, then every outbox row of
     * the current epoch is posted silently, oldest run first. Only while [epoch], the caller's connection, is still the
     * current one; otherwise nothing at all.
     */
    suspend fun replayOutbox(epoch: Long) = inTurn {
        if (epoch != generation()) return@inTurn
        sweep()
        for (row in db.noticeOutboxDao().all(epoch)) {
            finish(NoticeStateEntity(row.sessionKey, row.generation, row.runStartedAt, row.runId, row.notice, row.eventId), replay = true)
        }
    }

    /** The chat ([generation], [sessionKey]) was opened: its notification goes. */
    fun cancel(sessionKey: String, generation: Long) {
        // Undispatched: it takes its place in the order before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { inTurn { if (generation == generation()) nm.cancel(sessionKey, ID) } }
    }

    /** A server switch: [bump] commits the new epoch, then every notification, row and order goes. */
    suspend fun switchEpoch(bump: () -> Unit) = inTurn {
        bump()
        nm.cancelAll()
        db.noticeOutboxDao().clear()
        db.noticeStateDao().clear()
    }

    /** Notifications of another epoch or of a chat that is gone or hidden go, and requests of runs no longer stored. */
    private suspend fun sweep() {
        val current = generation()
        db.noticeOutboxDao().deleteOlder(current)
        db.noticeStateDao().deleteStale(current)
        for (sbn in nm.activeNotifications) {
            val key = sbn.tag ?: continue
            val runGone = sbn.extra(EXTRA_KIND) == Notice.NEEDS_ANSWER.name && db.activeRunDao().get(sbn.extra(EXTRA_RUN).orEmpty()) == null
            if (sbn.epoch() != current || db.sessionDao().get(key)?.hidden != false || runGone) nm.cancel(key, sbn.id)
        }
    }

    /** A chat that may be named: on this phone and not hidden. */
    private suspend fun title(key: String): String? =
        db.sessionDao().get(key)?.takeIf { !it.hidden }?.let {
            if (isTemporaryKey(it.key)) context.getString(R.string.chat_temporary_title) else it.title?.takeIf(String::isNotBlank) ?: context.getString(R.string.chat_new_title)
        }

    private fun StatusBarNotification.extra(name: String) = notification.extras.getString(name)
    private fun StatusBarNotification.epoch() = notification.extras.getLong(EXTRA_EPOCH, -1)

    /** [e] is of an older run than its chat's last one, follows its run's finish, or was told already. */
    private suspend fun stale(e: NoticeStateEntity): Boolean {
        val s = db.noticeStateDao().get(e.sessionKey)?.takeIf { it.generation == e.generation } ?: return false
        val order = compareValuesBy(e, s, NoticeStateEntity::runStartedAt, NoticeStateEntity::runId)
        return order < 0 || order == 0 && (s.notice != Notice.NEEDS_ANSWER.name || s.eventId == e.eventId)
    }

    /** Posts [e], or takes the chat's notification down when [e] may not be shown: it is superseded either way. */
    private suspend fun show(e: NoticeStateEntity, silent: Boolean) {
        val title = title(e.sessionKey) // read with the other checks, right before the post
        if (title != null && !isVisible(e.sessionKey) && allowed(Notice.valueOf(e.notice))) post(e, title, silent)
        else nm.cancel(e.sessionKey, ID)
    }

    /** A finish: posted or suppressed, then its order written with the removal of its row. */
    private suspend fun finish(e: NoticeStateEntity, replay: Boolean) {
        if (e.generation != generation() || stale(e)) return db.noticeOutboxDao().delete(e.generation, e.eventId)
        show(e, silent = replay)
        db.withTransaction {
            db.noticeStateDao().upsert(e)
            db.noticeOutboxDao().delete(e.generation, e.eventId)
        }
    }

    /** A request of a run still stored and not ended: recorded only after the post returned, so a failed one is tried again. */
    private suspend fun request(e: NoticeStateEntity) {
        if (e.generation != generation()) return
        val status = db.activeRunDao().get(e.runId)?.status ?: return
        if (status in TERMINAL || stale(e)) return
        show(e, silent = false)
        db.noticeStateDao().upsert(e)
    }

    private fun allowed(notice: Notice): Boolean {
        val a = notificationAccess(context, prefs)
        val runtime = a.runtime == Runtime.GRANTED || a.runtime == Runtime.NOT_NEEDED
        return runtime && a.appEnabled && if (notice == Notice.NEEDS_ANSWER) a.answersEnabled else a.repliesEnabled
    }

    @SuppressLint("MissingPermission") // checked in [allowed], in the same turn
    private suspend fun post(e: NoticeStateEntity, title: String, silent: Boolean) {
        val notice = Notice.valueOf(e.notice)
        val channel = if (notice == Notice.NEEDS_ANSWER) CHANNEL_ANSWERS else CHANNEL_REPLIES
        val text = context.getString(
            when (notice) {
                Notice.FINISHED -> R.string.notif_reply_finished
                Notice.FAILED -> R.string.notif_reply_failed
                Notice.MESSAGE -> R.string.notif_new_message
                Notice.NEEDS_ANSWER -> R.string.notif_needs_answer
            },
        )
        // Through the non-exported alias: MainActivity opens a chat only for an intent aimed at it.
        val open = Intent(Intent.ACTION_VIEW, chatUri(e.generation, e.sessionKey)).setClassName(context, OPEN_CHAT)
        val public = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.lucide_bell)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notif_public))
            .build()
        val extras = Bundle().apply {
            putLong(EXTRA_EPOCH, e.generation)
            putString(EXTRA_RUN, e.runId)
            putString(EXTRA_KIND, e.notice)
        }
        val n = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.lucide_bell)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setExtras(extras)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        // Silent as NotificationCompat.setSilent does it: a group child that defers alerting to a summary that never exists.
        if (silent) n.setGroup(SILENT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        beforePost()
        nm.notify(e.sessionKey, ID, n.build())
    }
}
