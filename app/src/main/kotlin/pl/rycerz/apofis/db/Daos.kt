package pl.rycerz.apofis.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One lower-case hex digit, for the GLOB of [MINTED_SUFFIX]. */
private const val H = "[0-9a-f]"

/**
 * The 36 characters newSessionId() puts after "apofis-": UUID.randomUUID().toString(), lower-case, version 4 (a literal
 * 4) and variant 10 (8, 9, a or b), as a GLOB pattern with literal hyphens and no `*` or `?`.
 */
private const val MINTED_SUFFIX = H + H + H + H + H + H + H + H + "-" + H + H + H + H + "-4" + H + H + H + "-[89ab]" + H + H + H +
    "-" + H + H + H + H + H + H + H + H + H + H + H + H

/**
 * True for a SessionEntity row this app minted locally that holds nothing. Over the
 * unaliased table, so the list projection, the candidate read and a later conditional DELETE use these exact words.
 * Row terms come first: a server-backed row fails at the first one, so the correlated reads run only for local rows.
 * Prefixes compare literally and case-sensitively (substr and =, never LIKE); the rest of the key is exactly the
 * lower-case UUID-v4 that newSessionId() mints (GLOB, case-sensitive, no wildcard) and the key is 43 bytes. Every other
 * table that can hold something of a chat must hold no row of its key: a message row (also at messageCount 0), a pending
 * send in any state, a run, an outcome, either binding alone, either notice alone.
 */
internal const val PRISTINE = "(SessionEntity.existsOnServer = 0 AND SessionEntity.createStarted = 0" +
    " AND SessionEntity.messageCount = 0 AND SessionEntity.title IS NULL AND SessionEntity.preview IS NULL" +
    " AND SessionEntity.lastActiveAt IS NULL AND SessionEntity.model IS NULL AND SessionEntity.provider IS NULL" +
    " AND SessionEntity.reasoning IS NULL AND SessionEntity.fast IS NULL" +
    " AND SessionEntity.hidden = 0 AND SessionEntity.archived = 0 AND SessionEntity.pinned = 0 AND SessionEntity.stale = 0" +
    " AND SessionEntity.currentId = SessionEntity.`key` AND SessionEntity.lineageIds = ''" +
    " AND length(CAST(SessionEntity.`key` AS BLOB)) = 43 AND substr(SessionEntity.`key`, 1, 7) = 'apofis-'" +
    " AND substr(SessionEntity.`key`, 8) GLOB '" + MINTED_SUFFIX + "'" +
    " AND substr(SessionEntity.`key`, 1, 11) <> 'apofis-tmp-' AND substr(SessionEntity.`key`, 1, 12) <> 'apofis-push-'" +
    " AND substr(SessionEntity.`key`, 1, 13) <> 'apofis-probe-'" +
    " AND NOT EXISTS (SELECT 1 FROM MessageEntity WHERE MessageEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM PendingSendEntity WHERE PendingSendEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM ActiveRunEntity WHERE ActiveRunEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM ReplyOutcomeEntity WHERE ReplyOutcomeEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM ImageBindingEntity WHERE ImageBindingEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM AgentFileEntity WHERE AgentFileEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM NoticeOutboxEntity WHERE NoticeOutboxEntity.sessionKey = SessionEntity.`key`)" +
    " AND NOT EXISTS (SELECT 1 FROM NoticeStateEntity WHERE NoticeStateEntity.sessionKey = SessionEntity.`key`))"

/** The drawer's list read: the visible, non-archived rows in the order of [SessionDao.observe], each with PRISTINE. */
internal const val LISTING = "SELECT SessionEntity.*, CASE WHEN " + PRISTINE + " THEN 1 ELSE 0 END AS pristine FROM SessionEntity" +
    " WHERE archived = 0 AND hidden = 0 ORDER BY pinned DESC, COALESCE(lastActiveAt, startedAt) DESC"

/** Blank candidates: PRISTINE rows, newest start first, the key breaking ties, so every caller sees one order. */
internal const val BLANKS = "SELECT `key` FROM SessionEntity WHERE " + PRISTINE + " ORDER BY startedAt DESC, `key` DESC"

/** Every table LISTING reads: a change of any of them reads the list again. */
internal val LISTING_TABLES = arrayOf(
    "SessionEntity", "MessageEntity", "PendingSendEntity", "ActiveRunEntity", "ReplyOutcomeEntity",
    "ImageBindingEntity", "AgentFileEntity", "NoticeOutboxEntity", "NoticeStateEntity",
)

/** Chats this phone has a run in, or a message on its way to one: that run's end tells about them. */
private const val BUSY = "SELECT sessionKey FROM ActiveRunEntity UNION SELECT sessionKey FROM PendingSendEntity WHERE state != 'failed'"

/** One row of the drawer's list and whether PRISTINE holds for it, from the same SELECT. */
data class SessionListing(@Embedded val session: SessionEntity, val pristine: Boolean)

/** A model some chat of this phone was set to. */
data class UsedModel(val model: String, val provider: String)

@Dao
interface SessionDao {
    // Sessions never active sort by their start time. Hidden rows are kept only for their unsent work, never shown.
    @Query("SELECT * FROM SessionEntity WHERE archived = :archived AND hidden = 0 ORDER BY pinned DESC, COALESCE(lastActiveAt, startedAt) DESC")
    fun observe(archived: Boolean): Flow<List<SessionEntity>>

    @Query("SELECT * FROM SessionEntity")
    suspend fun all(): List<SessionEntity>

    @Query(LISTING)
    suspend fun listing(): List<SessionListing>

    @Query(BLANKS)
    suspend fun pristineKeys(): List<String>

    @Query("UPDATE SessionEntity SET startedAt = :at WHERE `key` = :key AND " + PRISTINE)
    suspend fun restamp(key: String, at: Double): Int

    /** The send queue's marks around creating a chat on the server: each changes only what it names, so a choice made meanwhile stays. */
    @Query("UPDATE SessionEntity SET createStarted = 1 WHERE `key` = :key")
    suspend fun setCreateStarted(key: String)

    @Query("UPDATE SessionEntity SET existsOnServer = 1, title = :title WHERE `key` = :key")
    suspend fun setCreated(key: String, title: String?)

    /** True once a list of this server was stored: only then can a chat be new. */
    @Query("SELECT EXISTS(SELECT 1 FROM SessionEntity WHERE toldAt IS NOT NULL)")
    suspend fun listed(): Boolean

    /** The listed chats that moved after the time they were told up to, the longest unmoved first; none that is [BUSY]. */
    @Query(
        "SELECT * FROM SessionEntity WHERE existsOnServer = 1 AND hidden = 0 AND archived = 0 AND lastActiveAt > toldAt" +
            " AND `key` NOT IN (" + BUSY + ") ORDER BY lastActiveAt",
    )
    suspend fun untold(): List<SessionEntity>

    @Query(BUSY)
    suspend fun busyKeys(): List<String>

    /** Never moves back, and never starts: a chat no stored list had yet gets its baseline from the next one. */
    @Query("UPDATE SessionEntity SET toldAt = :at WHERE `key` = :key AND toldAt < :at")
    suspend fun setTold(key: String, at: Double)

    @Query("UPDATE SessionEntity SET toldAt = NULL WHERE `key` = :key")
    suspend fun forgetTold(key: String)

    /** The models this phone's chats were set to, each once, by the latest activity of a chat that has it. */
    @Query(
        "SELECT model, provider FROM SessionEntity WHERE model IS NOT NULL AND provider IS NOT NULL" +
            " GROUP BY provider, model ORDER BY MAX(COALESCE(lastActiveAt, startedAt)) DESC",
    )
    suspend fun usedModels(): List<UsedModel>

    @Query("SELECT * FROM SessionEntity WHERE `key` = :key")
    suspend fun get(key: String): SessionEntity?

    @Query("SELECT * FROM SessionEntity WHERE `key` = :key")
    fun observeOne(key: String): Flow<SessionEntity?>

    // instr instead of LIKE: server ids contain '_', which LIKE treats as a wildcard.
    @Query(
        "SELECT * FROM SessionEntity WHERE :id != '' AND (`key` = :id OR currentId = :id " +
            "OR (instr(:id, ',') = 0 AND instr(',' || lineageIds || ',', ',' || :id || ',') > 0)) LIMIT 1",
    )
    suspend fun findByAnyId(id: String): SessionEntity?

    @Upsert
    suspend fun upsert(s: SessionEntity)

    /** User deletion: removes the session and everything that belongs to it, unsent messages included. */
    @Transaction
    suspend fun delete(key: String) {
        deleteRow(key)
        deleteMessages(key)
        deletePendingSends(key)
        deleteActiveRuns(key)
        deleteReplyOutcomes(key)
    }

    /**
     * Upserts [rows] and evicts every server-backed session not among them, with its cached
     * messages and outcomes. Sessions not yet created on the server, and sessions that still
     * have a pending send or an active run, are kept so a sync never loses unsent messages.
     */
    @Transaction
    suspend fun replaceServerSessions(rows: List<SessionEntity>) {
        upsertAll(rows)
        val keep = rows.mapTo(HashSet()) { it.key }
        evictableKeys().filterNot { it in keep }.forEach {
            deleteRow(it)
            deleteMessages(it)
            deleteReplyOutcomes(it)
        }
    }

    @Upsert
    suspend fun upsertAll(rows: List<SessionEntity>)

    /**
     * A new chat's row, the replacement `ChatRepository.deleteNeverSent` inserts: a key that is taken aborts the
     * statement, so the surrounding transaction rolls back; it never replaces that chat.
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNew(row: SessionEntity)

    @Query(
        "SELECT `key` FROM SessionEntity WHERE existsOnServer = 1 " +
            "AND `key` NOT IN (SELECT sessionKey FROM PendingSendEntity) " +
            "AND `key` NOT IN (SELECT sessionKey FROM ActiveRunEntity)",
    )
    suspend fun evictableKeys(): List<String>

    /** Sessions that [replaceServerSessions] never evicts: those with a pending send or an active run. */
    @Query("SELECT sessionKey FROM PendingSendEntity UNION SELECT sessionKey FROM ActiveRunEntity")
    suspend fun retainedKeys(): List<String>

    @Query("DELETE FROM SessionEntity WHERE `key` = :key")
    suspend fun deleteRow(key: String)

    @Query("DELETE FROM MessageEntity WHERE sessionKey = :key")
    suspend fun deleteMessages(key: String)

    @Query("DELETE FROM PendingSendEntity WHERE sessionKey = :key")
    suspend fun deletePendingSends(key: String)

    @Query("DELETE FROM ActiveRunEntity WHERE sessionKey = :key")
    suspend fun deleteActiveRuns(key: String)

    @Query("DELETE FROM ReplyOutcomeEntity WHERE sessionKey = :key")
    suspend fun deleteReplyOutcomes(key: String)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM MessageEntity WHERE sessionKey = :sessionKey ORDER BY position")
    fun observe(sessionKey: String): Flow<List<MessageEntity>>

    @Transaction
    suspend fun replaceSession(sessionKey: String, rows: List<MessageEntity>) {
        require(rows.all { it.sessionKey == sessionKey }) { "rows must all belong to $sessionKey" }
        deleteSession(sessionKey)
        insertAll(rows)
    }

    @Query("SELECT * FROM MessageEntity WHERE sessionKey = :sessionKey ORDER BY position")
    suspend fun rows(sessionKey: String): List<MessageEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM MessageEntity WHERE sessionKey = :sessionKey)")
    suspend fun hasRows(sessionKey: String): Boolean

    @Query("SELECT * FROM MessageEntity WHERE sessionKey = :sessionKey AND role = 'user' ORDER BY position")
    suspend fun userRows(sessionKey: String): List<MessageEntity>

    @Query("SELECT MAX(id) FROM MessageEntity WHERE sessionKey = :sessionKey")
    suspend fun maxId(sessionKey: String): Long?

    @Query("DELETE FROM MessageEntity WHERE sessionKey = :sessionKey")
    suspend fun deleteSession(sessionKey: String)

    @Insert
    suspend fun insertAll(rows: List<MessageEntity>)
}

@Dao
interface PendingSendDao {
    @Query("SELECT * FROM PendingSendEntity WHERE sessionKey = :sessionKey ORDER BY createdAt")
    fun observe(sessionKey: String): Flow<List<PendingSendEntity>>

    @Query("SELECT * FROM PendingSendEntity WHERE sessionKey = :sessionKey ORDER BY createdAt")
    suspend fun rows(sessionKey: String): List<PendingSendEntity>

    @Query("SELECT * FROM PendingSendEntity WHERE state = 'queued' ORDER BY createdAt")
    suspend fun allQueued(): List<PendingSendEntity>

    /** Work a drain has left: a queued send, or a stored steer not yet sent (deferred while its chat is being deleted). */
    @Query("SELECT EXISTS(SELECT 1 FROM PendingSendEntity WHERE state = 'queued' OR (state = 'steering' AND attempted = 0))")
    suspend fun needsDrain(): Boolean

    @Query("SELECT * FROM PendingSendEntity WHERE state = :state ORDER BY createdAt")
    suspend fun withState(state: String): List<PendingSendEntity>

    @Query("SELECT * FROM PendingSendEntity WHERE idempotencyKey = :idempotencyKey")
    suspend fun get(idempotencyKey: String): PendingSendEntity?

    /** Sessions with a run in progress: a send already started, or an active run. */
    @Query("SELECT sessionKey FROM PendingSendEntity WHERE state = 'sending' UNION SELECT sessionKey FROM ActiveRunEntity")
    suspend fun busySessionKeys(): List<String>

    @Upsert
    suspend fun upsert(p: PendingSendEntity)

    /**
     * The API key changed: Hermes scopes idempotency keys by API key, so a send the old key may have started could run
     * again under the new one. Each such send waits for the user's confirmation (unconfirmed); rows that already need it stay.
     */
    @Query(
        "UPDATE PendingSendEntity SET state = 'failed', error = 'unconfirmed', runId = NULL WHERE attempted = 1 " +
            "AND state IN ('queued', 'failed') AND (error IS NULL OR error NOT IN ('steer_uncertain', 'expired_uncertain'))",
    )
    suspend fun quarantineAttempted()

    /** Changes the row only if it still exists (never recreates a deleted one); returns the rows changed. */
    @Update
    suspend fun update(p: PendingSendEntity): Int

    @Query("DELETE FROM PendingSendEntity WHERE idempotencyKey = :idempotencyKey")
    suspend fun delete(idempotencyKey: String): Int

    /**
     * The send that started the run and the steers delivered to it. Failed steers have no run id, and a steer cut off
     * mid-request (still `steering`) may not have been delivered, so neither is listed.
     */
    @Query("SELECT * FROM PendingSendEntity WHERE runId = :runId AND state IN ('sending', 'steered') ORDER BY createdAt")
    suspend fun forRun(runId: String): List<PendingSendEntity>

    /** The images column of every row (empty for a text send), for the image GC. */
    @Query("SELECT images FROM PendingSendEntity")
    suspend fun allImages(): List<String>
}

@Dao
interface ImageBindingDao {
    @Upsert
    suspend fun upsert(b: ImageBindingEntity)

    @Query("SELECT * FROM ImageBindingEntity WHERE sessionKey = :sessionKey ORDER BY messageId")
    suspend fun forSession(sessionKey: String): List<ImageBindingEntity>

    @Query("DELETE FROM ImageBindingEntity WHERE sessionKey = :sessionKey AND messageId = :messageId")
    suspend fun delete(sessionKey: String, messageId: Long)

    @Query("SELECT digests FROM ImageBindingEntity")
    suspend fun allDigests(): List<String>

    /** A binding lives as long as its chat row. */
    @Query("DELETE FROM ImageBindingEntity WHERE sessionKey NOT IN (SELECT `key` FROM SessionEntity)")
    suspend fun deleteOrphans()
}

@Dao
interface AgentFileDao {
    @Query("SELECT * FROM AgentFileEntity WHERE sessionKey = :sessionKey ORDER BY messageId, path")
    fun observe(sessionKey: String): Flow<List<AgentFileEntity>>

    @Query("SELECT * FROM AgentFileEntity WHERE sessionKey = :sessionKey AND messageId = :messageId AND path = :path")
    suspend fun get(sessionKey: String, messageId: Long, path: String): AgentFileEntity?

    /** An existing binding wins: bindings are never refreshed. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(f: AgentFileEntity)

    /** Deletes the binding only while it still holds [digest]; returns the rows deleted, 0 or 1. */
    @Query("DELETE FROM AgentFileEntity WHERE sessionKey = :sessionKey AND messageId = :messageId AND path = :path AND digest = :digest")
    suspend fun deleteIf(sessionKey: String, messageId: Long, path: String, digest: String): Int

    @Query("SELECT digest FROM AgentFileEntity")
    suspend fun digests(): List<String>

    /** A binding lives as long as its chat row. */
    @Query("DELETE FROM AgentFileEntity WHERE sessionKey NOT IN (SELECT `key` FROM SessionEntity)")
    suspend fun deleteOrphans()
}

@Dao
interface ActiveRunDao {
    @Query("SELECT * FROM ActiveRunEntity ORDER BY startedAt")
    fun observeAll(): Flow<List<ActiveRunEntity>>

    @Query("SELECT * FROM ActiveRunEntity ORDER BY startedAt")
    suspend fun all(): List<ActiveRunEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM ActiveRunEntity)")
    suspend fun any(): Boolean

    @Query("SELECT * FROM ActiveRunEntity WHERE runId = :runId")
    suspend fun get(runId: String): ActiveRunEntity?

    @Query("SELECT * FROM ActiveRunEntity WHERE sessionKey = :sessionKey ORDER BY startedAt DESC LIMIT 1")
    suspend fun forSession(sessionKey: String): ActiveRunEntity?

    @Query("SELECT * FROM ActiveRunEntity WHERE sessionKey = :sessionKey ORDER BY startedAt")
    suspend fun allForSession(sessionKey: String): List<ActiveRunEntity>

    /** Active runs of chats with a queued send: the runs that send waits for. */
    @Query("SELECT runId FROM ActiveRunEntity WHERE sessionKey IN (SELECT sessionKey FROM PendingSendEntity WHERE state = 'queued')")
    suspend fun blockingQueued(): List<String>

    @Upsert
    suspend fun upsert(r: ActiveRunEntity)

    @Query("DELETE FROM ActiveRunEntity WHERE runId = :runId")
    suspend fun delete(runId: String)

    /** Never moves backwards and never recreates a finished run's row. */
    @Query("UPDATE ActiveRunEntity SET lastSeq = :seq WHERE runId = :runId AND (lastSeq IS NULL OR lastSeq < :seq)")
    suspend fun updateLastSeq(runId: String, seq: Long)

    /** Never moves a run back from a terminal status: the first terminal status stored is final. */
    @Query("UPDATE ActiveRunEntity SET status = :status WHERE runId = :runId AND status NOT IN ('completed', 'failed', 'cancelled', 'interrupted')")
    suspend fun setStatus(runId: String, status: String)

    @Query("SELECT status FROM ActiveRunEntity WHERE runId = :runId")
    suspend fun status(runId: String): String?

    /**
     * The conditional [setStatus] and the row's status after it (null: the row is gone) as one transaction: it either
     * commits and returns what the row holds, or throws with nothing committed.
     */
    @Transaction
    suspend fun storeStatus(runId: String, status: String): String? {
        setStatus(runId, status)
        return status(runId)
    }

    @Query("UPDATE ActiveRunEntity SET stopRequested = 1 WHERE runId = :runId")
    suspend fun setStopRequested(runId: String)

    @Query("UPDATE ActiveRunEntity SET stopRequested = 0 WHERE runId = :runId")
    suspend fun clearStopRequested(runId: String)

    @Query("UPDATE ActiveRunEntity SET polling = 1 WHERE runId = :runId")
    suspend fun setPolling(runId: String)
}

@Dao
interface ReplyOutcomeDao {
    @Query("SELECT * FROM ReplyOutcomeEntity WHERE sessionKey = :sessionKey ORDER BY afterMessageId")
    fun observe(sessionKey: String): Flow<List<ReplyOutcomeEntity>>

    @Query("SELECT * FROM ReplyOutcomeEntity WHERE sessionKey = :sessionKey ORDER BY afterMessageId")
    suspend fun rows(sessionKey: String): List<ReplyOutcomeEntity>

    @Upsert
    suspend fun upsert(o: ReplyOutcomeEntity)
}

@Dao
interface NoticeOutboxDao {
    @Query("SELECT * FROM NoticeOutboxEntity WHERE generation = :generation ORDER BY runStartedAt, runId")
    suspend fun all(generation: Long): List<NoticeOutboxEntity>

    @Query("SELECT * FROM NoticeOutboxEntity WHERE generation = :generation AND eventId = :eventId")
    suspend fun get(generation: Long, eventId: String): NoticeOutboxEntity?

    @Upsert
    suspend fun upsert(row: NoticeOutboxEntity)

    @Query("DELETE FROM NoticeOutboxEntity WHERE generation = :generation AND eventId = :eventId")
    suspend fun delete(generation: Long, eventId: String)

    /** Strictly older only: a reader that is behind never removes a newer connection's row. */
    @Query("DELETE FROM NoticeOutboxEntity WHERE generation < :generation")
    suspend fun deleteOlder(generation: Long)

    @Query("DELETE FROM NoticeOutboxEntity")
    suspend fun clear()
}

@Dao
interface NoticeStateDao {
    @Query("SELECT * FROM NoticeStateEntity WHERE sessionKey = :sessionKey")
    suspend fun get(sessionKey: String): NoticeStateEntity?

    @Upsert
    suspend fun upsert(row: NoticeStateEntity)

    /** State of another connection, or of a chat no longer on this phone. */
    @Query("DELETE FROM NoticeStateEntity WHERE generation != :generation OR sessionKey NOT IN (SELECT `key` FROM SessionEntity)")
    suspend fun deleteStale(generation: Long)

    @Query("DELETE FROM NoticeStateEntity")
    suspend fun clear()
}

@Dao
interface ArchivedOtherDao {
    @Query("SELECT * FROM ArchivedOtherEntity")
    suspend fun all(): List<ArchivedOtherEntity>

    @Upsert
    suspend fun upsert(row: ArchivedOtherEntity)

    @Query("DELETE FROM ArchivedOtherEntity WHERE root = :root")
    suspend fun delete(root: String)
}
