package com.tinclink.android.auth

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** Platform-independent key encoding; private bytes never belong in UI results. */
object NodeKeys {
    fun profile(origin: String, networkId: Long, nodeId: Long): String {
        require(networkId > 0 && nodeId > 0)
        return digest("$origin\u0000id\u0000$networkId\u0000$nodeId".toByteArray())
    }

    fun generate(): ByteArray = KeyPairGenerator.getInstance("RSA").apply {
        initialize(3072)
    }.generateKeyPair().private.encoded

    fun publicPem(privateBytes: ByteArray): String {
        val key = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privateBytes)) as RSAPrivateCrtKey
        require(key.modulus.bitLength() == 3072)
        val publicDer = der(0x30, der(0x02, key.modulus.toByteArray()) +
            der(0x02, key.publicExponent.toByteArray()))
        val body = Base64.getEncoder().encodeToString(publicDer).chunked(64).joinToString("\n")
        return "-----BEGIN RSA PUBLIC KEY-----\n$body\n-----END RSA PUBLIC KEY-----\n"
    }

    fun fingerprint(publicPem: String): String = digest(publicPem.toByteArray(Charsets.UTF_8))

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun der(tag: Int, bytes: ByteArray): ByteArray {
        val length = if (bytes.size < 128) byteArrayOf(bytes.size.toByte()) else {
            require(bytes.size <= 65535)
            if (bytes.size <= 255) byteArrayOf(0x81.toByte(), bytes.size.toByte())
            else byteArrayOf(0x82.toByte(), (bytes.size shr 8).toByte(), bytes.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + bytes
    }
}
