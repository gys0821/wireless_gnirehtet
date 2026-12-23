package io.github.gys0821.wgni

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Exchanged only on the encrypted WG03 link. Each physical method uses a
// different secret for standby discovery and authentication.
internal class StandbySession(token: ByteArray) {
    companion object {
        const val SIZE = 32
        private val random = SecureRandom()
        private val probeMarker = "WGP1".toByteArray()
        private val moveMarker = probeMarker + "WGR1".toByteArray()

        // Keep the WG03 greeting length and the WGP1 prefix for deployed
        // peers. Only a new receiver can request the extra handshake.
        fun movable() = StandbySession(moveMarker + ByteArray(SIZE - moveMarker.size).also(random::nextBytes))
    }

    // A capability prefix keeps WG03 the same size for older peers. Received
    // tokens remain byte-for-byte intact, including the 28 random suffix bytes.
    constructor() : this(probeMarker + ByteArray(SIZE - probeMarker.size).also(random::nextBytes))

    init { require(token.size == SIZE) }
    private val token = token.copyOf()
    val supportsProbe = this.token.copyOf(probeMarker.size).contentEquals(probeMarker)
    val supportsMove = this.token.copyOf(moveMarker.size).contentEquals(moveMarker)

    fun bytes() = token.copyOf()
    fun matches(other: StandbySession) = MessageDigest.isEqual(token, other.token)

    fun secret(method: Transport): String {
        require(WireMethods.bit(method) != null)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token, mac.algorithm))
        val digest = mac.doFinal("WG03/standby/${method.name}".toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    override fun toString() = "StandbySession"
}
