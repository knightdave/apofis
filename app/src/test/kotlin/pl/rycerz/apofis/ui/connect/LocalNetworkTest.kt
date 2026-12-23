package pl.rycerz.apofis.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalNetworkTest {
    @Test
    fun asksFirstOnlyForLiteralPrivateOrLinkLocalIpv4WithoutTheGrant() {
        listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.10", "169.254.3.4")
            .forEach { assertEquals(it, true, asksForLocalNetworkFirst(it, granted = false)) }
        // Public, just outside a range, loopback, a host name, IPv6: tried first.
        listOf("8.8.8.8", "172.15.0.1", "172.32.0.1", "127.0.0.1", "hermes.local", "fd12:3456::1")
            .forEach { assertEquals(it, false, asksForLocalNetworkFirst(it, granted = false)) }
        assertEquals(false, asksForLocalNetworkFirst("10.8.0.1", granted = true))
    }
}
