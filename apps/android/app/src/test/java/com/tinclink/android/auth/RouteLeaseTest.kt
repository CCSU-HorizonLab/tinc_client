package com.tinclink.android.auth

import com.tinclink.android.auth.RouteLease.State
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class RouteLeaseTest {
    private var now = 0L
    private val direct = Executor { it.run() }
    private val ownIp = "10.0.11.211"
    private fun fixture(name: String) = javaClass.getResourceAsStream("/$name.json")!!
        .bufferedReader().use { it.readText() }
    private fun success() = JSONObject(fixture("keepalive-success"))
    private fun snapshot(json: JSONObject = success()) = RouteSnapshot.parse(json, ownIp, now)
    private fun session(executor: Executor = direct, send: () -> Heartbeat) =
        RouteLease(snapshot(), ProbeRequest(), { now }, executor, send)

    @Test fun loginAndHeartbeatUseRealHttpAndTheSameSessionWithoutResendingPassword() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val login = server.replyOnce("login", 200, "application/json", fixture("login-success"))
            val input = ValidatedLoginInput("http://127.0.0.1:${server.localPort}/", "TL-7K9M-2Q4F", "test-only")
            val session = ControlSession.open(input, ProbeRequest(), { now }, direct) as ControlSession.Active
            assertNull(session.preparedNode)
            val lease = session.lease
            assertEquals(input.accessCode, login.get(5, TimeUnit.SECONDS).getString("accessCode"))
            now = 19_999
            assertEquals(State.ACTIVE, lease.poll())
            val reply = server.replyOnce("keepalive", 200, "application/json; charset=utf-8", fixture("keepalive-success"))
            now = 20_000
            assertEquals(State.WAITING, lease.poll())
            val body = reply.get(5, TimeUnit.SECONDS)
            assertEquals(2, body.length())
            assertEquals("client_a", body.getString("sid"))
            assertEquals("fixture-token", body.getString("token"))
            now = 21_500
            assertEquals(State.ACTIVE, lease.poll())
            assertEquals(118_500L, lease.remainingMs)
            assertEquals(1, lease.renewals)
            assertEquals(2, lease.routes.size)
            val unavailable = server.replyOnce("keepalive", 503, "application/json", fixture("route-unavailable"))
            now = 40_000
            lease.poll()
            unavailable.get(5, TimeUnit.SECONDS)
            assertEquals(State.RETRY, lease.poll())
            assertEquals(100_000L, lease.remainingMs)
            val revoked = server.replyOnce("keepalive", 410, "application/json", fixture("node-revoked"))
            now = 60_000
            lease.poll()
            revoked.get(5, TimeUnit.SECONDS)
            assertEquals(State.REVOKED, lease.poll())
            assertTrue(lease.routes.isEmpty())
        }
    }

    @Test fun statusAndBusinessErrorsCannotIssueALease() {
        fun parse(status: Int, name: String) =
            LoginApi.parseHeartbeat(status, JSONObject(fixture(name)), ownIp, now)
        assertEquals(Heartbeat.Unauthorized, parse(401, "keepalive-success"))
        assertEquals(Heartbeat.Revoked, parse(410, "keepalive-success"))
        assertEquals(Heartbeat.Retry, parse(503, "keepalive-success"))
        assertEquals(Heartbeat.Retry, parse(503, "route-unavailable"))
        assertEquals(Heartbeat.Unauthorized, parse(200, "token-invalid"))
        assertEquals(Heartbeat.Revoked, parse(404, "node-not-found"))
        assertEquals(Heartbeat.Revoked, parse(200, "node-revoked"))
        assertEquals(Heartbeat.Invalid, parse(200, "login-success"))
    }

    @Test fun heartbeatRequiresValidLeaseAndSafeRoutes() {
        fun parse(json: JSONObject) = LoginApi.parseHeartbeat(200, json, ownIp, now)
        for (seconds in listOf(30, 3600)) {
            assertTrue(parse(success().put("route_lease_seconds", seconds)) is Heartbeat.Renewed)
        }
        for (seconds in listOf(29, 3601, "120", 120.5)) {
            assertEquals(Heartbeat.Invalid, parse(success().put("route_lease_seconds", seconds)))
        }
        for (route in listOf("0.0.0.0/0", "$ownIp/32", "10.0.11.0/24", "127.0.0.1/32")) {
            assertEquals(Heartbeat.Invalid, parse(success().put("allowed_routes", JSONArray().put(route))))
        }
        for (key in listOf("route_revision", "allowed_routes", "route_lease_seconds")) {
            assertEquals(Heartbeat.Invalid, parse(success().apply { remove(key) }))
        }
    }

    @Test fun revisionChangeReplacesRoutesButConflictingContentsStopAuthorization() {
        var target = "10.0.11.1/32"
        val lease = session {
            Heartbeat.Renewed(snapshot(success().put("route_revision", "new")
                .put("allowed_routes", JSONArray().put(target))))
        }
        now = 20_000
        lease.poll()
        assertEquals(State.ACTIVE, lease.poll())
        assertEquals(setOf(target), lease.routes)
        target = "10.0.11.212/32"
        now = 40_000
        lease.poll()
        assertEquals(State.INVALID, lease.poll())
        assertTrue(lease.routes.isEmpty())
    }

    @Test fun transientFailureKeepsOldDeadlineAndOnlyValidRenewalExtendsIt() {
        var count = 0
        val lease = session {
            when (++count) {
                1 -> throw SocketTimeoutException()
                2 -> Heartbeat.Retry
                else -> Heartbeat.Renewed(snapshot())
            }
        }
        for (time in listOf(20_000L, 40_000L)) {
            now = time
            lease.poll()
            assertEquals(State.RETRY, lease.poll())
            assertEquals(120_000L - now, lease.remainingMs)
        }
        now = 60_000
        lease.poll()
        assertEquals(State.ACTIVE, lease.poll())
        assertEquals(120_000L, lease.remainingMs)
    }

    @Test fun delayedSuccessCannotReviveAnExpiredOrStoppedSession() {
        for (stop in listOf(false, true)) {
            now = 0
            val lease = session { Heartbeat.Renewed(snapshot()) }
            now = 20_000
            lease.poll()
            if (stop) lease.stop() else now = 120_000
            assertEquals(if (stop) State.STOPPED else State.EXPIRED, lease.poll())
            assertEquals(0, lease.renewals)
            assertTrue(lease.routes.isEmpty())
        }
    }

    @Test fun aSlowRequestDoesNotOverlapAndCannotRunAfterExpiry() {
        val queue = mutableListOf<Runnable>()
        var calls = 0
        val lease = session(Executor { queue.add(it) }) { calls++; Heartbeat.Renewed(snapshot()) }
        for (time in listOf(20_000L, 40_000L, 110_000L)) {
            now = time
            assertEquals(State.WAITING, lease.poll())
        }
        now = 120_000
        queue.single().run()
        assertEquals(0, calls)
        assertEquals(State.EXPIRED, lease.poll())
        assertTrue(lease.routes.isEmpty())
    }

    @Test fun terminalFailuresNeverRetry() {
        for ((failure, state) in listOf(Heartbeat.Revoked to State.REVOKED,
            Heartbeat.Unauthorized to State.UNAUTHORIZED, Heartbeat.Invalid to State.INVALID)) {
            now = 0
            var calls = 0
            val lease = session { calls++; failure }
            now = 20_000
            lease.poll()
            assertEquals(state, lease.poll())
            now = 40_000
            assertEquals(state, lease.poll())
            assertTrue(lease.routes.isEmpty())
            assertEquals(1, calls)
        }
    }

    @Test fun aCancelledWorkerCannotAffectANewSession() {
        val queue = mutableListOf<Runnable>()
        var sends = 0
        val old = session(Executor { queue.add(it) }) { sends++; Heartbeat.Revoked }
        now = 20_000
        old.poll()
        old.stop()
        val current = session { Heartbeat.Renewed(snapshot()) }
        queue.single().run()
        assertEquals(0, sends)
        assertEquals(State.STOPPED, old.poll())
        assertEquals(State.ACTIVE, current.poll())
        assertEquals(2, current.routes.size)
    }
}
