package pl.rycerz.apofis.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.sync.newSessionId

/** PRISTINE: the empty chat of this phone alone, which the list treats as not there and a drawer reuses or deletes. */
@RunWith(RobolectricTestRunner::class)
class PristineListingTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun tearDown() = db.close()

    private fun row(key: String) = SessionEntity(
        key = key, currentId = key, lineageIds = "", title = null, pinned = false, archived = false, startedAt = 1.0,
        lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = false,
    )

    /** [key] as the list shows it and whether the candidate read names it. */
    private suspend fun uses(key: String): Pair<Boolean?, Boolean> =
        db.sessionDao().listing().firstOrNull { it.session.key == key }?.pristine to (key in db.sessionDao().pristineKeys())

    @Test
    fun aChatWithAnythingOfItsOwnIsNotEmpty() = runTest {
        val cases: Map<String, SessionEntity.() -> SessionEntity> = mapOf(
            "on the server" to { copy(existsOnServer = true) },
            "create started" to { copy(createStarted = true) },
            "messages" to { copy(messageCount = 1) },
            "a title" to { copy(title = "Notes") },
            "a preview" to { copy(preview = "p") },
            "activity" to { copy(lastActiveAt = 1.0) },
            "a model" to { copy(model = "m") },
            "pinned" to { copy(pinned = true) },
            "compressed" to { copy(currentId = "tip") },
        )
        for ((name, change) in cases) {
            val key = newSessionId()
            db.sessionDao().upsert(row(key).change())
            assertEquals(name, false to false, uses(key))
        }
        val temporary = newSessionId(temporary = true)
        db.sessionDao().upsert(row(temporary))
        assertEquals("temporary", false to false, uses(temporary))
    }

    @Test
    fun aRowInAnyOtherTableMakesAChatNotEmpty() = runTest {
        val cases: Map<String, suspend (String) -> Unit> = mapOf(
            "message" to { k -> db.messageDao().insertAll(listOf(MessageEntity(k, 0, 1, "user", null, "hi", null, null, null, null, 1.0, null))) },
            "unsent message" to { k -> db.pendingSendDao().upsert(PendingSendEntity("p", k, "t", "{}", 1, "failed", null, null)) },
            "run" to { k -> db.activeRunDao().upsert(ActiveRunEntity("r", k, null, "running", 1L)) },
            "outcome" to { k -> db.replyOutcomeDao().upsert(ReplyOutcomeEntity(k, 1, "completed", null)) },
            "photo" to { k -> db.imageBindingDao().upsert(ImageBindingEntity(k, 1, "d")) },
            "agent picture" to { k -> db.agentFileDao().insert(AgentFileEntity(k, 1, "a.png", "d")) },
            "notice to post" to { k -> db.noticeOutboxDao().upsert(NoticeOutboxEntity("run:r", k, "r", 1, "FINISHED", 0, 1)) },
            "notice posted" to { k -> db.noticeStateDao().upsert(NoticeStateEntity(k, 0, 1, "r", "FINISHED", "run:r")) },
        )
        for ((name, write) in cases) {
            val key = newSessionId()
            db.sessionDao().upsert(row(key))
            assertEquals(name, true to true, uses(key))
            write(key)
            assertEquals(name, false to false, uses(key))
        }
    }
}
