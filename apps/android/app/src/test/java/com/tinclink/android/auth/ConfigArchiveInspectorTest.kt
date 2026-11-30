package com.tinclink.android.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ConfigArchiveInspectorTest {
    private val config = "Name = android_a\nMode = router\nAddressFamily = ipv4\nConnectTo = server_master\n"
    private val host = javaClass.getResourceAsStream("/server_master")!!.bufferedReader().use { it.readText() }

    private fun archive(conf: String = config, master: String = host, extra: String? = null): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            val files = linkedMapOf("office/tinc.conf" to conf, "office/hosts/server_master" to master)
            if (extra != null) files[extra] = "fixture"
            for ((name, content) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test fun acceptsValidatedArchive() {
        assertTrue(ConfigArchiveInspector.inspect(archive(), "office", "android_a"))
        assertTrue(TincConfigValidator.validate(config.replace("\n", "\r\n"), host, "android_a"))
    }

    @Test fun rejectsUnsafePathsWrongIdentityAndOversizedFiles() {
        assertFalse(ConfigArchiveInspector.inspect(archive(extra = "office/tinc-up"), "office", "android_a"))
        assertFalse(ConfigArchiveInspector.inspect(archive(extra = "office/hosts/../key"), "office", "android_a"))
        assertFalse(ConfigArchiveInspector.inspect(archive(), "other", "android_a"))
        assertFalse(ConfigArchiveInspector.inspect(archive(), "office", "other_node"))
        assertFalse(ConfigArchiveInspector.inspect(archive(conf = "x".repeat(65537)), "office", "android_a"))
        assertFalse(ConfigArchiveInspector.inspect(byteArrayOf(1, 2, 3), "office", "android_a"))
    }

    @Test fun rejectsUnsupportedDirectivesAndModes() {
        for (conf in listOf(
            config.replace("router", "switch"), config + "Device = /dev/tun\n",
            config + "Name = android_a\n", config.replace("server_master", "other_node"),
        )) {
            assertFalse(TincConfigValidator.validate(conf, host, "android_a"))
        }
    }

    @Test fun rejectsInvalidHostAndKeyMaterial() {
        for (master in listOf(
            host.replace("/32", "/24"), host + "Port = 600\n",
            host.substringBefore("-----BEGIN"), host.replace("PUBLIC KEY", "PRIVATE KEY"),
            host.replace("MIIB", "!!!!"), "Port = 0\n" + host,
        )) {
            assertFalse(TincConfigValidator.validate(config, master, "android_a"))
        }
    }

    @Test fun rejectsMissingHostAndInvalidUtf8() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("office/tinc.conf"))
            zip.write(config.toByteArray())
            zip.closeEntry()
        }
        assertFalse(ConfigArchiveInspector.inspect(output.toByteArray(), "office", "android_a"))
        // A separately encoded entry avoids accidentally testing ZIP CRC damage instead.
        val malformed = ByteArrayOutputStream()
        ZipOutputStream(malformed).use { zip ->
            zip.putNextEntry(ZipEntry("office/tinc.conf"))
            zip.write(byteArrayOf(0xc3.toByte(), 0x28))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("office/hosts/server_master"))
            zip.write(host.toByteArray())
            zip.closeEntry()
        }
        assertFalse(ConfigArchiveInspector.inspect(malformed.toByteArray(), "office", "android_a"))
    }
}
