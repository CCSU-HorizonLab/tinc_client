package com.tinclink.android.auth

import org.junit.Assert.*
import org.junit.Test

class NodeKeysTest {
    @Test fun stableProfileIsolatesServerNetworkAndNode() {
        val profile = NodeKeys.profile("https://vpn.example.com/", 8, 5)
        assertEquals(profile, NodeKeys.profile("https://vpn.example.com/", 8, 5))
        assertNotEquals(profile, NodeKeys.profile("https://other.example.com/", 8, 5))
        assertNotEquals(profile, NodeKeys.profile("https://vpn.example.com/", 9, 5))
        assertNotEquals(profile, NodeKeys.profile("https://vpn.example.com/", 8, 6))
        assertThrows(IllegalArgumentException::class.java) { NodeKeys.profile("https://vpn.example.com/", 0, 5) }
    }

    @Test fun rsaPublicKeyUsesTincPkcs1AndIsStableForSamePrivateKey() {
        val privateBytes = NodeKeys.generate()
        try {
            val pem = NodeKeys.publicPem(privateBytes)
            assertEquals(pem, NodeKeys.publicPem(privateBytes))
            assertTrue(pem.startsWith("-----BEGIN RSA PUBLIC KEY-----"))
            assertFalse(pem.contains("PRIVATE"))
            val config = "Name = android_a\nMode = router\nAddressFamily = ipv4\nConnectTo = server_master"
            assertTrue(TincConfigValidator.validate(config,
                "Address = 192.0.2.1\nSubnet = 10.0.11.1/32\n$pem", "android_a"))
            assertEquals(64, NodeKeys.fingerprint(pem).length)
        } finally { privateBytes.fill(0) }
        assertThrows(Exception::class.java) { NodeKeys.publicPem(byteArrayOf(1, 2, 3)) }
    }
}
