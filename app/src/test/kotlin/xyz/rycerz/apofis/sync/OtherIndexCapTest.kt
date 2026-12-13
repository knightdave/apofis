package xyz.rycerz.apofis.sync

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The production bookkeeping limits through the real refresh, each with its large list page and its index-free twin. */
@RunWith(RobolectricTestRunner::class)
class OtherIndexCapTest {
    private val graphs = Graphs()

    @After
    fun tearDown() = graphs.close()

    /** No own rows: no own claims, no exact replies, no vetoes. */
    private fun assertOutcome(t: Twin, requests: List<String>) {
        val r = t.indexed
        assertNull("the scenario's exception", r.error)
        assertEquals("the scenario's requests", requests, r.requests)
        assertEquals("the scenario's onCached calls", listOf(emptySet<String>()), r.onCachedKeys)
        assertEquals("the scenario's refreshed delta", 1L, r.refreshedDelta)
    }

    /** small and big on one page; the retained payload is 3 + 3 + n + 5 + 3 + 5 = n + 19 bytes. */
    private suspend fun payload(n: Long): Twin {
        val body = page(listOf(listRow("small", title = "Small"), listRow("big", title = "x".repeat(n.toInt()))))
        return graphs.twin(setup = { route(L0, body) })
    }

    /** Page 0: 200 unpinned cli rows, then appended pinned cli rows, [count] distinct ids in all; page 200 is empty. */
    private suspend fun identities(count: Int): Twin {
        val body = page((0 until count).map { listRow("i$it", pinned = it >= 200) })
        return graphs.twin(setup = {
            route(L0, body)
            route(L200, page(emptyList()))
        })
    }

    /** As [identities], 20,000 rows of four distinct aliases each, so ids and aliases are READER_MAX_CLAIMS claims; [extra] more aliases on the last. */
    private suspend fun claims(extra: Int): Twin {
        val count = READER_MAX_CLAIMS / 5
        val body = page(
            (0 until count).map { i ->
                val aliases = if (i == count - 1) 4 + extra else 4
                listRow("c$i", pinned = i >= 200, lineage = (0 until aliases).map { "c${i}_$it" })
            },
        )
        return graphs.twin(setup = {
            route(L0, body)
            route(L200, page(emptyList()))
        })
    }

    @Test
    fun thePayloadCapPublishesAtTheCap() = runBlocking<Unit> {
        val t = payload(READER_MAX_PAYLOAD - 19)
        assertOutcome(t, listOf(L0))
        assertEquals("an at-cap refresh was abandoned", setOf("small", "big"), idsOf(entries(t.idx)).toSet())
        assertSameReceipts(t)
    }

    @Test
    fun thePayloadCapAbandonsTheSnapshotAtCapPlusOne() = runBlocking<Unit> {
        val t = payload(READER_MAX_PAYLOAD - 18)
        assertOutcome(t, listOf(L0))
        assertEquals("an over-cap refresh published", emptyList<OtherEntry>(), entries(t.idx))
        assertSameReceipts(t)
    }

    @Test
    fun theIdentityCapPublishesAtTheCap() = runBlocking<Unit> {
        val t = identities(READER_MAX_IDENTITIES)
        assertOutcome(t, listOf(L0, L200))
        assertEquals("an at-cap refresh was abandoned", (0 until READER_MAX_IDENTITIES).map { "i$it" }.toSet(), idsOf(entries(t.idx)).toSet())
        assertSameReceipts(t)
    }

    @Test
    fun theIdentityCapAbandonsTheSnapshotAtCapPlusOne() = runBlocking<Unit> {
        val t = identities(READER_MAX_IDENTITIES + 1)
        assertOutcome(t, listOf(L0, L200))
        assertEquals("an over-cap refresh published", emptyList<OtherEntry>(), entries(t.idx))
        assertSameReceipts(t)
    }

    @Test
    fun theClaimCapPublishesAtTheCap() = runBlocking<Unit> {
        val t = claims(0)
        assertOutcome(t, listOf(L0, L200))
        assertEquals("an at-cap refresh was abandoned", (0 until READER_MAX_CLAIMS / 5).map { "c$it" }.toSet(), idsOf(entries(t.idx)).toSet())
        assertSameReceipts(t)
    }

    @Test
    fun theClaimCapAbandonsTheSnapshotAtCapPlusOne() = runBlocking<Unit> {
        val t = claims(1)
        assertOutcome(t, listOf(L0, L200))
        assertEquals("an over-cap refresh published", emptyList<OtherEntry>(), entries(t.idx))
        assertSameReceipts(t)
    }
}
