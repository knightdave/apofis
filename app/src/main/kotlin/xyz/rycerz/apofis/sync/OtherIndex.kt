package xyz.rycerz.apofis.sync

import java.security.MessageDigest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import xyz.rycerz.apofis.api.SessionDto
import xyz.rycerz.apofis.db.SessionEntity

/** One list row as the reader keeps it: compact, never a SessionEntity. [label]: the meaningful title, else the preview's first line (titleFrom), else "". */
internal data class Sighting(
    val id: String, val root: String?, val lineage: List<String>, val source: String,
    val hidden: Boolean, val archived: Boolean, val pinned: Boolean, val child: Boolean, val app: Boolean,
    val label: String, val messageCount: Int, val startedAt: Double, val lastActive: Double?,
) {
    /** Every id this row advertises, as supplied: an empty root or alias is kept, so validation sees it. */
    val ids: Set<String> get() = buildSet { add(id); root?.let(::add); addAll(lineage) }

    /** What two sightings of one id must agree on to be one identity; the other fields are metadata. */
    val identity: List<Any?> get() = listOf(source, root, lineage.toSet(), hidden, child, archived)
}

/**
 * One raw listed id of one refresh: the sighting shown, whether incompatible repeats disputed it, and one mutable distinct
 * union of every id any of them advertised (added to in place, never recopied per repeat).
 */
internal class Seen(var shown: Sighting, var disputed: Boolean, val ids: MutableSet<String>)

internal fun SessionDto.sighting() = Sighting(
    id = id, root = lineageRootId, lineage = lineageIds, source = source,
    hidden = hidden, archived = archived, pinned = pinned,
    child = internalChild.let { it != null && it != JsonNull && it != JsonPrimitive(false) },
    app = isAppSession(copy(hidden = false)), // the own pipeline's admission, unchanged: never an Other, hidden or not
    // The image-only hint title is no title (ChatRepository toEntity's rule), and the stub rule counts it as none.
    label = title?.takeUnless { it.startsWith("[Image attached") }?.takeIf { it.isNotBlank() } ?: titleFrom(preview.orEmpty()),
    messageCount = messageCount, startedAt = startedAt, lastActive = lastActive,
)

/**
 * Compatible repeats show their newest metadata; every display field takes part, so page order never decides.
 * The last tie breaker prefers a known activity time: lastActive=null, startedAt=2 and lastActive=2,
 * startedAt=2 would otherwise compare equal and expose different entries.
 */
private val NEWEST: Comparator<Sighting> =
    compareBy<Sighting>({ it.lastActive ?: it.startedAt }, { it.startedAt }, { it.messageCount }, { it.pinned }, { it.label }, { it.lastActive != null })

/** The reader's additional bookkeeping limits per refresh. */
internal const val READER_MAX_IDENTITIES = 25_000
internal const val READER_MAX_CLAIMS = 100_000
internal const val READER_MAX_PAYLOAD = 8L * 1024 * 1024

/** One offered identity as partition left it, with its presentation key, before the index gives it a lease. */
internal class Candidate(val seen: Seen, val key: String)

/**
 * The drawer's presentation key: its own namespace, then 32 hex digits of the id's SHA-256, so no API takes
 * it as an id; a String, so the lazy list can key by it; stable across refreshes; in memory only. Hex-encoded through a
 * table, never a formatter per byte; computed by the index off Main, only for offered ids, which are safe.
 */
internal fun otherKey(id: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
    val out = CharArray(32)
    for (i in 0 until 16) {
        val b = digest[i].toInt() and 0xff
        out[2 * i] = HEX[b ushr 4]
        out[2 * i + 1] = HEX[b and 15]
    }
    return "other:" + String(out)
}

private const val HEX = "0123456789abcdef"

/** UTF-8 size of [s] without encoding it; past [limit] it stops at limit + 1 (every UTF-16 unit is at least one byte). */
private fun utf8Size(s: String, limit: Long): Long {
    if (s.length > limit) return limit + 1
    var n = 0L
    for (c in s) n += when {
        c.code < 0x80 -> 1
        c.code < 0x800 || c.isSurrogate() -> 2 // a surrogate pair is 2 + 2 = 4 bytes
        else -> 3
    }
    return n
}

/**
 * The list sightings of one refresh, one [Seen] per raw id, the ids exact replies named ([vetoes]: a veto only, never an
 * entry or a label) and the own claims ([own]). Fed before the pager's first-wins map, so every page counts, the repeated
 * last one too. Bounded by READER_MAX_*, each checked before anything is added or copied; an overflow or
 * any fault marks it [broken] and frees what it holds: that refresh publishes no Other, and the own refresh never sees it.
 */
internal class Sightings(
    private val maxIdentities: Int = READER_MAX_IDENTITIES,
    private val maxClaims: Int = READER_MAX_CLAIMS,
    private val maxPayload: Long = READER_MAX_PAYLOAD,
) {
    private val byId = LinkedHashMap<String, Seen>()
    val vetoes = HashSet<String>()
    var own: Set<String> = emptySet()
        private set
    var broken = false
        private set
    private var claims = 0L
    private var payload = 0L
    val all: Collection<Seen> get() = byId.values

    fun observe(page: List<SessionDto>) = guard {
        for (dto in page) {
            val s = dto.sighting()
            val old = byId[s.id]
            when {
                old == null -> {
                    if (byId.size >= maxIdentities) throw Overflow
                    val ids = s.ids
                    charge(ids.size) { size -> size(s.id) + size(s.root.orEmpty()) + s.lineage.sumOf(size) + size(s.source) + size(s.label) }
                    byId[s.id] = Seen(s, false, LinkedHashSet(ids))
                }
                old.disputed || old.shown.identity != s.identity -> {
                    old.disputed = true
                    for (id in s.ids) if (id !in old.ids) {
                        charge(1) { size -> size(id) }
                        old.ids += id // the one union of this id, in place
                    }
                }
                NEWEST.compare(s, old.shown) > 0 -> {
                    charge(0) { size -> size(s.label) }
                    old.shown = s
                }
            }
        }
    }

    fun veto(dto: SessionDto) = guard {
        for (id in listOfNotNull(dto.id, dto.lineageRootId) + dto.lineageIds) if (id !in vetoes) {
            charge(1) { size -> size(id) }
            vetoes += id
        }
    }

    /** Own claims of the rows read before and after the commit, charged before the set is built. */
    fun claimOwn(before: List<SessionEntity>, after: List<SessionEntity>) = guard {
        for (r in before + after) {
            charge(3 + r.lineageIds.count { it == ',' }) { size -> size(r.key) + size(r.currentId) + size(r.lineageIds) }
        }
        own = claimsOf(before) + claimsOf(after)
    }

    /** The offered identities with their presentation keys; two with one key are both left out. Off Main. */
    fun offer(): List<Candidate> {
        val offered = partition(byId.values, own, vetoes).map { Candidate(it, otherKey(it.shown.id)) }
        val keys = offered.groupingBy { it.key }.eachCount()
        return offered.filter { keys.getValue(it.key) == 1 }
    }

    /**
     * Adds [n] claim associations and the UTF-8 payload [measure] computes, refused before anything is added: the count is
     * checked first, and each field is measured against what is left, so no encoded copy of a large field is ever made.
     */
    private inline fun charge(n: Int, measure: ((String) -> Long) -> Long) {
        if (claims + n > maxClaims) throw Overflow
        val left = maxPayload - payload
        val bytes = measure { utf8Size(it, left) }
        if (bytes > left) throw Overflow
        claims += n
        payload += bytes
    }

    private inline fun guard(block: () -> Unit) {
        if (broken) return
        try {
            block()
        } catch (_: Exception) {
            broken = true
            byId.clear()
            vetoes.clear()
            own = emptySet()
        }
    }

    private object Overflow : Exception()
}

/** Claims counted over every sighting first; then the offered ones. No removal frees an id. */
internal fun partition(seen: Collection<Seen>, own: Set<String>, vetoes: Set<String>): List<Seen> {
    val claims = HashMap<String, Int>()
    for (s in seen) for (id in s.ids) if (isSafeId(id)) claims[id] = (claims[id] ?: 0) + 1
    return seen.filter { s ->
        val c = s.shown
        // Order matters: getValue is reached only once every id is safe, so counted.
        !s.disputed && !c.app && !c.hidden && !c.child && s.ids.all(::isSafeId) &&
            s.ids.none { it in own || it in vetoes || claims.getValue(it) > 1 } &&
            (c.messageCount > 0 || c.pinned || c.label.isNotEmpty())
    }
}
