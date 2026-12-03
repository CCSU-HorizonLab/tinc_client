package com.tinclink.android.vpn

import android.net.VpnService
import java.io.IOException

/** Local integration probe only. No Tinc, encryption or packet transport is bundled. */
object NativeTunBridge {
    private val loadFailure: LinkageError? = try {
        System.loadLibrary("tinclink_android_bridge")
        null
    } catch (error: LinkageError) {
        error
    }

    fun verify(fd: Int, service: VpnService) {
        if (loadFailure != null) throw IOException("Android 原生桥接库无法加载", loadFailure)
        verifyTun(fd)
        verifySocketProtection(service)
    }

    external fun verifyTun(fd: Int)
    external fun verifySocketProtection(service: VpnService)
}
