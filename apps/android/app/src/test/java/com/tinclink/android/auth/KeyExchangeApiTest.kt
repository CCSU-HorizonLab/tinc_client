package com.tinclink.android.auth

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class KeyExchangeApiTest {
    private val master = javaClass.getResourceAsStream("/server_master")!!.bufferedReader().use { it.readText() }

    private fun exchange(status: Int, type: String, reply: String): Pair<Boolean, JSONObject> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val received = server.replyOnce("key/upload", status, type, reply)
            val result = KeyExchangeApi.upload("http://127.0.0.1:${server.localPort}/",
                "android_a", "fixture-token", "Subnet = 10.0.11.213/32\nPUBLIC-FIXTURE", ProbeRequest())
            return (result != null) to received.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun postsOnlyPublicExchangeContractAndValidatesReturnedHost() {
        val (success, request) = exchange(200, "text/plain; charset=utf-8", master)
        assertTrue(success)
        assertEquals("android_a", request.getString("sid"))
        assertEquals("fixture-token", request.getString("token"))
        assertEquals("exchangeFile", request.getString("action"))
        assertTrue(request.getString("content").startsWith("Subnet = 10.0.11.213/32"))
        assertFalse(request.has("password"))
        assertFalse(request.toString().contains("PRIVATE KEY"))
    }

    @Test fun refusesHttpFailureJsonAndMalformedHost() {
        assertFalse(exchange(401, "application/json", "{}").first)
        assertFalse(exchange(200, "application/json", "{}").first)
        assertFalse(exchange(200, "text/plain", "success").first)
    }
}
