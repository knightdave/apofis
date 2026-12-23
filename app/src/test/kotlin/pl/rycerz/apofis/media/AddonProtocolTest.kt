package pl.rycerz.apofis.media

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A release build names its own commit in the add-on's install command: the plugin there must speak the app's protocol. */
class AddonProtocolTest {
    @Test
    fun thePluginOfThisCommitSpeaksTheAppsProtocol() {
        val plugin = File("../server/apofis-media")
        val declared = Regex("(?m)^PROTOCOL = ([0-9]+)$").find(File(plugin, "media_core.py").readText())
        assertEquals("$APP_PROTOCOL", declared?.groupValues?.get(1))
        assertTrue(File(plugin, "plugin.yaml").isFile && File(plugin, "__init__.py").isFile)
    }
}
