package pl.rycerz.apofis.chat

/** A stored user row split into the text to show and its images: per image the 32 hex digest prefix of the server hint, or null. */
data class UserContent(val text: String, val images: List<String?>)

private const val MAX_IMAGES = 10
private val MARKERS = setOf("[screenshot]", "[screenshot detail=low]", "[screenshot detail=high]", "[screenshot detail=auto]")
private val HINT = Regex("\\[Image attached(?: at: .*api_([0-9a-f]{32})\\.[a-z]+|: .*)\\]")

/**
 * Splits [content] into its text and the server's image block at its very end: a blank line, k hint lines, then
 * exactly k `[screenshot]` lines, k from 1 to [MAX_IMAGES]. Anything else is text with no images.
 */
fun parseUserContent(content: String): UserContent {
    val plain = UserContent(content, emptyList())
    if (!content.endsWith(']')) return plain // as every marker does: an ordinary message is not split
    val lines = content.split('\n')
    val k = lines.takeLastWhile { it in MARKERS }.size
    val blank = lines.size - 2 * k - 1
    if (k !in 1..MAX_IMAGES || blank < 0 || lines[blank].isNotEmpty()) return plain
    val images = lines.subList(blank + 1, blank + 1 + k).map { (HINT.matchEntire(it) ?: return plain).groups[1]?.value }
    return UserContent(lines.subList(0, blank).dropLastWhile { it.isBlank() }.joinToString("\n"), images)
}
