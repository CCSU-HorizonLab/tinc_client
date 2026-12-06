package com.tinclink.android.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidNodeKeyStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "node-keys")

    /** Existing corrupt/unreadable keys fail closed; this operation never rotates them. */
    fun ensure(origin: String, networkId: Long, nodeId: Long): String =
        NodeKeys.fingerprint(publicKey(origin, networkId, nodeId))

    fun publicKey(origin: String, networkId: Long, nodeId: Long): String = synchronized(lock) {
        val profile = NodeKeys.profile(origin, networkId, nodeId)
        check(root.isDirectory || root.mkdirs())
        RandomAccessFile(File(root, ".lock"), "rw").use { fileLock ->
            fileLock.channel.lock().use {
                val file = AtomicFile(File(root, "$profile.bin"))
                val exists = file.baseFile.exists() || File(root, "$profile.bin.bak").exists()
                val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                var master = keystore.getKey(ALIAS, null) as? SecretKey
                if (master == null) {
                    if (exists || root.listFiles().orEmpty().any { it.name.endsWith(".bin") || it.name.endsWith(".bak") }) {
                        throw IOException("本机密钥保护材料缺失，已停止操作")
                    }
                    master = KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                        init(KeyGenParameterSpec.Builder(ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256).build())
                    }.generateKey()
                }
                val privateBytes = if (exists) {
                    if (file.baseFile.length() > 16384) throw IOException("本机密钥文件无效")
                    val stored = file.readFully()
                    require(stored.size in 29..16384 && stored[0] == 1.toByte())
                    Cipher.getInstance("AES/GCM/NoPadding").run {
                        init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, stored.copyOfRange(1, 13)))
                        updateAAD(profile.toByteArray())
                        doFinal(stored, 13, stored.size - 13)
                    }
                } else NodeKeys.generate()
                try {
                    val publicPem = NodeKeys.publicPem(privateBytes)
                    if (!exists) {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, master)
                        cipher.updateAAD(profile.toByteArray())
                        require(cipher.iv.size == 12)
                        val encrypted = byteArrayOf(1) + cipher.iv + cipher.doFinal(privateBytes)
                        val output = file.startWrite()
                        try {
                            output.write(encrypted)
                            file.finishWrite(output)
                        } catch (error: Exception) {
                            file.failWrite(output)
                            throw error
                        }
                    }
                    publicPem
                } finally {
                    privateBytes.fill(0)
                }
            }
        }
    }

    companion object {
        private val lock = Any()
        private const val ALIAS = "tinclink-node-key-wrap-v1"
    }
}
