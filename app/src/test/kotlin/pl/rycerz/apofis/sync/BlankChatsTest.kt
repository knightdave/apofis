package pl.rycerz.apofis.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import pl.rycerz.apofis.api.HermesApi
import pl.rycerz.apofis.db.AppDatabase

/** The empty chat a drawer opens. The server's address answers nothing: none of this may wait for it. */
@RunWith(RobolectricTestRunner::class)
class BlankChatsTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val clock = AtomicLong(1_800_000_000_000L)
    private val repo = ChatRepository(HermesApi("http://127.0.0.1:1/", "secret-key"), db, clock::get)

    @After
    fun tearDown() = db.close()

    private suspend fun choose(skip: (String) -> Boolean = { false }): String {
        clock.addAndGet(1000)
        return repo.reuseOrCreate(skip)
    }

    @Test
    fun theNewestBlankChatIsReusedUnlessItIsTaken() = runTest {
        val first = choose()
        assertEquals("no second empty chat", first, choose())

        val second = choose { it == first }
        assertTrue(second != first)
        assertEquals("the newest", second, choose())
        repo.beginDelete(second)
        try {
            assertEquals(first, choose())
        } finally {
            repo.endDelete(second)
        }
        assertTrue("the caller's own reason to skip", choose { it == first || it == second } !in setOf(first, second))
    }
}
