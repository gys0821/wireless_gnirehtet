package io.github.gys0821.wgni

import java.security.MessageDigest
import java.security.SecureRandom

internal object PairCode {
    const val LENGTH = 16
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    fun generate() = buildString { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    fun isCodeChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'

    fun parseFixed(input: String): String? {
        val compact = input.replace(" ", "")
        if (compact.length != LENGTH || !compact.all(::isCodeChar)) return null
        return compact.uppercase()
    }

    // Discovery names are public. Only the encrypted Aware data path uses the code itself.
    fun serviceName(secret: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("wgni-fixed-v1/$secret".toByteArray())
        return "wgni-" + hash.take(12).joinToString("") { "%02x".format(it) }
    }
}
