package pl.rycerz.apofis.db

import android.app.Application
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val NAME = "migrate.db"

/**
 * Upgrades from every released schema, built exactly as exported in app/schemas, through the builder users get. Room
 * validates every table against the current entities when it opens a migrated file, so a migration that leaves the
 * schema different from the current version fails here.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @After
    fun tearDown() {
        app.deleteDatabase(NAME)
    }

    private fun create(version: Int, seed: (SQLiteDatabase) -> Unit = {}) {
        app.deleteDatabase(NAME)
        val schema = JSONObject(File("schemas/pl.rycerz.apofis.db.AppDatabase/$version.json").readText()).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(app.getDatabasePath(NAME).apply { parentFile!!.mkdirs() }, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL(
                "INSERT INTO SessionEntity (`key`, currentId, lineageIds, title, pinned, archived, startedAt, messageCount, stale, existsOnServer, hidden) " +
                    "VALUES ('apofis-a', 'apofis-a', '', 'Chat', 0, 0, 1.0, 1, 0, 1, 0)",
            )
            db.execSQL("INSERT INTO MessageEntity (sessionKey, position, id, role, content, timestamp) VALUES ('apofis-a', 0, 1, 'user', 'hi', 1.0)")
            db.execSQL(
                "INSERT INTO PendingSendEntity (idempotencyKey, sessionKey, text, requestBody, createdAt, state, runId, attempted) " +
                    "VALUES ('k', 'apofis-a', 'unsent', '{}', 1, 'sending', 'run_1', 1)",
            )
            db.execSQL(
                "INSERT INTO ActiveRunEntity (runId, sessionKey, lastSeq, status, startedAt, polling, stopRequested) " +
                    "VALUES ('run_1', 'apofis-a', 4, 'running', 9, 0, 1)",
            )
            seed(db)
            db.version = version
        }
    }

    private suspend fun assertKept(db: AppDatabase) {
        assertEquals("Chat", db.sessionDao().get("apofis-a")!!.title)
        val send = db.pendingSendDao().get("k")!!
        assertEquals("unsent", send.text)
        assertEquals("run_1", send.runId)
        assertTrue(send.attempted)
        assertEquals(ActiveRunEntity("run_1", "apofis-a", 4, "running", 9, polling = false, stopRequested = true), db.activeRunDao().get("run_1"))
    }

    @Test
    fun version1To4() = runTest {
        // With a v1 row too large for a cursor window: the upgrade drops it unread. A queued, never tried send stays.
        create(1) {
            it.execSQL("INSERT INTO MessageEntity (sessionKey, position, id, role, content, timestamp) VALUES ('apofis-a', 1, 2, 'tool', ?, 1.0)", arrayOf("y".repeat(3_000_000)))
            it.execSQL(
                "INSERT INTO PendingSendEntity (idempotencyKey, sessionKey, text, requestBody, createdAt, state, runId, attempted) " +
                    "VALUES ('q', 'apofis-a', 'queued unsent', '{}', 2, 'queued', NULL, 0)",
            )
        }
        opened { db ->
            assertKept(db)
            assertTrue(db.messageDao().rows("apofis-a").isEmpty())
            assertEquals("queued unsent", db.pendingSendDao().get("q")!!.text)
            assertTrue(db.sessionDao().get("apofis-a")!!.stale)
        }
    }

    @Test
    fun version2To4() = runTest {
        create(2)
        opened { db ->
            assertKept(db)
            assertEquals(listOf("hi"), db.messageDao().rows("apofis-a").map { it.content })
            assertFalse(db.sessionDao().get("apofis-a")!!.stale)
        }
    }

    /** Version 3 rows in every table. */
    private fun seedVersion3(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO SessionEntity (`key`, currentId, lineageIds, title, pinned, archived, startedAt, lastActiveAt, messageCount, preview, stale, existsOnServer, hidden) VALUES " +
                "('apofis-h', 'apofis-h', '', 'Hidden', 0, 0, 2.0, NULL, 0, NULL, 0, 1, 1), " +
                "('apofis-r', 'apofis-r', '', NULL, 0, 1, 3.0, NULL, 0, NULL, 0, 0, 0), " +
                "('apofis-p', 'x3', 'x1,x2', 'Pinned', 1, 0, 4.0, 5.5, 3, 'pv', 1, 1, 0)",
        )
        db.execSQL(
            "INSERT INTO PendingSendEntity (idempotencyKey, sessionKey, text, requestBody, createdAt, state, runId, error, attempted) " +
                "VALUES ('k2', 'apofis-r', 'q \"x\"', '{\"session_id\":\"apofis-r\",\"input\":\"q \\\"x\\\"\"}', 77, 'failed', NULL, 'expired_uncertain', 1)",
        )
        db.execSQL("INSERT INTO ReplyOutcomeEntity (sessionKey, afterMessageId, outcome, detail) VALUES ('apofis-a', 1, 'stopped', 'why')")
        db.execSQL(
            "INSERT INTO NoticeOutboxEntity (eventId, sessionKey, runId, runStartedAt, notice, generation, createdAt) " +
                "VALUES ('run:run_1', 'apofis-a', 'run_1', 9, 'FINISHED', 3, 11)",
        )
        db.execSQL(
            "INSERT INTO NoticeStateEntity (sessionKey, generation, runStartedAt, runId, notice, eventId, alerted) " +
                "VALUES ('apofis-p', 3, 8, 'run_0', 'REQUEST', 'req:1', '[\"e1\"]')",
        )
    }

    private suspend fun opened(check: suspend (AppDatabase) -> Unit) {
        val db = openAppDatabase(app, NAME)
        try {
            check(db)
        } finally {
            db.close()
        }
    }

    private fun session(key: String, currentId: String = key) =
        SessionEntity(key, currentId, "", null, false, false, 1.0, null, 0, null, false, true)

    @Test
    fun version3To4() = runTest {
        create(3, ::seedVersion3)
        opened { db ->
            val dao = db.sessionDao()
            assertEquals(session("apofis-a").copy(title = "Chat", messageCount = 1, createStarted = true), dao.get("apofis-a"))
            assertEquals(session("apofis-r").copy(archived = true, startedAt = 3.0, existsOnServer = false), dao.get("apofis-r"))
            assertEquals(
                SessionEntity("apofis-p", "x3", "x1,x2", "Pinned", true, false, 4.0, 5.5, 3, "pv", true, true, createStarted = true),
                dao.get("apofis-p"),
            )
            assertEquals(
                PendingSendEntity("k2", "apofis-r", "q \"x\"", """{"session_id":"apofis-r","input":"q \"x\""}""", 77, "failed", null, "expired_uncertain", attempted = true),
                db.pendingSendDao().get("k2"),
            )
            assertEquals(ActiveRunEntity("run_1", "apofis-a", 4, "running", 9, polling = false, stopRequested = true), db.activeRunDao().get("run_1"))
            assertEquals(listOf(ReplyOutcomeEntity("apofis-a", 1, "stopped", "why")), db.replyOutcomeDao().rows("apofis-a"))
            assertEquals(listOf(NoticeOutboxEntity("run:run_1", "apofis-a", "run_1", 9, "FINISHED", 3, 11)), db.noticeOutboxDao().all(3))
            assertEquals(NoticeStateEntity("apofis-p", 3, 8, "run_0", "REQUEST", "req:1", """["e1"]"""), db.noticeStateDao().get("apofis-p"))
        }
    }

    /** Every later version only adds: each row of each version 4 table reads back with each value as it was. */
    @Test
    fun version4To7() = runTest {
        val tables = listOf(
            "SessionEntity", "MessageEntity", "PendingSendEntity", "ActiveRunEntity", "ReplyOutcomeEntity", "NoticeOutboxEntity",
            "NoticeStateEntity", "ImageBindingEntity",
        )
        fun rows(query: (String) -> Cursor) = tables.associateWith { table ->
            query("SELECT * FROM $table ORDER BY rowid").use { c ->
                buildList {
                    while (c.moveToNext()) add((0 until c.columnCount).associate { c.getColumnName(it) to c.getString(it) } - "toldAt")
                }
            }
        }
        var before: Map<String, List<Map<String, String?>>> = emptyMap()
        create(4) {
            seedVersion3(it)
            // Values other than the defaults, so a migration that rewrites one is seen.
            it.execSQL("UPDATE SessionEntity SET model = 'm', provider = 'p', reasoning = 'high', fast = 1 WHERE `key` = 'apofis-a'")
            it.execSQL("UPDATE MessageEntity SET droppedToolCalls = 3, shortened = 1")
            it.execSQL("UPDATE PendingSendEntity SET images = 'd1,d2', steerOnly = 1 WHERE idempotencyKey = 'k'")
            it.execSQL("INSERT INTO ImageBindingEntity (sessionKey, messageId, digests) VALUES ('apofis-a', 1, 'd1,d2')")
            before = rows { sql -> it.rawQuery(sql, null) }
        }
        assertTrue("the seed reaches every table", before.values.all { it.isNotEmpty() })
        opened { db -> assertEquals(before, rows { sql -> db.openHelper.readableDatabase.query(sql) }) }
    }
}
