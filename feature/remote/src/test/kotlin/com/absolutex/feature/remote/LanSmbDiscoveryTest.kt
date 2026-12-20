package com.absolutex.feature.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanSmbDiscoveryTest {

    @Test
    fun isPrivateIpv4_acceptsRfc1918Only() {
        assertTrue(isPrivateIpv4("10.0.0.1"))
        assertTrue(isPrivateIpv4("172.16.5.42"))
        assertTrue(isPrivateIpv4("172.31.255.254"))
        assertTrue(isPrivateIpv4("192.168.1.100"))

        assertFalse(isPrivateIpv4("172.15.0.1"))
        assertFalse(isPrivateIpv4("172.32.0.1"))
        assertFalse(isPrivateIpv4("8.8.8.8"))
        assertFalse(isPrivateIpv4("127.0.0.1"))
        assertFalse(isPrivateIpv4("192.168.1.256"))
        assertFalse(isPrivateIpv4("not-an-ip"))
        assertFalse(isPrivateIpv4(""))
    }

    @Test
    fun enumerateSubnet24Hosts_skipsSelfAndRejectsPublic() {
        val hosts = enumerateSubnet24Hosts("192.168.1.42", excludeSelf = true)
        assertEquals(253, hosts.size)
        assertFalse(hosts.contains("192.168.1.42"))
        assertTrue(hosts.contains("192.168.1.1"))
        assertTrue(hosts.contains("192.168.1.254"))

        val withSelf = enumerateSubnet24Hosts("10.0.0.5", excludeSelf = false)
        assertEquals(254, withSelf.size)
        assertTrue(withSelf.contains("10.0.0.5"))

        assertTrue(enumerateSubnet24Hosts("8.8.8.8").isEmpty())
    }

    @Test
    fun buildWsDiscoveryProbeMessage_containsMessageIdAndAction() {
        val msg = String(buildWsDiscoveryProbeMessage("test-id-123"), Charsets.UTF_8)
        assertTrue(msg.contains("urn:uuid:test-id-123"))
        assertTrue(msg.contains("Probe"))
        assertTrue(msg.contains("wsdp:Device"))
    }

    @Test
    fun parseWsDiscoveryProbeMatch_extractsHostAndFriendlyName() {
        val xml = """
            <soap:Envelope>
              <soap:Body>
                <wsd:ProbeMatches>
                  <wsd:ProbeMatch>
                    <wsd:XAddrs>http://192.168.1.20:5357/wsd/device</wsd:XAddrs>
                    <wsdp:FriendlyName>DiskStation NAS</wsdp:FriendlyName>
                  </wsd:ProbeMatch>
                  <wsd:ProbeMatch>
                    <wsd:Types>wsdp:Device</wsd:Types>
                  </wsd:ProbeMatch>
                </wsd:ProbeMatches>
              </soap:Body>
            </soap:Envelope>
        """.trimIndent()

        val parsed = parseWsDiscoveryProbeMatch(xml, fallbackHost = "192.168.1.99")
        assertEquals(2, parsed.size)
        assertEquals("192.168.1.20", parsed[0].host)
        assertEquals("DiskStation NAS", parsed[0].name)
        assertEquals(DiscoverySource.WS_DISCOVERY, parsed[0].source)
        assertEquals("192.168.1.99", parsed[1].host)
        assertEquals("192.168.1.99", parsed[1].name)
    }

    @Test
    fun parseWsDiscoveryProbeMatch_ignoresEmptyOrMalformedInput() {
        assertTrue(parseWsDiscoveryProbeMatch("", "192.168.1.1").isEmpty())
        assertTrue(parseWsDiscoveryProbeMatch("<soap:Body/>", "192.168.1.1").isEmpty())
    }

    @Test
    fun mergeDiscoveredServers_prefersHigherPrioritySourceAndRicherName() {
        val scan = DiscoveredSmbServer("192.168.1.10", "192.168.1.10", source = DiscoverySource.SUBNET_SCAN)
        val mdns = DiscoveredSmbServer("192.168.1.10", "home-nas", source = DiscoverySource.MDNS)
        val other = DiscoveredSmbServer("192.168.1.11", "192.168.1.11", source = DiscoverySource.SUBNET_SCAN)

        val merged = mergeDiscoveredServers(
            mergeDiscoveredServers(listOf(other), scan),
            mdns,
        )
        assertEquals(2, merged.size)
        assertEquals("home-nas", merged[0].name)
        assertEquals(DiscoverySource.MDNS, merged[0].source)
        assertEquals("192.168.1.11", merged[1].host)
    }
}
