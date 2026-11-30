package com.tinclink.android.auth

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Read-only ZIP allowlist and Tinc content check. */
object ConfigArchiveInspector {
    fun inspect(bytes: ByteArray, network: String, sid: String): Boolean {
        if (bytes.size > 4 * 1024 * 1024 || !bytes.take(4).toByteArray()
                .contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))) return false
        val required = setOf("$network/tinc.conf", "$network/hosts/server_master")
        val permittedDirectories = setOf("$network/", "$network/hosts/")
        val seen = HashSet<String>()
        val files = HashSet<String>()
        val contents = HashMap<String, String>()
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
                        contents[name] = Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(output.toByteArray())).toString()
                    }
                    zip.closeEntry()
                }
            }
            files == required && TincConfigValidator.validate(
                contents.getValue("$network/tinc.conf"),
                contents.getValue("$network/hosts/server_master"), sid,
            )
        } catch (_: Exception) {
            false
        }
    }
}
