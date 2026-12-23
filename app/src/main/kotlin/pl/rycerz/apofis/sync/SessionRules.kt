package pl.rycerz.apofis.sync

import java.util.UUID
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import pl.rycerz.apofis.api.SessionDto

private const val TITLE_LIMIT = 60

/** Ids the app creates for other purposes (push and probe sessions); never shown, synced or changed. */
val RESERVED_PREFIXES = listOf("apofis-push-", "apofis-probe-")

fun isReservedId(id: String): Boolean = RESERVED_PREFIXES.any { id.startsWith(it) }

/**
 * A chat the app shows. After compression the list has a chat under a new tip id, so [sessionKeyOf], its lineage root, is
 * checked with it: another client chose those ids, so both must be [isRequestable], and none of the lineage may be
 * reserved. Left out are a sub-agent's session and an empty one of another client that nothing names.
 */
fun isShown(dto: SessionDto): Boolean {
    val key = sessionKeyOf(dto)
    return !dto.hidden && !dto.isChild && isRequestable(key) && isRequestable(dto.id) &&
        dto.lineageIds.none(::isReservedId) &&
        (key.startsWith("apofis-") || dto.messageCount > 0 || dto.pinned || dto.label().isNotEmpty())
}

/**
 * A chat of the server's API goes on from any client with the key, whichever started it. One of any other source can only be
 * read: the server refuses a run there. Its exceptions on both sides are in docs/hermes-api-notes.md.
 */
internal val SessionDto.readOnly: Boolean get() = source != "api_server"

fun sessionKeyOf(dto: SessionDto): String = dto.lineageRootId ?: dto.id

/** A sub-agent's session: anything but a missing, null or false bit counts. */
internal val SessionDto.isChild: Boolean get() = internalChild.let { it != null && it != JsonNull && it != JsonPrimitive(false) }

/** What names a chat: its title, else the first line of its preview, else "". The server's hint line for an image names nothing. */
internal fun SessionDto.label(): String =
    listOf(title.orEmpty(), titleFrom(preview.orEmpty())).firstOrNull { it.isNotBlank() && !it.startsWith("[Image attached") }.orEmpty()

/** An id the app may request: one non-empty path segment, not . or .., no slash or backslash, never reserved. */
internal fun isRequestable(id: String) = id.isNotEmpty() && id != "." && id != ".." && '/' !in id && '\\' !in id && !isReservedId(id)

/** Keys of temporary chats: ordinary stored chats, deleted when the user leaves them in the app. */
const val TEMPORARY_PREFIX = "apofis-tmp-"

fun isTemporaryKey(key: String): Boolean = key.startsWith(TEMPORARY_PREFIX)

fun newSessionId(temporary: Boolean = false): String = (if (temporary) TEMPORARY_PREFIX else "apofis-") + UUID.randomUUID()

/** At most [n] characters, never ending on a high surrogate, so the text stays valid UTF-16. */
internal fun String.cutTo(n: Int): String =
    if (length <= n) this else substring(0, if (n > 0 && this[n - 1].isHighSurrogate()) n - 1 else n)

/** First non-blank line, trimmed, at most 60 characters; "" when there is none. */
fun titleFrom(text: String): String = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().cutTo(TITLE_LIMIT)

/** The longest title the app gives a chat: the server's 100 minus the longest create suffix " (9)". */
const val TITLE_MAX = 96

/** A title to send, or null when nothing is left. The server cleans it further, and what it keeps is stored. */
fun cleanTitle(text: String): String? = text.trim().cutTo(TITLE_MAX).ifEmpty { null }
