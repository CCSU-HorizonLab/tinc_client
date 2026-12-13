package com.tinclink.android.auth

import org.json.JSONObject
import org.junit.Assert.assertEquals
import java.net.ServerSocket
import java.util.concurrent.FutureTask

/** Test-only HTTP fixture for ASCII JSON requests. */
internal fun ServerSocket.replyOnce(
    endpoint: String, status: Int, type: String, reply: String,
): FutureTask<JSONObject> {
    val received = FutureTask { replyToPost(endpoint, type, reply.toByteArray(), status) }
    Thread(received).apply { isDaemon = true }.start()
    return received
}

internal fun ServerSocket.replyToPost(
    endpoint: String, type: String, bytes: ByteArray, status: Int = 200,
): JSONObject =
    accept().use { socket ->
        socket.soTimeout = 5000
        val reader = socket.getInputStream().bufferedReader()
        assertEquals("POST /api/tinc/client/$endpoint HTTP/1.1", reader.readLine())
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
        val header = "HTTP/1.1 $status Test\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(header.toByteArray() + bytes)
        socket.getOutputStream().flush()
        JSONObject(String(body))
    }
