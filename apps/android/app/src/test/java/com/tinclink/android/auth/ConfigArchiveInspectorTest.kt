package com.tinclink.android.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ConfigArchiveInspectorTest {
    private fun archive(vararg names: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for (name in names) {
                zip.putNextEntry(ZipEntry(name))
                if (!name.endsWith('/')) zip.write("fixture".toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test fun acceptsOnlyTheTwoExpectedFiles() {
        assertTrue(ConfigArchiveInspector.inspect(
            archive("office/tinc.conf", "office/hosts/server_master"), "office"))
        assertTrue(ConfigArchiveInspector.inspect(
            archive("office/", "office/hosts/", "office/tinc.conf", "office/hosts/server_master"),
            "office"))
    }

    @Test fun rejectsUnsafeAndIncompleteArchives() {
        val required = arrayOf("office/tinc.conf", "office/hosts/server_master")
        assertFalse(ConfigArchiveInspector.inspect(archive("office/tinc.conf"), "office"))
        assertFalse(ConfigArchiveInspector.inspect(archive(*required, "office/tinc-up"), "office"))
        assertFalse(ConfigArchiveInspector.inspect(archive(*required, "office/hosts/client.key"), "office"))
        assertFalse(ConfigArchiveInspector.inspect(archive(*required, "office/hosts/../key"), "office"))
        assertFalse(ConfigArchiveInspector.inspect(archive(*required), "other"))
        assertFalse(ConfigArchiveInspector.inspect(byteArrayOf(1, 2, 3), "office"))
    }

    @Test fun rejectsOversizedDecompressedFile() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("office/tinc.conf"))
            zip.write(ByteArray(64 * 1024 + 1))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("office/hosts/server_master"))
            zip.write("fixture".toByteArray())
            zip.closeEntry()
        }
        assertFalse(ConfigArchiveInspector.inspect(output.toByteArray(), "office"))
    }
}
