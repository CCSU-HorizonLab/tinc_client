package com.tinclink.android.auth

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class KeyExchangeApiTest {
    private val master = javaClass.getResourceAsStream("/server_master")!!.bufferedReader().use { it.readText() }

    private fun exchange(status: Int, type: String, reply: String): Pair<Boolean, JSONObject> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val received = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    assertEquals("POST /api/tinc/client/key/upload HTTP/1.1", reader.readLine())
                    var length = 0
                    while (true) {
                        val line = reader.readLine() ?: error("Incomplete HTTP request")
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                    }
                    require(length in 1..8192)
                    val body = CharArray(length)
                    var read = 0
                    while (read < length) {
                        val count = reader.read(body, read, length - read)
                        check(count > 0)
                        read += count
                    }
                    val bytes = reply.toByteArray(Charsets.UTF_8)
                    val header = "HTTP/1.1 $status Test\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(header.toByteArray() + bytes)
                    socket.getOutputStream().flush()
                    JSONObject(String(body))
                }
            }
            Thread(received).apply { isDaemon = true }.start()
            val result = KeyExchangeApi.upload("http://127.0.0.1:${server.localPort}/",
                "android_a", "fixture-token", "Subnet = 10.0.11.213/32\nPUBLIC-FIXTURE", ProbeRequest())
            return result to received.get(5, TimeUnit.SECONDS)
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
