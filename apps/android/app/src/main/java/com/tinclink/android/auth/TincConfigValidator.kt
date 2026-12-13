package com.tinclink.android.auth

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

/** Validated, public gateway parameters only. Never pass raw server directives to an engine. */
internal class GatewayHost(
    val address: String,
    val port: Int?,
    val subnet: String,
    val publicKey: RSAPublicKey,
)

/** Validates downloaded input only; does not execute Tinc or configure a device. */
object TincConfigValidator {
    fun validate(config: String, host: String, sid: String): Boolean = try {
        val conf = directives(config)
        require(conf == mapOf(
            "name" to sid, "mode" to "router", "addressfamily" to "ipv4",
            "connectto" to "server_master",
        ))
        require(validateHost(host))
        true
    } catch (_: Exception) {
        false
    }

    fun validateHost(host: String): Boolean = parseHost(host) != null

    internal fun parseHost(host: String): GatewayHost? = try {
        val begin = "-----BEGIN RSA PUBLIC KEY-----"
        val end = "-----END RSA PUBLIC KEY-----"
        require(!host.contains("PRIVATE KEY"))
        val start = host.indexOf(begin)
        require(start >= 0)
        val finish = host.indexOf(end, start + begin.length)
        require(finish > start && host.substring(finish + end.length).isBlank())
        val fields = directives(host.substring(0, start))
        require(fields.keys == setOf("address", "subnet") ||
            fields.keys == setOf("address", "subnet", "port"))
        val address = fields.getValue("address")
        require(address.length in 1..253 && address.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-:"
        })
        fields["port"]?.let { require(it.toIntOrNull() in 1..65535) }
        val subnet = fields.getValue("subnet")
        require(subnet.endsWith("/32"))
        val octets = subnet.removeSuffix("/32").split('.')
        require(octets.size == 4 && octets.all {
            val number = it.toIntOrNull()
            number != null && number in 0..255 && number.toString() == it
        })
        val pem = host.substring(start + begin.length, finish)
        require(pem.all { it.isWhitespace() || it in 'A'..'Z' || it in 'a'..'z' ||
            it in '0'..'9' || it == '+' || it == '/' || it == '=' })
        val pkcs1 = Base64.getDecoder().decode(pem.filterNot { it.isWhitespace() })
        // JCA accepts SubjectPublicKeyInfo; wrap the server's PKCS#1 public key without
        // changing its bytes. The platform parser validates the RSA key structure.
        val algorithm = byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(),
            0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00)
        val spki = der(0x30, algorithm + der(0x03, byteArrayOf(0) + pkcs1))
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spki)) as RSAPublicKey
        require(key.modulus.bitLength() in 2048..8192 && key.modulus.testBit(0))
        require(key.publicExponent >= BigInteger.valueOf(3) && key.publicExponent.testBit(0))
        GatewayHost(address, fields["port"]?.toInt(), subnet, key)
    } catch (_: Exception) {
        null
    }

    private fun directives(text: String): Map<String, String> {
        require(text.none { it.isISOControl() && it !in "\r\n\t" })
        val result = HashMap<String, String>()
        for (line in text.lineSequence().map { it.trim() }) {
            if (line.isEmpty() || line.startsWith('#')) continue
            val pair = line.split('=', limit = 2)
            require(pair.size == 2 && pair[1].trim().isNotEmpty())
            val key = pair[0].trim().lowercase(Locale.ROOT)
            require(result.put(key, pair[1].trim()) == null)
        }
        return result
    }

    private fun der(tag: Int, value: ByteArray): ByteArray {
        val length = if (value.size < 128) byteArrayOf(value.size.toByte()) else {
            require(value.size <= 65535)
            if (value.size <= 255) byteArrayOf(0x81.toByte(), value.size.toByte())
            else byteArrayOf(0x82.toByte(), (value.size shr 8).toByte(), value.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + value
    }
}
