package com.tinclink.android.auth

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Uploads public material only. HTTP success alone does not establish a Tinc session. */
object KeyExchangeApi {
    internal fun requestBody(sid: String, token: String, host: String): String = JSONObject()
        .put("sid", sid).put("token", token).put("content", host)
        .put("action", "exchangeFile").toString()

    internal fun upload(
        origin: String, sid: String, token: String, publicHost: String, probe: ProbeRequest,
    ): Boolean {
        val connection = URL(origin + "api/tinc/client/key/upload").openConnection() as HttpURLConnection
        return try {
            probe.attach(connection)
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "text/plain")
            probe.checkActive()
            connection.outputStream.use {
                it.write(requestBody(sid, token, publicHost).toByteArray(Charsets.UTF_8))
            }
            if (connection.responseCode != 200 ||
                !connection.contentType?.substringBefore(';')?.trim().equals("text/plain", true)
            ) return false
            val bytes = connection.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    probe.checkActive()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 64 * 1024) return false
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            probe.checkActive()
            val host = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
            TincConfigValidator.validateHost(host)
        } finally {
            probe.detach(connection)
            connection.disconnect()
        }
    }
}
