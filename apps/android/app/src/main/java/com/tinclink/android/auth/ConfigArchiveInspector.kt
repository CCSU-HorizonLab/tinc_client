package com.tinclink.android.auth

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Read-only ZIP allowlist check. Tinc directives and host keys still need full validation. */
object ConfigArchiveInspector {
    fun inspect(bytes: ByteArray, network: String): Boolean {
        if (bytes.size > 4 * 1024 * 1024 || !bytes.take(4).toByteArray()
                .contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))) return false
        val required = setOf("$network/tinc.conf", "$network/hosts/server_master")
        val permittedDirectories = setOf("$network/", "$network/hosts/")
        val seen = HashSet<String>()
        val files = HashSet<String>()
        return try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (!seen.add(name.lowercase(java.util.Locale.ROOT)) || seen.size > 4) return false
                    if (entry.isDirectory) {
                        if (name !in permittedDirectories) return false
                    } else {
                        if (name !in required || entry.size > 64 * 1024) return false
                        files.add(name)
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            if (output.size() + count > 64 * 1024) return false
                            output.write(buffer, 0, count)
                        }
                        if (output.size() == 0) return false
                    }
                    zip.closeEntry()
                }
            }
            files == required
        } catch (_: Exception) {
            false
        }
    }
}
