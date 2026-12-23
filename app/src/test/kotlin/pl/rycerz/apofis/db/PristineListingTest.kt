package pl.rycerz.apofis.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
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
        db.sessionDao().listing().first().firstOrNull { it.session.key == key }?.pristine to (key in db.sessionDao().pristineKeys())

    @Test
    fun aChatWithAnythingOfItsOwnIsNotEmpty() = runTest {
        val plain = newSessionId()
        db.sessionDao().upsert(row(plain))
        assertEquals(true to true, uses(plain))
        val cases: Map<String, suspend (SessionEntity) -> SessionEntity> = mapOf(
            "on the server" to { it.copy(existsOnServer = true) },
            "create started" to { it.copy(createStarted = true) },
            "a title" to { it.copy(title = "Notes") },
            "a model" to { it.copy(model = "m") },
            "a provider" to { it.copy(provider = "p") },
            "a reasoning level" to { it.copy(reasoning = "high") },
            "fast" to { it.copy(fast = false) },
            "pinned" to { it.copy(pinned = true) },
            "temporary" to { it.copy(key = newSessionId(temporary = true)) },
            "a message" to { it.also { r -> db.messageDao().insertAll(listOf(MessageEntity(r.key, 0, 1, "user", null, "hi", null, null, null, null, 1.0, null))) } },
            "a waiting message" to { it.also { r -> db.pendingSendDao().upsert(PendingSendEntity("p", r.key, "t", "{}", 1, "failed", null, null)) } },
        )
        for ((name, change) in cases) {
            val chat = change(row(newSessionId()))
            db.sessionDao().upsert(chat)
            assertEquals(name, false to false, uses(chat.key))
        }
        // Left out of the list altogether, and never reused either.
        for ((name, chat) in listOf("archived" to row(newSessionId()).copy(archived = true), "hidden" to row(newSessionId()).copy(hidden = true))) {
            db.sessionDao().upsert(chat)
            assertEquals(name, null to false, uses(chat.key))
        }
    }
}
