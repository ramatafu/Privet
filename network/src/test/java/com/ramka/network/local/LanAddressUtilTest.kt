package com.ramka.network.local

import com.ramka.network.local.LanAddressUtil.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class LanAddressUtilTest {
    private fun c(name: String, ip: String) = Candidate(name, InetAddress.getByName(ip) as Inet4Address)

    @Test fun `wifi address wins over a mobile data interface listed first`() {
        assertEquals("192.168.1.37", LanAddressUtil.pick(listOf(c("rmnet_data0", "10.45.12.9"), c("wlan0", "192.168.1.37"))))
    }

    @Test fun `only a cellular interface gives no address`() {
        assertNull(LanAddressUtil.pick(listOf(c("rmnet_data0", "100.64.3.2"), c("ccmni1", "10.1.2.3"))))
    }

    @Test fun `a private address beats a link-local one`() {
        assertEquals("192.168.0.5", LanAddressUtil.pick(listOf(c("wlan0", "169.254.7.7"), c("eth0", "192.168.0.5"))))
    }

    @Test fun `vpn and wifi direct interfaces are never used`() {
        assertNull(LanAddressUtil.pick(listOf(c("tun0", "10.8.0.2"), c("p2p0", "192.168.49.1"))))
    }

    @Test fun `a public address is never offered even on wifi`() {
        assertNull(LanAddressUtil.pick(listOf(c("wlan0", "8.8.8.8"))))
    }

    @Test fun `an unfamiliar interface name still works when nothing better exists`() {
        assertEquals("172.16.4.9", LanAddressUtil.pick(listOf(c("foo0", "172.16.4.9"))))
    }

    @Test fun `hotspot interface is accepted`() {
        assertEquals("192.168.43.1", LanAddressUtil.pick(listOf(c("rmnet_data1", "10.9.9.9"), c("ap0", "192.168.43.1"))))
    }
}
