package com.tinclink.android.vpn

import android.net.LocalServerSocket
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.annotation.WorkerThread
import java.io.IOException
import java.util.UUID

/** Local integration probe only. No Tinc, encryption or packet transport is bundled. */
object NativeTunBridge {
    private val loadFailure: LinkageError? = try {
        System.loadLibrary("tinclink_android_bridge")
        null
    } catch (error: LinkageError) {
        error
    }

    fun verify(fd: Int, service: VpnService) {
        requireBridge()
        verifyTun(fd)
        verifySocketProtection(service)
    }

    /**
     * For a future bundled, same-UID engine. Launch in the foreground (no daemon fork)
     * with DeviceType=fd and the supplied Device value, returning its trusted child PID.
     * The caller must serialize this with stop/revoke, and reap the child even on failure.
     */
    @WorkerThread
    internal fun handoff(tun: ParcelFileDescriptor, launch: (device: String) -> Int) {
        requireBridge()
        tun.dup().use { borrowed ->
            verifyTun(borrowed.fd)
            val name = "tinclink-" + UUID.randomUUID()
            // LocalServerSocket has close() on API 26 but only implements Closeable from 28.
            val server = LocalServerSocket(name)
            try {
                ParcelFileDescriptor.dup(server.fileDescriptor).use { listener ->
                    val pid = launch("@$name")
                    if (pid <= 0 || pid == android.os.Process.myPid()) {
                        throw IOException("Tinc 引擎进程身份无效")
                    }
                    transferTun(listener.fd, borrowed.fd, pid)
                }
            } finally {
                server.close()
            }
        }
    }

    private fun requireBridge() {
        if (loadFailure != null) throw IOException("Android 原生桥接库无法加载", loadFailure)
    }

    private external fun transferTun(listener: Int, fd: Int, pid: Int)
    external fun verifyTun(fd: Int)
    external fun verifySocketProtection(service: VpnService)
}
