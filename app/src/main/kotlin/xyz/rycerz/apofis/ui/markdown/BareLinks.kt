package xyz.rycerz.apofis.ui.markdown

import java.net.URI

/** The longest label of a bare address, in UTF-16 units (D12): a longer candidate is plain text, never a prefix. */
internal const val BARE_LINK_MAX_CHARS = 2048

/** A bare address in a text run: `text[start, end)` is its label and [url] is what a tap opens, a [safeUrl] result. */
internal data class BareLink(val start: Int, val end: Int, val url: String)

// An opening bracket, a quote or a delimiter run may sit before an address (A2); „ “ « ‘ are opening quotes.
private const val OPENINGS = "([{<\"'*_~\u201e\u201c\u00ab\u2018"
// The punctuation, and the closing quotes ” ’ », that a sentence puts after an address (A5 (a)).
private const val SENTENCE_END = ".,:;!?'\u201d\u2019\u00bb\u2026"
private const val CLOSERS = ")]}"
private const val DELIMITERS = "*_~"

/** White space as A2 and A4 mean it: a space character or one that Java counts as whitespace, so U+00A0 counts too. */
private fun isSpace(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

/** True for a character that may sit before an address: white space, an opening bracket, a quote or a delimiter (A2). */
internal fun isBareLinkBoundary(c: Char): Boolean = isSpace(c) || c in OPENINGS

/** True for a character that ends an address: white space, an ISO control character, `<`, `>`, `"` or a backtick (A4). */
internal fun isBareLinkTerminator(c: Char): Boolean = isSpace(c) || Character.isISOControl(c) || c in "<>\"`"

/** True for the punctuation and the closing quotes a sentence puts after an address: never part of its label (A5 (a)). */
internal fun isSentenceTrail(c: Char): Boolean = c in SENTENCE_END

/**
 * The bare web addresses of [text], in the order of their starts and never overlapping. Each starts at `http://`,
 * `https://` or `www.` in any case (A1), behind a boundary (A2) or at position 0 when [openStart] allows it (A3), and
 * ends before the first terminator (A4). Sentence punctuation, an unmatched closer and a closing delimiter are left
 * out of the label (A5, A6), and markup around an address makes it plain (A30). A token that reaches the end of the
 * text emits nothing unless [openEnd] is set (A7). A label longer than [BARE_LINK_MAX_CHARS] is plain, never cut (A8).
 * A start that is refused, whatever refused it, keeps its whole token plain: nothing inside it begins another address.
 * [BareLink.url] is what [safeUrl] accepts, with `https://` added to a `www.` address that shows its own host (A9).
 * One forward pass: every character is read a constant number of times.
 */
internal fun bareLinks(text: CharSequence, openStart: Boolean = true, openEnd: Boolean = true): List<BareLink> {
    val out = ArrayList<BareLink>()
    val n = text.length
    // The delimiters before the reading position: how many of each the text holds there (A30), and the run of one of
    // them that ends there (A5 (c)).
    var stars = 0
    var underscores = 0
    var tildes = 0
    var runOf = ' ' // the character before the reading position
    var run = 0     // its copies directly before it
    var i = 0
    while (i < n) {
        var next = i + 1
        if (startsAddress(text, i)) {
            var t = i
            while (t < n && !isBareLinkTerminator(text[t])) t++
            if ((i > 0 || openStart) && (i == 0 || isBareLinkBoundary(text[i - 1]))) {
                val e = trimmedEnd(text, i, t, runOf, run)
                val last = text[e - 1]
                val before = when (last) { '*' -> stars; '_' -> underscores; '~' -> tildes; else -> 0 }
                val refused = (t == n && !openEnd) || e - i > BARE_LINK_MAX_CHARS || (runOf != last && before % 2 == 1)
                if (!refused) target(text.subSequence(i, e).toString())?.let { out += BareLink(i, e, it) }
            }
            // The pass goes on where the token ends, never inside it, whether or not it linked (A2, A3, A10).
            next = t
        }
        while (i < next) {
            when (text[i]) { '*' -> stars++; '_' -> underscores++; '~' -> tildes++ }
            if (text[i] == runOf) run++ else { runOf = text[i]; run = 1 }
            i++
        }
    }
    return out
}

/** `http://`, `https://` or `www.` at [i] of [text], ASCII case-insensitive (A1). */
private fun startsAddress(text: CharSequence, i: Int): Boolean = when (text[i]) {
    'h', 'H' -> startsWith(text, i, "https://") || startsWith(text, i, "http://")
    'w', 'W' -> startsWith(text, i, "www.")
    else -> false
}

private fun startsWith(text: CharSequence, i: Int, literal: String): Boolean {
    if (literal.length > text.length - i) return false // a subtraction, so no index overflows
    for (k in literal.indices) {
        val c = text[i + k]
        if (c != literal[k] && !(c in 'A'..'Z' && c.lowercaseChar() == literal[k])) return false
    }
    return true
}

/**
 * The end of the label in the token text[s, t). While the last character is sentence punctuation (A5 (a)), a closer
 * the token holds more of than its opener (A6) or a delimiter that closes the run directly before the start (A5 (c)),
 * it is left out. Anything else ends the label: a delimiter that nothing closes is path data.
 */
private fun trimmedEnd(text: CharSequence, s: Int, t: Int, runOf: Char, run: Int): Int {
    val open = IntArray(3) // ( [ {
    val close = IntArray(3) // ) ] }
    for (k in s until t) {
        when (text[k]) {
            '(' -> open[0]++
            '[' -> open[1]++
            '{' -> open[2]++
            ')' -> close[0]++
            ']' -> close[1]++
            '}' -> close[2]++
        }
    }
    val dropped = IntArray(3) // * _ ~ left out so far
    var e = t
    loop@ while (e > s) {
        val c = text[e - 1]
        val closer = CLOSERS.indexOf(c)
        val delimiter = DELIMITERS.indexOf(c)
        when {
            closer >= 0 && close[closer] > open[closer] -> { close[closer]--; e-- }
            delimiter >= 0 && runOf == c && dropped[delimiter] < run -> { dropped[delimiter]++; e-- }
            isSentenceTrail(c) -> e--
            else -> break@loop
        }
    }
    return e
}

/**
 * What a tap opens for the [label] of an address (A9), or null when it is refused. A scheme address is what [safeUrl]
 * makes of its label. A `www.` address gets `https://`; its URI must have no user information, a port in range and the
 * host the label shows, and that host needs after `www.` at least two labels of ASCII letters, digits or hyphens, each
 * beginning and ending with a letter or digit, the last one letters only and at least two long. Never throws.
 */
private fun target(label: String): String? {
    try {
        if (!label.startsWith("www.", ignoreCase = true)) return safeUrl(label)
        val url = safeUrl("https://$label") ?: return null
        val uri = URI(url)
        // The host that is shown is the label up to its path, query, fragment or port.
        val cut = label.indexOfFirst { it == '/' || it == '?' || it == '#' || it == ':' }
        val shown = label.substring(0, if (cut < 0) label.length else cut)
        val host = uri.host
        if (uri.rawUserInfo != null || host != shown || uri.port !in -1..65535) return null
        if (!host.startsWith("www.", ignoreCase = true)) return null
        val labels = host.substring(4).split('.')
        val last = labels.last()
        if (labels.size < 2 || last.length < 2 || last.any { !(it in 'a'..'z' || it in 'A'..'Z') }) return null
        return url.takeIf {
            labels.all { l ->
                l.isNotEmpty() && !l.startsWith('-') && !l.endsWith('-') &&
                    l.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            }
        }
    } catch (_: RuntimeException) {
        // An older java.net.URI throws NumberFormatException on some IPv6 literals: that one address stays plain.
        return null
    }
}
