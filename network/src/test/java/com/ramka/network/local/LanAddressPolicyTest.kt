package com.ramka.network.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanAddressPolicyTest {
    @Test fun `private link-local and loopback allowed`() {
        listOf("192.168.1.5", "10.0.0.7", "172.16.4.2", "172.31.255.1", "169.254.10.10", "127.0.0.1", "fe80::1", "fd12:3456::1", "::1")
            .forEach { assertTrue(it, LanAddressPolicy.allows(it)) }
    }

    @Test fun `public addresses rejected`() {
        listOf("8.8.8.8", "1.1.1.1", "172.32.0.1", "100.64.0.1", "2001:4860:4860::8888")
            .forEach { assertFalse(it, LanAddressPolicy.allows(it)) }
    }

    @Test fun `host names are never resolved`() {
        listOf("example.com", "localhost", "my-phone.local", "").forEach { assertFalse(it, LanAddressPolicy.allows(it)) }
    }
}
