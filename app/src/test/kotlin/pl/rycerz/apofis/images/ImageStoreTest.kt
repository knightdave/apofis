package pl.rycerz.apofis.images

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Plain JVM: the store uses only java.io, java.security and coroutines. */
class ImageStoreTest {
    private val dir = Files.createTempDirectory("images").toFile()
    private var now = 1_700_000_000_000L
    private val store = ImageStore(dir, clock = { now })

    private fun names() = dir.list()!!.sorted()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun aPictureIsStoredOnceAndADamagedFileIsNotServedButRepaired() = runBlocking {
        val bytes = "abc".toByteArray()
        val sha = store.put(bytes)!!
        assertEquals(sha, store.put(bytes.copyOf()))
        assertEquals(listOf("$sha.jpg"), names())
        File(dir, "$sha.jpg").writeText("abd")
        assertNull(store.read(sha))
        store.put(bytes)
        assertArrayEquals(bytes, store.read(sha))
    }

    @Test
    fun collectionKeepsReferencedAndRecentFilesAndRemovesOldOnes() = runBlocking {
        val old = store.put("old".toByteArray())!!
        val kept = store.put("kept".toByteArray())!!
        val picked = store.put("picked again".toByteArray())!!
        File(dir, "put-123.tmp").apply { writeText("half") }.setLastModified(now)
        now += 600_000
        store.put("picked again".toByteArray()) // its age starts over
        val young = store.put("young".toByteArray())!!
        now += 599_999
        store.collect({ setOf(kept) })
        assertEquals(listOf(kept, picked, young).map { "$it.jpg" }.sorted(), names())
        assertNull(store.file(old))
    }
}
