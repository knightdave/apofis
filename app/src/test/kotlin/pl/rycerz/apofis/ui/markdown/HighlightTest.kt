package pl.rycerz.apofis.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.apofis.ui.PurpleSeed
import pl.rycerz.apofis.ui.theme.apofisColors
import pl.rycerz.apofis.ui.theme.contrastRatio
import pl.rycerz.apofis.ui.theme.deriveScheme
import pl.rycerz.apofis.ui.theme.pageFor
import pl.rycerz.apofis.ui.theme.staticScheme

class HighlightTest {
    /** Every token of [code] in [lang]: its text and tone, in order. */
    private fun marks(code: String, lang: Lang) = tokens(code, lang)!!.let { a ->
        a.getStringAnnotations(0, a.length).sortedBy { it.start }.map { code.substring(it.start, it.end) to Tone.valueOf(it.item) }
    }

    private val S = Tone.STRING
    private val K = Tone.KEYWORD
    private val C = Tone.COMMENT
    private val N = Tone.LITERAL

    @Test
    fun everyCodeColourIsReadableInEveryTheme() {
        val code = "/* block */\nfun main() {\n    val s = \"text\"\n    return 42 // done\n}"
        for (seed in listOf(null, PurpleSeed)) for (dark in listOf(false, true)) for (pure in listOf(false, true)) {
            val base = seed?.let { if (dark) it.dark else it.light } ?: staticScheme(dark)
            val scheme = deriveScheme(base, dark, pageFor(base, dark, pure))
            val fill = apofisColors(scheme, dark).codeFill
            val used = styled(tokens(code, Lang.KOTLIN)!!, syntaxColors(dark, fill, scheme.onSurface)).spanStyles.map { it.item.color }.toSet()
            assertEquals(4, used.size) // comment, keyword, string, number
            for (c in used) assertTrue("dark=$dark pure=$pure $c", contrastRatio(c, fill) >= 4.5)
        }
    }

    @Test
    fun theLabelOfAFenceChoosesTheLanguage() {
        assertEquals(
            listOf(Lang.KOTLIN, Lang.SHELL, Lang.PYTHON, Lang.CPP, Lang.PYTHON, null, null),
            listOf("KT", "bash", "py", "c++", "python title=x.py", "brainfuck", "").map(::languageOf),
        )
        fun label(info: String) = replyBlocks("```$info\ncode\n```\n").single().lang
        assertEquals("python", label("python title=x.py"))
        assertEquals("a".repeat(LANG_MAX), label("a".repeat(500_000)))
    }

    @Test
    fun aStringOrSlashDoesNotSwallowTheCodeAfterIt() {
        assertEquals(listOf("`\\`" to S, "func" to K), marks("`\\`\nfunc", Lang.GO))
        assertEquals(listOf("'C:\\Tools\\'" to S, "echo" to K, "# show" to C), marks("d='C:\\Tools\\'; echo x # show", Lang.SHELL))
        assertEquals(listOf("'O\\'Brien'" to S, "echo" to K), marks("n=\$'O\\'Brien'; echo ok", Lang.SHELL))
        assertEquals(listOf("let" to K, "r\"C:\\\"" to S, "// c" to C), marks("let p = r\"C:\\\"; // c", Lang.RUST))
        assertEquals(listOf("if" to K, "return" to K, "true" to K), marks("if (/^https?:\\/\\//.test(url)) return true;", Lang.JAVASCRIPT))
        assertEquals(listOf("var" to K, "r'C:\\'" to S, "// c" to C), marks("var p = r'C:\\'; // c", Lang.DART))
        assertEquals(listOf("var" to K, "@\"C:\\\"" to S, "// c" to C), marks("var p = @\"C:\\\"; // c", Lang.CSHARP))
        assertEquals(listOf("'\"'" to S, "// c" to C), marks("f::<'a>('\"'); // c", Lang.RUST))
        for (lang in Lang.entries) {
            val open = marks("x = \"open\nreturn 1", lang)
            assertTrue("$lang: an unclosed string ends at its line", ("1" to N) in open)
        }
    }

    @Test
    fun highlightingNeverChangesTheCode() {
        val corpus = listOf(
            "", " \t \n\n  ", "Zażółć; Привет; 漢字; שלום 😀👩‍👩‍👧 \"😀\" // 😀", "\uD83D\uD83D\uDE00\uDE00", "a\u0000b \"\u0000\"",
            "\"", "\"\"\"", "/*", "\\", "\"a\\\n", "`\${`}`", "0x 1.2.3 1e-5",
        )
        for (lang in Lang.entries) for (code in corpus) assertEquals("$lang $code", code, tokens(code, lang)!!.text)
    }

    @Test
    fun codeOverTheLimitIsShownPlain() {
        assertTrue(tokens("x".repeat(HIGHLIGHT_MAX_CHARS), Lang.KOTLIN) != null)
        assertNull(tokens("x".repeat(HIGHLIGHT_MAX_CHARS + 1), Lang.KOTLIN))
    }
}
