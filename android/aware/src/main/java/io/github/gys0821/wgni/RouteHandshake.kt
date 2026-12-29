package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

// This exchange replaces WINDOW_ACK only on an enhanced data connection.
// Keep each outgoing message in a single write and consume no part of the relay ID.
internal object RouteHandshake {
    const val REQUEST = 0x0a
    private const val GRANTED = 0x0b
    private const val REJECTED = 0x0c
    // v2 promises a bridge-backed VPN on A. New receivers never downgrade a
    // selected route. An older receiver can use our stricter provider safely.
    private const val ORIGINAL = 1
    private const val BRIDGED = 2
    private const val MAX_ROUTES = 32
    private const val MAX_KEY = 64
    private val alphabet = Regex("[a-z0-9._-]{1,64}")

    class Rejected(val reason: Int) : IOException("Route request rejected ($reason)")

    fun request(input: DataInputStream, output: DataOutputStream, keys: Set<String>): List<RouteGrant> {
        checkKeys(keys)
        val version = if (APP_VPN_KEY in keys) BRIDGED else ORIGINAL
        send(output, REQUEST, version, keys.size) {
            for (key in keys) writeKey(key)
        }
        when (input.readUnsignedByte()) {
            REJECTED -> {
                val reason = input.readUnsignedByte()
                if (reason !in 1..4) throw IOException("Unknown route rejection")
                throw Rejected(reason)
            }
            GRANTED -> if (input.readUnsignedByte() != version) throw IOException("Unsupported route version")
            else -> throw IOException("Missing route grant")
        }
        if (input.readUnsignedByte() != keys.size) throw IOException("Wrong route count")
        val grants = List(keys.size) {
            RouteGrant(readKey(input), input.readUnsignedShort(), input.readUnsignedByte())
        }
        checkGrants(grants, keys)
        return grants
    }

    // The caller has consumed REQUEST and already checked the radio and user consent.
    fun accept(
        input: DataInputStream, output: DataOutputStream,
        approve: (Set<String>) -> List<RouteGrant>?
    ): List<RouteGrant> {
        val version = input.readUnsignedByte()
        if (version != ORIGINAL && version != BRIDGED) reject(output, 2)
        val count = input.readUnsignedByte()
        if (count !in 1..MAX_ROUTES) throw IOException("Invalid route count")
        val keys = buildSet {
            repeat(count) {
                if (!add(readKey(input))) throw IOException("Duplicate route key")
            }
        }
        checkKeys(keys)
        val grants = approve(keys)?.toList() ?: reject(output, 4)
        checkGrants(grants, keys)
        send(output, GRANTED, version, count) {
            for (grant in grants) {
                writeKey(grant.key)
                writeShort(grant.id)
                writeByte(grant.caps)
            }
        }
        return grants
    }

    fun reject(output: DataOutputStream, reason: Int): Nothing {
        require(reason in 1..4)
        output.write(byteArrayOf(REJECTED.toByte(), reason.toByte()))
        output.flush()
        throw Rejected(reason)
    }

    private fun checkKeys(keys: Set<String>) {
        if (keys.size !in 1..MAX_ROUTES || APP_DIRECT_KEY !in keys || keys.any { !alphabet.matches(it) }) {
            throw IOException("Invalid route keys")
        }
    }

    internal fun checkGrants(grants: List<RouteGrant>, requested: Set<String>? = null) {
        if (grants.size !in 1..MAX_ROUTES) throw IOException("Invalid route count")
        val keys = grants.map { it.key }.toSet()
        checkKeys(keys)
        if (keys.size != grants.size || (requested != null && keys != requested)) {
            throw IOException("Route grant mismatch")
        }
        val ids = mutableSetOf<Int>()
        for ((key, id, caps) in grants) {
            val validId = when (key) {
                APP_DIRECT_KEY -> id == 0
                APP_VPN_KEY -> id == 1
                else -> id in 2..65534
            }
            if (!validId || !ids.add(id) || caps !in 1..3) throw IOException("Invalid route grant")
        }
    }

    private fun readKey(input: DataInputStream): String {
        val length = input.readUnsignedByte()
        if (length !in 1..MAX_KEY) throw IOException("Invalid route key length")
        val key = String(ByteArray(length).also(input::readFully), Charsets.US_ASCII)
        if (!alphabet.matches(key)) throw IOException("Invalid route key")
        return key
    }

    private fun DataOutputStream.writeKey(key: String) {
        writeByte(key.length)
        writeBytes(key) // ASCII checked before sending
    }

    private fun send(output: DataOutputStream, type: Int, version: Int, count: Int, body: DataOutputStream.() -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeByte(type)
            writeByte(version)
            writeByte(count)
            body()
        }
        bytes.writeTo(output)
        output.flush()
    }
}
