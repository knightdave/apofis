package pl.rycerz.apofis.ui.markdown

import java.net.URI

// From http://, https:// or www. to white space, a control character, <, >, " or a backtick; not inside a word or a path.
private val ADDRESS = Regex("(?<![\\p{L}\\p{N}@:/._-])(?:https?://|www\\.)[^\\s\\p{Z}\\p{Cc}<>\"`]+", RegexOption.IGNORE_CASE)
private val WWW_HOST = Regex("www\\.(?:[a-z0-9-]+\\.)+[a-z]{2,}", RegexOption.IGNORE_CASE)

// The punctuation and closing quotes a sentence puts after an address.
private const val SENTENCE_END = ".,:;!?'*\u201d\u2019\u00bb\u2026"

/** The bare web addresses of [text] as LINK spans, in order. The label of each is the address a tap opens. */
internal fun bareLinks(text: String): List<MdSpan> = ADDRESS.findAll(text).mapNotNull { m ->
    val label = m.value.substring(0, labelLength(m.value))
    target(label)?.let { MdSpan(m.range.first, m.range.first + label.length, SpanKind.LINK, it) }
}.toList()

/** [token] without trailing punctuation and without closing brackets it holds more of than their openers. */
private fun labelLength(token: String): Int {
    val extra = IntArray(3) { k -> token.count { it == ")]}"[k] } - token.count { it == "([{"[k] } }
    var end = token.length
    while (end > 0) {
        val bracket = ")]}".indexOf(token[end - 1])
        if (bracket >= 0 && extra[bracket] > 0) extra[bracket]-- else if (token[end - 1] !in SENTENCE_END) break
        end--
    }
    return end
}

/**
 * What a tap opens for [label], or null when it stays plain. A `www.` address gets `https://`, and the host it then
 * names must be the one it shows: `www.a.example:80@b.example` opens nothing.
 */
private fun target(label: String): String? = try {
    if (!label.startsWith("www.", ignoreCase = true)) {
        safeUrl(label)
    } else {
        val host = label.takeWhile { it !in "/?#:" }
        // 253: the longest host name, and short enough for the pattern.
        safeUrl("https://$label")?.takeIf { host.length <= 253 && WWW_HOST.matches(host) && URI(it).host == host }
    }
} catch (_: RuntimeException) {
    null // an older java.net.URI throws NumberFormatException on some IPv6 literals
}
