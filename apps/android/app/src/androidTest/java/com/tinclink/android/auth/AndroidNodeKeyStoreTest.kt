package com.tinclink.android.auth

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidNodeKeyStoreTest {
    @Test fun reusesKeyAndRefusesToReplaceCorruptStorage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://${UUID.randomUUID()}.invalid/"
        val profile = NodeKeys.profile(origin, 8, 5)
        val file = File(context.noBackupFilesDir, "node-keys/$profile.bin")
        try {
            val fingerprint = AndroidNodeKeyStore(context).ensure(origin, 8, 5)
            assertEquals(fingerprint, AndroidNodeKeyStore(context).ensure(origin, 8, 5))
            assertFalse(file.readText().contains("PRIVATE KEY"))
            val broken = byteArrayOf(1, 2, 3)
            file.writeBytes(broken)
            assertThrows(Exception::class.java) { AndroidNodeKeyStore(context).ensure(origin, 8, 5) }
            assertArrayEquals(broken, file.readBytes())
        } finally {
            file.delete()
        }
    }
}
