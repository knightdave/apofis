package pl.rycerz.apofis.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Test
import pl.rycerz.apofis.ui.GreenSeed
import pl.rycerz.apofis.ui.PurpleSeed

class ThemeTokensTest {
    private data class Theme(val name: String, val scheme: ColorScheme, val colors: ApofisColors)

    private fun theme(name: String, base: ColorScheme, dark: Boolean, pure: Boolean): Theme {
        val scheme = deriveScheme(base, dark, pageFor(base, dark, pure))
        return Theme("$name dark=$dark pure=$pure", scheme, apofisColors(scheme, dark))
    }

    /** Static and both seeds, light and dark, pure background off and on. */
    private val themes = listOf(null to "static", PurpleSeed to "purple", GreenSeed to "green").flatMap { (seed, name) ->
        listOf(false, true).flatMap { dark ->
            val base = seed?.let { if (dark) it.dark else it.light } ?: staticScheme(dark)
            listOf(false, true).map { pure -> theme(name, base, dark, pure) }
        }
    }

    @Test
    fun thePureBackgroundIsWhiteOrBlack() {
        for (dark in listOf(false, true)) {
            val base = if (dark) PurpleSeed.dark else PurpleSeed.light
            val page = if (dark) Color.Black else Color.White
            assertEquals(page, deriveScheme(base, dark, pageFor(base, dark, pureBlack = true)).surface)
            assertEquals(base.surface, deriveScheme(base, dark, pageFor(base, dark, pureBlack = false)).surface)
        }
    }

    @Test
    fun contrastFloorsHoldInEveryTheme() {
        assertEquals(12, themes.size)
        val failures = mutableListOf<String>()
        for ((name, scheme, c) in themes) {
            fun floor(token: String, fg: Color, bg: Color, min: Double) {
                val ratio = contrastRatio(fg, bg)
                if (ratio < min) failures += "$name: $token is %.2f:1, needs $min".format(ratio)
            }
            val page = scheme.surface
            floor("muted", c.muted, page, 4.5)
            floor("sectionTitle", c.sectionTitle, page, 4.5)
            floor("quoteText", c.quoteText, page, 4.5)
            floor("tableBody", c.tableBody, page, 4.5)
            floor("primary", scheme.primary, page, 4.5)
            floor("onSurface on bubbleFill", scheme.onSurface, c.bubbleFill, 4.5)
            floor("onSurface on selectedRow", scheme.onSurface, c.selectedRow, 4.5)
            floor("timelineStrong", c.timelineStrong, c.timelineFill, 4.5)
            floor("timelineBody", c.timelineBody, c.timelineFill, 4.5)
            floor("timelineMuted", c.timelineMuted, c.timelineFill, 4.5)
            floor("codeLabel", c.codeLabel, c.codeHeaderFill, 4.5)
            floor("expandIcon", c.expandIcon, page, 3.0)
            floor("actionIcon", c.actionIcon, page, 3.0)
            floor("warning", c.warning, page, 3.0)
            floor("warning on cardFill", c.warning, c.cardFill, 3.0)
            // The scroll button without blur: its glass fill over its own page backplate, whatever content lies under it.
            floor("scroll arrow on its fill-only button", scheme.onSurface, c.glassButtonFill.compositeOver(page), 3.0)
            // The composer card without blur: its glass fill over its own page backplate, whatever content lies under it.
            val card = c.glassFill.compositeOver(page)
            floor("composer text on its fill-only card", scheme.onSurface, card, 4.5)
            floor("composer placeholder on its fill-only card", c.muted, card, 4.5)
            floor("composer expand icon on its fill-only card", c.expandIcon, card, 3.0)
            floor("composer send fill and stop outline on its fill-only card", scheme.primary, card, 3.0)
            floor("send glyph on its fill", scheme.onPrimary, scheme.primary, 3.0)
            floor("model button name", scheme.onSurface, c.chipFill, 4.5)
            floor("model button level", c.muted, c.chipFill, 4.5)
            floor("a choice's note on its card", c.muted, c.cardFill, 4.5)
            floor("the chosen one on its card", scheme.primary, c.cardFill, 4.5)
            floor("warning on timelineFill", c.warning, c.timelineFill, 3.0) // the approval card
            floor("handle over the sheet", c.handle.compositeOver(page), page, 3.0)
            floor("error on timelineFill", scheme.error, c.timelineFill, 4.5) // a failed step's title
            floor("onSurfaceVariant on timelineFill", scheme.onSurfaceVariant, c.timelineFill, 4.5) // control card text
            floor("slider unfilled track (outline) on cardFill", scheme.outline, c.cardFill, 3.0) // the chat text size slider
            floor("clarify field idle border on timelineFill", c.timelineOutline, c.timelineFill, 3.0)
            floor("image placeholder glyph and failure caption (muted text) on thumbPlaceholder", c.muted, c.thumbPlaceholder, 4.5)
            floor("thumbChipGlyph on thumbChip", c.thumbChipGlyph, c.thumbChip, 3.0)
            floor("onViewer on viewerBackdrop", c.onViewer, c.viewerBackdrop, 4.5)
            floor("switch off outline on the card", scheme.outline, c.cardFill, 3.0)
            floor("switch on track on the card", scheme.primary, c.cardFill, 3.0)
            val peak = (0..1100).maxOf { dotWave(it.toLong(), 0).alpha }
            floor("reply dots at their brightest", scheme.primary.copy(alpha = peak).compositeOver(page), page, 3.0)
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** With frosted glass on, the glass shows content of any color: what is on it stays readable over black to white. */
    @Test
    fun blurredGlassKeepsItsFloorsOverAnyContent() {
        val failures = mutableListOf<String>()
        for ((name, scheme, _) in themes) {
            val c = blurredColors(scheme, scheme.surface.luminance() < 0.5f) ?: run { failures += "$name: no blur"; null } ?: continue
            val contents = listOf(Color.Black, Color.White, scheme.onSurface, scheme.primary) + (0..255).map { Color(it, it, it) }
            fun floor(what: String, fg: Color, glass: Color, min: Double) {
                val ratio = contents.minOf { contrastRatio(fg, glass.compositeOver(it)) }
                if (ratio < min) failures += "$name: $what is %.2f:1 over some content, needs $min".format(ratio)
            }
            floor("text", scheme.onSurface, c.glassFill, 4.5)
            floor("placeholder", c.muted, c.glassFill, 4.5)
            floor("expand icon", c.expandIcon, c.glassFill, 3.0)
            floor("send fill and stop outline", scheme.primary, c.glassFill, 3.0)
            floor("scroll arrow", scheme.onSurface, c.glassButtonFill, 3.0)
        }
        assertEquals(emptyList<String>(), failures)
    }
}
