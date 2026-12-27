package com.kilon.agentvscreen.core

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GateKernelTailnetTest {
    private val ip = InetAddress.getByName("100.64.0.9")

    private fun pick(uid: Int, vararg names: String) = Gate.kernelTailnetInterface(uid, names.toList()) { it }

    private fun endpoint(
        index: Int = 42, up: Boolean = true, loopback: Boolean = false, pointToPoint: Boolean = true,
        addresses: List<InetAddress> = listOf(ip), other: InetAddress? = null,
    ) = Gate.kernelTailnetEndpoint(index, up, loopback, pointToPoint, addresses) { it == other }

    @Test fun acceptsBothPrivilegedGateIdentities() {
        assertEquals("tailscale0", pick(0, "rmnet_data0", "tailscale0", "wlan0"))
        assertEquals("tailscale0", pick(2000, "tailscale0"))
        assertNull(pick(1000, "tailscale0"))
        assertNull(pick(10001, "tailscale0"))
    }

    @Test fun requiresAnExactAndUniqueDeviceName() {
        assertNull(pick(0, "rmnet_data0", "wlan0", "tailscale1", "tailscale0x", "Tailscale0"))
        assertNull(pick(0, "tailscale0", "tailscale0"))
    }

    @Test fun requiresUpPointToPointLinkWithValidIndex() {
        assertNull(endpoint(index = -1))
        assertNull(endpoint(index = 0))
        assertNull(endpoint(up = false))
        assertNull(endpoint(loopback = true))
        assertNull(endpoint(pointToPoint = false))
    }

    @Test fun requiresOneUnambiguousTailnetIpv4() {
        val v6 = InetAddress.getByName("fd00::1")
        assertEquals(Gate.TailnetEndpoint(ip, 42), endpoint(addresses = listOf(v6, ip)))
        assertNull(endpoint(addresses = emptyList()))
        assertNull(endpoint(addresses = listOf(v6, InetAddress.getByName("192.168.1.1"))))
        assertNull(endpoint(addresses = listOf(ip, InetAddress.getByName("100.127.0.1"))))
    }

    @Test fun sharedAddressIsRejectedButSharingTheCgnatRangeIsFine() {
        assertNull(endpoint(other = ip))
        assertEquals(Gate.TailnetEndpoint(ip, 42), endpoint(other = InetAddress.getByName("100.64.0.10")))
    }

    @Test fun sameIpOnRebuiltDeviceCarriesItsNewIndex() {
        assertEquals(Gate.TailnetEndpoint(ip, 42), endpoint())
        assertEquals(Gate.TailnetEndpoint(ip, 43), endpoint(index = 43))
    }
}
