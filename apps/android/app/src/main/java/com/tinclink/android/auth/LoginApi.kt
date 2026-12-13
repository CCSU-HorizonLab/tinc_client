package com.tinclink.android.auth

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

sealed interface LoginResult {
    data class Success(
        val sid: String,
        val netName: String,
        val nodeIp: String,
        val authorizedRouteCount: Int,
        val networkId: Long? = null,
        val nodeId: Long? = null,
    ) : LoginResult
    data class Failure(val message: String) : LoginResult
}

sealed interface ConfigProbeResult {
    data class Success(val sid: String, val netName: String, val keyFingerprint: String? = null,
        val keyExchanged: Boolean = false) : ConfigProbeResult
    data class Failure(val message: String) : ConfigProbeResult
}

/** Only explicit lease monitoring keeps a token in memory beyond the initial operation. */
object LoginApi {
    private class LoginResponse(val result: LoginResult, val token: String? = null, val snapshot: RouteSnapshot? = null)

    internal fun openLease(
        input: ValidatedLoginInput, probe: ProbeRequest, clock: () -> Long,
        executor: java.util.concurrent.Executor = java.util.concurrent.Executor { Thread(it).start() },
    ): Pair<LoginResult, RouteLease?> {
        val login = loginResponse(input, probe, clock)
        val identity = login.result as? LoginResult.Success ?: return login.result to null
        if (identity.networkId == null || identity.nodeId == null) {
            return LoginResult.Failure("缺少稳定节点身份，无法启动授权监测") to null
        }
        val origin = input.serverOrigin
        val token = requireNotNull(login.token)
        return identity to RouteLease(requireNotNull(login.snapshot), probe, clock, executor) {
            val reply = postJson(origin, "keepalive", configRequestBody(identity.sid, token), probe, clock)
            parseHeartbeat(reply.status, reply.json, identity.nodeIp, reply.receivedAt)
        }
    }

    fun login(input: ValidatedLoginInput, request: ProbeRequest): LoginResult =
        loginResponse(input, request).result

    fun prepareNodeKey(input: ValidatedLoginInput, probe: ProbeRequest, keys: AndroidNodeKeyStore): ConfigProbeResult {
        val response = loginResponse(input, probe).result
        if (response !is LoginResult.Success) {
            return ConfigProbeResult.Failure((response as LoginResult.Failure).message)
        }
        val networkId = response.networkId
            ?: return ConfigProbeResult.Failure("服务端缺少有效 Network ID，无法安全绑定密钥")
        val nodeId = response.nodeId
            ?: return ConfigProbeResult.Failure("服务端缺少有效 Node ID，无法安全绑定密钥")
        return try {
            probe.checkActive()
            val fingerprint = keys.ensure(input.serverOrigin, networkId, nodeId)
            probe.checkActive()
            ConfigProbeResult.Success(response.sid, response.netName, fingerprint)
        } catch (_: Exception) {
            ConfigProbeResult.Failure("本机密钥准备失败或已取消；已有密钥未自动替换")
        }
    }

    fun inspectConfiguration(input: ValidatedLoginInput, probe: ProbeRequest): ConfigProbeResult {
        val login = loginResponse(input, probe)
        val identity = login.result as? LoginResult.Success
            ?: return ConfigProbeResult.Failure((login.result as LoginResult.Failure).message)
        val token = login.token ?: return ConfigProbeResult.Failure("登录响应缺少有效令牌")
        return downloadConfiguration(input, probe, identity, token)
    }

    fun exchangeNodeKey(input: ValidatedLoginInput, probe: ProbeRequest, keys: AndroidNodeKeyStore): ConfigProbeResult {
        val login = loginResponse(input, probe)
        val identity = login.result as? LoginResult.Success
            ?: return ConfigProbeResult.Failure((login.result as LoginResult.Failure).message)
        val token = login.token ?: return ConfigProbeResult.Failure("登录响应缺少有效令牌")
        val networkId = identity.networkId ?: return ConfigProbeResult.Failure("缺少 Network ID，已停止密钥交换")
        val nodeId = identity.nodeId ?: return ConfigProbeResult.Failure("缺少 Node ID，已停止密钥交换")
        val config = downloadConfiguration(input, probe, identity, token)
        if (config is ConfigProbeResult.Failure) return config
        return try {
            probe.checkActive()
            val public = keys.publicKey(input.serverOrigin, networkId, nodeId)
            probe.checkActive()
            val host = "Subnet = ${identity.nodeIp}/32\n\n$public"
            if (!KeyExchangeApi.upload(input.serverOrigin, identity.sid, token, host, probe)) {
                return ConfigProbeResult.Failure("公钥交换未确认成功；本机密钥已保留，可重试")
            }
            ConfigProbeResult.Success(identity.sid, identity.netName, NodeKeys.fingerprint(public), true)
        } catch (_: Exception) {
            ConfigProbeResult.Failure("公钥交换失败或已取消；本机密钥已保留，服务端结果可能需重试确认")
        }
    }

    private fun downloadConfiguration(input: ValidatedLoginInput, probe: ProbeRequest,
        identity: LoginResult.Success, token: String): ConfigProbeResult {
        val connection = try {
            URL(input.serverOrigin + "api/tinc/client/config/download")
                .openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return ConfigProbeResult.Failure("无法创建配置下载连接")
        }
        return try {
            probe.attach(connection)
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/zip")
            val request = configRequestBody(identity.sid, token).toByteArray(Charsets.UTF_8)
            probe.checkActive()
            connection.outputStream.use { it.write(request) }
            if (connection.responseCode != 200) {
                return ConfigProbeResult.Failure("配置下载失败：HTTP ${connection.responseCode}")
            }
            if (!connection.contentType?.substringBefore(';')?.trim()
                    .equals("application/zip", ignoreCase = true)
            ) {
                return ConfigProbeResult.Failure("配置下载响应不是 ZIP")
            }
            val bytes = connection.inputStream.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    probe.checkActive()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 4 * 1024 * 1024) {
                        return ConfigProbeResult.Failure("配置包超过大小限制")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            probe.checkActive()
            if (ConfigArchiveInspector.inspect(bytes, identity.netName, identity.sid)) {
                ConfigProbeResult.Success(identity.sid, identity.netName)
            } else {
                ConfigProbeResult.Failure("配置包文件结构、节点身份或 Tinc 内容校验失败")
            }
        } catch (_: Exception) {
            ConfigProbeResult.Failure("配置下载失败，请检查网络与服务端")
        } finally {
            probe.detach(connection)
            connection.disconnect()
        }
    }

    private class Reply(val status: Int, val json: JSONObject?, val receivedAt: Long)

    private fun postJson(
        origin: String, endpoint: String, body: String, probe: ProbeRequest, clock: () -> Long,
    ): Reply {
        val connection = URL(origin + "api/tinc/client/" + endpoint).openConnection() as HttpURLConnection
        try {
            probe.attach(connection)
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            probe.checkActive()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status in setOf(401, 403, 410) ||
                !connection.contentType?.substringBefore(';')?.trim().equals("application/json", true)
            ) return Reply(status, null, clock())
            val stream = if (status == 200) connection.inputStream else connection.errorStream
            if (stream == null) return Reply(status, null, clock())
            val bytes = stream.use {
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    probe.checkActive()
                    val count = it.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 64 * 1024) return Reply(status, null, clock())
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val receivedAt = clock()
            probe.checkActive()
            val json = try {
                JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (_: org.json.JSONException) {
                null
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            }
            return Reply(status, json, receivedAt)
        } finally {
            probe.detach(connection)
            connection.disconnect()
        }
    }

    private fun loginResponse(
        input: ValidatedLoginInput, probe: ProbeRequest, clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    ): LoginResponse = try {
        val reply = postJson(input.serverOrigin, "login", requestBody(input), probe, clock)
        when {
            reply.status != 200 -> LoginResponse(LoginResult.Failure("登录失败：HTTP ${reply.status}"))
            reply.json == null -> LoginResponse(LoginResult.Failure("登录响应不是有效 JSON 或超过大小限制"))
            else -> parseLogin(reply.json, input.accessCode, reply.receivedAt)
        }
    } catch (_: Exception) {
        LoginResponse(LoginResult.Failure("登录请求失败，请检查地址和网络"))
    }

    internal fun parseHeartbeat(status: Int, json: JSONObject?, ownIp: String, receivedAt: Long): Heartbeat {
        when (status) {
            401, 403 -> return Heartbeat.Unauthorized
            410 -> return Heartbeat.Revoked
        }
        when (json?.opt("code")) {
            "CLIENT_TOKEN_INVALID" -> return Heartbeat.Unauthorized
            "CLIENT_NODE_REVOKED", "CLIENT_NODE_NOT_FOUND", "CLIENT_NETWORK_NOT_FOUND" -> return Heartbeat.Revoked
            "CLIENT_SESSION_UNAVAILABLE", "CLIENT_KEEPALIVE_FAILED", "CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE" -> return Heartbeat.Retry
        }
        if (status == 429 || status in 500..599) return Heartbeat.Retry
        if (status != 200 || json == null || json.opt("status") != "success" || json.has("code")) {
            return Heartbeat.Invalid
        }
        return try {
            Heartbeat.Renewed(RouteSnapshot.parse(json, ownIp, receivedAt))
        } catch (_: IllegalArgumentException) {
            Heartbeat.Invalid
        }
    }

    internal fun requestBody(input: ValidatedLoginInput): String = JSONObject()
        .put("accessCode", input.accessCode)
        .put("password", input.password)
        .toString()

    internal fun configRequestBody(sid: String, token: String): String = JSONObject()
        .put("sid", sid)
        .put("token", token)
        .toString()

    internal fun parseSuccess(body: String, requestedCode: String): LoginResult = try {
        parseLogin(JSONObject(body), requestedCode, 0).result
    } catch (_: org.json.JSONException) {
        LoginResult.Failure("登录响应不是有效 JSON")
    }

    private fun parseLogin(json: JSONObject, requestedCode: String, receivedAt: Long): LoginResponse {
        fun failure(message: String) = LoginResponse(LoginResult.Failure(message))
        val status = json.opt("status")
        if (status !is Int || status <= 0) return failure("服务端未确认登录成功")
        val sid = json.opt("sid") as? String
        val netName = json.opt("net_name") as? String
        if (sid == null || netName == null || !validIdentifier(sid) || !validIdentifier(netName) ||
            sid.equals("server_master", ignoreCase = true)
        ) return failure("服务端返回的节点或网络名称无效")
        val nodeIp = json.opt("node_ip") as? String
        if (nodeIp == null || !RouteSnapshot.validAddress(nodeIp)) return failure("服务端返回的节点 IP 无效")
        val token = json.opt("token") as? String
        if (token.isNullOrBlank()) return failure("登录响应缺少有效令牌")
        val returnedCode = json.opt("access_code")
        if (returnedCode != null && (returnedCode !is String || !returnedCode.equals(requestedCode, true))) {
            return failure("服务端返回的接入码不匹配")
        }
        val snapshot = try {
            RouteSnapshot.parse(json, nodeIp, receivedAt)
        } catch (e: IllegalArgumentException) {
            return failure(e.message ?: "授权路由无效")
        }
        fun id(key: String): Long? = when (val value = json.opt(key)) {
            is Int -> value.toLong().takeIf { it > 0 }
            is Long -> value.takeIf { it > 0 }
            else -> null
        }
        val identity = LoginResult.Success(sid, netName, nodeIp, snapshot.routes.size, id("network_id"), id("node_id"))
        return LoginResponse(identity, token, snapshot)
    }

    private fun validIdentifier(value: String): Boolean =
        value.length in 1..64 && value.all { it in 'a'..'z' || it in 'A'..'Z' ||
            it in '0'..'9' || it == '_' }
}
