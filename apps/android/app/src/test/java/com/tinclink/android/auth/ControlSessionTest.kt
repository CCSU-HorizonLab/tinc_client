package com.tinclink.android.auth

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ControlSessionTest {
    private fun fixture(path: String) = javaClass.getResourceAsStream("/$path")!!.bufferedReader().use { it.readText() }
    private val login = fixture("login-success.json")
    private val gateway = fixture("server_master").replace("10.254.0.1/32", "10.0.11.1/32")
    private val publicPem = "-----BEGIN RSA PUBLIC KEY-----\n" + gateway.substringAfter("-----BEGIN RSA PUBLIC KEY-----").trimStart()
    private var now = 0L

    private fun archive(sid: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("office/tinc.conf"))
            zip.write(fixture("tinc.conf").replace("client_fixture", sid).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("office/hosts/server_master"))
            zip.write(gateway.toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun exchange(
        loginResponse: String = login,
        sid: String? = "client_a",
        uploadResponse: String? = gateway,
        prepare: (ProbeRequest) -> Unit = {},
        checkResult: (ControlSession, ServerSocket, String) -> Unit,
    ) {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val origin = "http://127.0.0.1:${server.localPort}/"
            val input = ValidatedLoginInput(origin, "TL-7K9M-2Q4F", "test-only")
            val probe = ProbeRequest()
            val result = FutureTask {
                ControlSession.open(input, probe, { now }, Executor { it.run() }) { serverOrigin, network, node ->
                    assertEquals(origin, serverOrigin)
                    assertEquals(8L, network)
                    assertEquals(5L, node)
                    prepare(probe)
                    publicPem
                }
            }
            Thread(result).apply { isDaemon = true }.start()
            val request = server.replyToPost("login", "application/json", loginResponse.toByteArray())
            assertEquals("test-only", request.getString("password"))
            if (sid != null) {
                val download = server.replyToPost("config/download", "application/zip", archive(sid))
                assertSessionRequest(download, 2)
            }
            if (uploadResponse != null) {
                val upload = server.replyToPost("key/upload", "text/plain", uploadResponse.toByteArray())
                assertSessionRequest(upload, 4)
                assertEquals("Subnet = 10.0.11.211/32\n\n$publicPem", upload.getString("content"))
                assertEquals("exchangeFile", upload.getString("action"))
            }
            checkResult(result.get(5, TimeUnit.SECONDS), server, origin)
            server.soTimeout = 100
            assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
        }
    }

    private fun assertSessionRequest(request: JSONObject, size: Int) {
        assertEquals(size, request.length())
        assertEquals("client_a", request.getString("sid"))
        assertEquals("fixture-token", request.getString("token"))
        assertFalse(request.has("password"))
    }

    @Test fun oneLoginBindsConfigKeyGatewayAndRenewalUntilRevoked() {
        exchange(prepare = { now = 15_000 }) { result, server, origin ->
            val active = result as ControlSession.Active
            val node = requireNotNull(active.preparedNode)
            assertEquals(NodeKeys.profile(origin, 8, 5), node.profile)
            assertEquals(NodeKeys.fingerprint(publicPem), node.fingerprint)
            assertEquals("10.0.11.1/32", node.gateway.subnet)
            assertEquals(655, node.gateway.port)
            assertEquals(105_000L, active.lease.remainingMs)
            assertFalse(active.toString().contains("fixture-token"))
            now = 20_000
            val first = server.replyOnce("keepalive", 200, "application/json", fixture("keepalive-success.json"))
            assertEquals(RouteLease.State.WAITING, active.lease.poll())
            assertSessionRequest(first.get(5, TimeUnit.SECONDS), 2)
            assertEquals(RouteLease.State.ACTIVE, active.lease.poll())
            assertEquals(1, active.lease.renewals)
            now = 40_000
            val second = server.replyOnce("keepalive", 410, "application/json", fixture("node-revoked.json"))
            active.lease.poll()
            assertSessionRequest(second.get(5, TimeUnit.SECONDS), 2)
            assertEquals(RouteLease.State.REVOKED, active.lease.poll())
            assertNull(active.preparedNode)
            assertTrue(active.lease.routes.isEmpty())
        }
    }

    @Test fun missingStableIdStopsBeforeDownload() {
        val invalid = JSONObject(login).apply { remove("node_id") }
        exchange(invalid.toString(), sid = null, uploadResponse = null) { result, _, _ ->
            assertTrue(result is ControlSession.Failure)
        }
    }

    @Test fun wrongConfigStopsBeforeKeyAccess() {
        exchange(sid = "someone_else", uploadResponse = null, prepare = { fail("unexpected key access") }) { result, _, _ ->
            assertTrue(result is ControlSession.Failure)
        }
    }

    @Test fun expiredOrCancelledKeyPreparationNeverUploads() {
        exchange(uploadResponse = null, prepare = { now = 120_000 }) { result, _, _ ->
            assertTrue(result is ControlSession.Failure)
        }
        now = 0
        exchange(uploadResponse = null, prepare = { it.cancel() }) { result, _, _ ->
            assertTrue(result is ControlSession.Failure)
        }
    }

    @Test fun invalidGatewayOrOwnSubnetNeverEntersMonitoring() {
        for (invalid in listOf("success", gateway.replace("10.0.11.1/32", "10.0.11.211/32"))) {
            exchange(uploadResponse = invalid) { result, _, _ -> assertTrue(result is ControlSession.Failure) }
        }
    }
}
