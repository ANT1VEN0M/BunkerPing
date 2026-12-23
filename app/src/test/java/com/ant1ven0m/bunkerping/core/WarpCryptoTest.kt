package com.ant1ven0m.bunkerping.core

import org.junit.Assert.assertEquals
import org.junit.Test

class WarpCryptoTest {
    private fun hex(s: String): ByteArray {
        val clean = s.filterNot { it.isWhitespace() }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun clamp(bytes: ByteArray): ByteArray {
        val b = bytes.copyOf()
        b[0] = (b[0].toInt() and 248).toByte()
        b[31] = ((b[31].toInt() and 127) or 64).toByte()
        return b
    }

    @Test
    fun blake2sVectors() {
        assertEquals(
            "508c5e8c327c14e2e1a72ba34eeb452f37458b209ed63a294d999b4c86675982",
            Blake2s.hash("abc".toByteArray()).joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "aa4938119b1dc7b87cbad0ffd200d0ae",
            Blake2s.hash("abc".toByteArray(), outLen = 16).joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "94fdf6f35b9999920dcdcaee361ad435",
            Blake2s.hash("abc".toByteArray(), outLen = 16, key = "key".toByteArray())
                .joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun initiationMatchesReference() {
        val priv = clamp(ByteArray(32) { 0x11 })
        val peerPriv = clamp(ByteArray(32) { 0x22 })
        val ephPriv = clamp(ByteArray(32) { 0x33 })
        val peerPub = WarpCrypto.x25519(peerPriv, null)
        assertEquals(
            "0faa684ed28867b97f4a6a2dee5df8ce974e76b7018e3f22a1c4cf2678570f20",
            peerPub.joinToString("") { "%02x".format(it) },
        )
        val packet = WarpCrypto.buildInitiation(
            privateKey = priv,
            peerPublicKey = peerPub,
            senderIndex = 0x11223344,
            epochSeconds = 1700000000L,
            nanos = 123456789,
            ephemeralPrivateKey = ephPriv,
        )
        val expected = "01000000443322117b0d47d93427f8311160781c7c733fd89f88970aef490d8aa0ee19a4cb8a1b14" +
            "81e498317da959fba46669572516a5e6c021bfa620bb6c56ca0082e1feae14988c2c64d024c617734a263f76a008d" +
            "f04d0f94bad8ee75ec8e699a440b4a50daa11f4b49e4391d702b229aa3b434de64bd0ca43c1c13866a44d2775f4" +
            "00000000000000000000000000000000"
        assertEquals(expected, packet.joinToString("") { "%02x".format(it) })
    }
}
