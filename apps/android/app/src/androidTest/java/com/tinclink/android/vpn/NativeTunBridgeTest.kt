package com.tinclink.android.vpn

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class NativeTunBridgeTest {
    @Test fun rejectsInvalidDescriptor() {
        assertThrows(IOException::class.java) { NativeTunBridge.verifyTun(-1) }
    }

    @Test fun refusesNonTunBeforeLaunchingAndPreservesOriginal() {
        val pipe = ParcelFileDescriptor.createPipe()
        var launched = false
        try {
            assertThrows(IOException::class.java) {
                NativeTunBridge.handoff(pipe[0]) {
                    launched = true
                    1
                }
            }
            assertFalse(launched)
            Os.fstat(pipe[0].fileDescriptor)
        } finally {
            pipe.forEach { it.close() }
        }
    }

    @Test fun rejectsPipeWithoutClosingServiceOwnedDescriptor() {
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            assertThrows(IOException::class.java) { NativeTunBridge.verifyTun(pipe[0].fd) }
            // fstat fails if the native bridge accidentally closed the borrowed FD.
            Os.fstat(pipe[0].fileDescriptor)
            Os.fstat(pipe[1].fileDescriptor)
        } finally {
            pipe.forEach { it.close() }
        }
    }
}
