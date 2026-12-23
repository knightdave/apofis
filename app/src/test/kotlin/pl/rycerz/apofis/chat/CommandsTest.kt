package pl.rycerz.apofis.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandsTest {
    @Test
    fun onlyASlashWordAtTheStartIsACommand() {
        val table = listOf(
            "  /NEW" to Parsed.Run(Command.NEW, ""),
            "/title Hello world" to Parsed.Run(Command.TITLE, "Hello world"),
            "/new\nmore" to Parsed.Run(Command.NEW, "more"),
            "/status" to Parsed.Unknown("status"),
            "/etc/hosts" to Parsed.Message,
            "//x" to Parsed.Message,
            "hello /new" to Parsed.Message,
        )
        for ((draft, expected) in table) assertEquals(draft, expected, parseCommand(draft))
    }

    @Test
    fun thePaletteShowsMatchesWhileTheWordIsTyped() {
        assertEquals(Command.entries, paletteMatches("/"))
        assertEquals(listOf(Command.STOP, Command.STEER), paletteMatches("/st"))
        assertEquals(emptyList<Command>(), paletteMatches("/new "))
        assertEquals(emptyList<Command>(), paletteMatches("new"))
    }
}
