package com.tinclink.android.auth

import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

internal class RouteSnapshot private constructor(
    val routes: Set<String>,
    val revision: String,
    val receivedAt: Long,
    val expiresAt: Long,
) {
    companion object {
        fun parse(json: JSONObject, ownIp: String, receivedAt: Long): RouteSnapshot {
            val routes = requireNotNull(json.optJSONArray("allowed_routes")) { "缺少授权路由快照" }
            require(routes.length() <= 1024) { "授权路由数量超出安全上限" }
            val revision = json.opt("route_revision") as? String
            require(revision != null && revision.length in 1..256 && revision.all { it.code in 33..126 }) {
                "路由版本格式无效"
            }
            val seconds = json.opt("route_lease_seconds")
            require(seconds is Int && seconds in 30..3600) { "路由租约无效" }
            val unique = buildSet {
                for (i in 0 until routes.length()) {
                    val route = routes.opt(i) as? String
                    require(route != null && route.endsWith("/32")) { "授权路由仅允许 IPv4 /32" }
                    val ip = route.removeSuffix("/32")
                    require(ip != ownIp && validAddress(ip)) { "授权路由包含不允许的目标" }
                    add(route)
                }
            }
            return RouteSnapshot(unique, revision, receivedAt, receivedAt + seconds * 1000L)
        }

        fun validAddress(value: String): Boolean {
            val parts = value.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { part ->
                if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return false
                val octet = part.toInt()
                if (octet > 255 || octet.toString() != part) return false
                octet
            }
            return octets[0] in 1..223 && octets[0] != 127 && !(octets[0] == 169 && octets[1] == 254)
        }
    }
}

internal sealed interface Heartbeat {
    class Renewed(val snapshot: RouteSnapshot) : Heartbeat
    data object Retry : Heartbeat
    data object Invalid : Heartbeat
    data object Unauthorized : Heartbeat
    data object Revoked : Heartbeat
}

/** One owner polls on the main thread. Workers can only return a result to their own session. */
internal class RouteLease(
    initial: RouteSnapshot,
    private val probe: ProbeRequest,
    private val clock: () -> Long,
    private val executor: Executor,
    heartbeat: () -> Heartbeat,
) {
    enum class State { ACTIVE, WAITING, RETRY, INVALID, UNAUTHORIZED, REVOKED, EXPIRED, STOPPED }

    private var request: (() -> Heartbeat)? = heartbeat
    private var pending: FutureTask<Heartbeat>? = null
    private var snapshot = initial
    private var lastAttemptAt = initial.receivedAt
    private var state = State.ACTIVE
    var renewals = 0
        private set

    val remainingMs get() = if (request == null) 0L else (snapshot.expiresAt - clock()).coerceAtLeast(0)
    val routes get() = if (remainingMs > 0) snapshot.routes else emptySet()

    fun poll(): State {
        val send = request ?: return state
        val task = pending
        // Sample time after observing completion so a concurrent reply cannot appear future-dated.
        val completed = task?.isDone == true
        val now = clock()
        if (now >= snapshot.expiresAt) return finish(State.EXPIRED)
        if (task != null) {
            if (!completed) return state
            pending = null
            when (val result = task.get()) {
                Heartbeat.Revoked -> return finish(State.REVOKED)
                Heartbeat.Unauthorized -> return finish(State.UNAUTHORIZED)
                Heartbeat.Invalid -> return finish(State.INVALID)
                Heartbeat.Retry -> state = State.RETRY
                is Heartbeat.Renewed -> {
                    val next = result.snapshot
                    if (next.receivedAt < lastAttemptAt || next.receivedAt > now ||
                        (snapshot.revision == next.revision && snapshot.routes != next.routes)
                    ) return finish(State.INVALID)
                    if (next.expiresAt <= now) return finish(State.EXPIRED)
                    snapshot = next
                    renewals++
                    state = State.ACTIVE
                }
            }
        }
        if (now - lastAttemptAt >= INTERVAL) {
            lastAttemptAt = now
            state = State.WAITING
            val deadline = snapshot.expiresAt
            val work = FutureTask {
                try {
                    probe.checkActive()
                    if (clock() >= deadline) Heartbeat.Invalid else send()
                } catch (_: java.io.IOException) {
                    Heartbeat.Retry
                } catch (_: Exception) {
                    Heartbeat.Invalid
                }
            }
            pending = work
            executor.execute(work)
        }
        return state
    }

    fun stop() = finish(State.STOPPED)

    private fun finish(reason: State): State {
        if (request == null) return state
        request = null
        state = reason
        pending?.cancel(true)
        pending = null
        probe.cancel()
        return reason
    }

    private companion object {
        const val INTERVAL = 20_000L
    }
}
