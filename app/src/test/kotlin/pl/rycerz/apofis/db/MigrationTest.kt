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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val NAME = "migrate.db"

/** Upgrades from released schemas, built as exported in app/schemas, through the builder users get. Room checks every table when it opens the file. */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @After
    fun tearDown() {
        app.deleteDatabase(NAME)
    }

    private fun create(version: Int, seed: (SQLiteDatabase) -> Unit) {
        val schema = JSONObject(File("schemas/pl.rycerz.apofis.db.AppDatabase/$version.json").readText()).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(app.getDatabasePath(NAME).apply { parentFile!!.mkdirs() }, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) entities.getJSONObject(i).let { db.execSQL(it.getString("createSql").replace("\${TABLE_NAME}", it.getString("tableName"))) }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            seed(db)
            db.version = version
        }
    }

    private suspend fun opened(check: suspend (AppDatabase) -> Unit) {
        val db = openAppDatabase(app, NAME)
        try {
            check(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun everyRowOfVersion5SurvivesTheUpgrade() = runTest {
        // Values other than the defaults, so a migration that rewrites one is seen.
        val seeds = listOf(
            "INSERT INTO SessionEntity VALUES ('apofis-p', 'x3', 'x1,x2', 'Pinned', 1, 1, 4.0, 5.5, 3, 'pv', 1, 1, 1, 'm', 'p', 'high', 1, 1)",
            "INSERT INTO MessageEntity VALUES ('apofis-p', 0, 1, 'user', 'kind', 'hi', 'why', '[]', 'c', 'terminal', 1.5, 'stop', 3, 1)",
            "INSERT INTO PendingSendEntity VALUES ('k', 'apofis-p', 'unsent', '{}', 77, 'failed', 'run_1', 'expired', 1, 'd1,d2', 1)",
            "INSERT INTO ActiveRunEntity VALUES ('run_1', 'apofis-p', 4, 'running', 9, 1, 1)",
            "INSERT INTO ReplyOutcomeEntity VALUES ('apofis-p', 1, 'stopped', 'why')",
            "INSERT INTO NoticeOutboxEntity VALUES ('run:run_1', 'apofis-p', 'run_1', 9, 'FINISHED', 3, 11)",
            "INSERT INTO NoticeStateEntity VALUES ('apofis-p', 3, 8, 'run_0', 'REQUEST', 'req:1', '[\"e1\"]')",
            "INSERT INTO ImageBindingEntity VALUES ('apofis-p', 1, 'd1,d2')",
            "INSERT INTO AgentFileEntity VALUES ('apofis-p', 1, '/x.png', 'd3')",
        )
        fun rows(query: (String) -> Cursor) = seeds.map { it.substringAfter("INTO ").substringBefore(" ") }.associateWith { table ->
            query("SELECT * FROM $table").use { c -> c.moveToFirst(); (0 until c.columnCount).associate { c.getColumnName(it) to c.getString(it) } }
        }
        var before: Map<String, Map<String, String?>> = emptyMap()
        create(5) { db ->
            seeds.forEach(db::execSQL)
            before = rows { db.rawQuery(it, null) }
        }
        opened { db ->
            val after = rows { db.openHelper.readableDatabase.query(it) }
            assertEquals(before, after.mapValues { (table, row) -> row.filterKeys(before.getValue(table)::containsKey) })
        }
    }

    @Test
    fun anArchivedChatOfAnotherSourceMovesToTheOthers() = runTest {
        create(7) { it.execSQL("INSERT INTO ArchivedOtherEntity VALUES ('root', 'tip', 'telegram', 'Garden', 2.0, 3.0)") }
        opened { db ->
            val chat = db.sessionDao().get("root")!!
            assertEquals(listOf("tip", "Garden", 2.0, 3.0), listOf(chat.currentId, chat.title, chat.startedAt, chat.lastActiveAt))
            assertTrue(chat.archived && chat.readOnly && chat.existsOnServer && chat.stale)
        }
    }
}
