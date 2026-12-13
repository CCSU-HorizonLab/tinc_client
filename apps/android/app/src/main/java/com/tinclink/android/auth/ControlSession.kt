package com.tinclink.android.auth

import java.util.concurrent.Executor

/** Public material bound to a single login. Private keys remain in the node key store. */
internal class PreparedNode(
    val profile: String,
    val fingerprint: String,
    val gateway: GatewayHost,
)

/** A foreground control session owns exactly one login and its original lease clock. */
internal sealed interface ControlSession {
    class Failure(val message: String) : ControlSession

    class Active(
        val identity: LoginResult.Success,
        val lease: RouteLease,
        private val node: PreparedNode?,
    ) : ControlSession {
        val preparedNode: PreparedNode? get() = node?.takeIf { lease.remainingMs > 0 }
        fun stop() = lease.stop()
    }

    companion object {
        /** Omit publicKey for a read-only monitor. Only the explicit exchange action supplies it. */
        fun open(
            input: ValidatedLoginInput,
            probe: ProbeRequest,
            clock: () -> Long,
            executor: Executor = Executor { Thread(it).start() },
            publicKey: ((String, Long, Long) -> String)? = null,
        ): ControlSession {
            val login = LoginApi.loginResponse(input, probe, clock)
            val identity = login.result as? LoginResult.Success
                ?: return Failure((login.result as LoginResult.Failure).message)
            val networkId = identity.networkId ?: return Failure("缺少 Network ID，无法绑定授权会话")
            val nodeId = identity.nodeId ?: return Failure("缺少 Node ID，无法绑定授权会话")
            val origin = input.serverOrigin
            val token = login.token ?: return Failure("登录响应缺少有效令牌")
            val snapshot = login.snapshot ?: return Failure("缺少授权路由快照")

            fun expired(): Boolean {
                probe.checkActive()
                return clock() >= snapshot.expiresAt
            }

            try {
                if (expired()) return Failure("登录授权已到期，请重新登录")
                val prepared = if (publicKey == null) null else {
                    val config = LoginApi.downloadConfiguration(origin, probe, identity, token)
                    if (config is ConfigProbeResult.Failure) return Failure(config.message)
                    if (expired()) return Failure("下载期间授权到期，未上传公钥")
                    val pem = publicKey(origin, networkId, nodeId)
                    val host = "Subnet = ${identity.nodeIp}/32\n\n$pem"
                    if (expired()) return Failure("准备密钥期间授权到期，未上传公钥")
                    val gateway = KeyExchangeApi.upload(origin, identity.sid, token, host, probe)
                        ?: return Failure("公钥交换未确认成功，本机密钥已保留，可重试")
                    val gatewayIp = gateway.subnet.removeSuffix("/32")
                    if (gatewayIp == identity.nodeIp || !RouteSnapshot.validAddress(gatewayIp)) {
                        return Failure("网关 IP 无效或与本机节点冲突，已停止授权监测")
                    }
                    PreparedNode(NodeKeys.profile(origin, networkId, nodeId), NodeKeys.fingerprint(pem), gateway)
                }
                if (expired()) return Failure("授权已到期，无法继续监测，请重新登录")
                // Capture neither the password nor the key store in the long-lived request.
                val lease = RouteLease(snapshot, probe, clock, executor) {
                    LoginApi.heartbeat(origin, identity, token, probe, clock)
                }
                return Active(identity, lease, prepared)
            } catch (_: Exception) {
                return Failure("会话准备失败或已取消，已有密钥未自动替换，请重新登录确认")
            }
        }
    }
}
