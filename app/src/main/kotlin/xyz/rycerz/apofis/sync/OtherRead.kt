package xyz.rycerz.apofis.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.rycerz.apofis.api.ApiError
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.api.MessageDto

/** One accepted page: its rows and the decoded bytes they came from. */
class ReadPage(val messages: List<MessageDto>, val bytes: Long)

/** The reader's one network capability: one bounded GET of messages of the listed tip [ref] names, bound to its graph and lease. */
interface OtherReadSource {
    /**
     * Rows from [offset], the decoded body read to at most [maxBytes]. Before any call: [maxBytes] outside 0 to
     * READ_BUDGET_BYTES throws IllegalArgumentException; a handle of another graph, a [lease] that is not [ref]'s or a retired
     * lease throws OtherReadChanged. Otherwise throws ApiError (Http 413: over [maxBytes]) or OtherReadChanged.
     */
    suspend fun page(ref: OtherRef, lease: OtherLease, offset: Int, maxBytes: Long): ReadPage
}

/** Rows per page, as the own reader asks (ChatRepository MESSAGE_PAGE). */
internal const val READ_PAGE = 500

/** Pages per read: 49,999 rows can finish, 50,000 cannot. */
internal const val READ_MAX_PAGES = 100

/** Decoded response bytes one read may accept before mapping, all pages together (a finite memory budget; not a peak-heap estimate). */
internal const val READ_BUDGET_BYTES = 16L * 1024 * 1024

/** The page answered for another id than the listed tip, or the handle is not this graph's live one: the attempt is discarded, never followed. */
internal object OtherReadChanged : Exception()

/**
 * The tiny adapter over the existing client: it holds the client and its graph's [issuer] token and exposes only
 * [page]. Bound to its graph and lease and to the budget, each checked before any call exists.
 */
internal class ApiOtherReads(private val api: HermesApi, private val issuer: Any) : OtherReadSource {
    override suspend fun page(ref: OtherRef, lease: OtherLease, offset: Int, maxBytes: Long): ReadPage {
        require(maxBytes in 0..READ_BUDGET_BYTES) { "read budget" } // a caller cannot raise the bound
        if (ref.lease !== lease || lease.issuer !== issuer || lease.retired) throw OtherReadChanged // zero requests
        val tip = ref.requestSegment()
        val p = api.readMessages(tip, READ_PAGE, offset, maxBytes)
        if (p.sessionId != tip) throw OtherReadChanged // every page, a one-row first or last one too
        if (p.messages.size > READ_PAGE || !echoes(p.pagination, offset, p.messages.size)) throw ApiError.Protocol
        return ReadPage(p.messages, p.bytes)
    }
}

/**
 * Every pagination echo the server supplies must match: limit 500, the offset asked, order oldest, the rows
 * given. An absent object or field is compatible; a present one with another value, another type or null is not.
 */
private fun echoes(p: JsonObject?, offset: Int, rows: Int): Boolean = p == null || listOf(
    "limit" to JsonPrimitive(READ_PAGE), "offset" to JsonPrimitive(offset), "order" to JsonPrimitive("oldest"), "returned" to JsonPrimitive(rows),
).all { (k, v) -> p[k]?.let { it == v } ?: true }
