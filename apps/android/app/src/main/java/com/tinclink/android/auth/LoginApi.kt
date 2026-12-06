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

/** Phase 0 login probe. The returned token is validated and discarded, never persisted. */
object LoginApi {
    private class LoginResponse(val result: LoginResult, val token: String?)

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

    private fun loginResponse(input: ValidatedLoginInput, probe: ProbeRequest): LoginResponse {
        val connection = try {
            URL(input.serverOrigin + "api/tinc/client/login").openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return LoginResponse(LoginResult.Failure("无法创建服务端连接"), null)
        }
        return try {
            probe.attach(connection)
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            val body = requestBody(input).toByteArray(Charsets.UTF_8)
            probe.checkActive()
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != 200) {
                return LoginResponse(LoginResult.Failure("登录失败：HTTP ${connection.responseCode}"), null)
            }
            val contentType = connection.contentType?.substringBefore(';')?.trim()
            if (!contentType.equals("application/json", ignoreCase = true)) {
                return LoginResponse(LoginResult.Failure("登录响应不是 JSON"), null)
            }
            val bytes = connection.inputStream.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    probe.checkActive()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 64 * 1024) {
                        return LoginResponse(LoginResult.Failure("登录响应超过大小限制"), null)
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val text = String(bytes, Charsets.UTF_8)
            probe.checkActive()
            val result = parseSuccess(text, input.accessCode)
            val token = if (result is LoginResult.Success) JSONObject(text).getString("token") else null
            LoginResponse(result, token)
        } catch (_: Exception) {
            LoginResponse(LoginResult.Failure("登录请求失败，请检查地址和网络"), null)
        } finally {
            probe.detach(connection)
            connection.disconnect()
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

    internal fun parseSuccess(body: String, requestedCode: String): LoginResult {
        return try {
            val json = JSONObject(body)
            val status = json.opt("status")
            if (status !is Int || status <= 0) {
                return LoginResult.Failure("服务端未确认登录成功")
            }
            val sid = json.requiredString("sid")
            val netName = json.requiredString("net_name")
            if (!validIdentifier(sid) || !validIdentifier(netName) ||
                sid.equals("server_master", ignoreCase = true)
            ) {
                return LoginResult.Failure("服务端返回的节点或网络名称无效")
            }
            val nodeIp = json.requiredString("node_ip")
            json.requiredString("token")
            val returnedCode = json.opt("access_code")
            if (returnedCode != null &&
                (returnedCode !is String || !returnedCode.equals(requestedCode, true))
            ) {
                return LoginResult.Failure("服务端返回的接入码不匹配")
            }
            if (ipv4Octets(nodeIp) == null) {
                return LoginResult.Failure("服务端返回的节点 IP 无效")
            }
            val routes = json.optJSONArray("allowed_routes")
                ?: return LoginResult.Failure("登录响应缺少授权路由快照")
            if (routes.length() > 1024) {
                return LoginResult.Failure("授权路由数量超出安全上限")
            }
            val revision = json.requiredString("route_revision")
            if (revision.length > 256 || revision.trim() != revision ||
                revision.any { it.code !in 33..126 }
            ) {
                return LoginResult.Failure("路由版本格式无效")
            }
            val lease = json.opt("route_lease_seconds")
            if (lease !is Int || lease !in 30..3600) {
                return LoginResult.Failure("路由租约无效")
            }
            val uniqueRoutes = HashSet<String>()
            for (index in 0 until routes.length()) {
                val route = routes.opt(index) as? String
                    ?: return LoginResult.Failure("授权路由格式无效")
                if (!route.endsWith("/32") || route.trim() != route) {
                    return LoginResult.Failure("授权路由仅允许 IPv4 /32")
                }
                val address = route.removeSuffix("/32")
                val octets = ipv4Octets(address)
                    ?: return LoginResult.Failure("授权路由包含无效 IP")
                if (address == nodeIp || octets[0] == 0 || octets[0] == 127 ||
                    octets[0] >= 224 || (octets[0] == 169 && octets[1] == 254)
                ) {
                    return LoginResult.Failure("授权路由包含不允许的目标")
                }
                uniqueRoutes.add(route)
            }
            fun id(key: String): Long? = when (val value = json.opt(key)) {
                is Int -> value.toLong().takeIf { it > 0 }
                is Long -> value.takeIf { it > 0 }
                else -> null
            }
            LoginResult.Success(sid, netName, nodeIp, uniqueRoutes.size, id("network_id"), id("node_id"))
        } catch (_: Exception) {
            LoginResult.Failure("登录响应缺少有效节点身份")
        }
    }

    private fun JSONObject.requiredString(key: String): String =
        (opt(key) as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing $key")

    private fun ipv4Octets(value: String): List<Int>? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255 || octet.toString() != part) return null
            octet
        }
    }

    private fun validIdentifier(value: String): Boolean =
        value.length in 1..64 && value.all { it in 'a'..'z' || it in 'A'..'Z' ||
            it in '0'..'9' || it == '_' }
}
