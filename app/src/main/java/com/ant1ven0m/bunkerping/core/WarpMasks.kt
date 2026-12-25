package com.ant1ven0m.bunkerping.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Маскировка первого UDP-пакета AmneziaWG (I1) под настоящий QUIC v1 Initial
 * с TLS ClientHello и популярным российским SNI (yandex.ru, vk.com и т.п.).
 *
 * Идея и формат пакета взяты из открытого проекта ByeByeRKN (MIT, QuicMask):
 * DPI, разбирающий первый датаграм, видит обычный HTTP/3-запрос к российскому
 * сайту, а не неизвестный QUIC-пакет. Сервер Cloudflare WARP I1 игнорирует.
 */
object WarpMasks {
    private val RU_SNI = listOf(
        "yandex.ru", "ya.ru", "vk.com", "ozon.ru", "mail.ru", "rutube.ru",
        "wildberries.ru", "avito.ru", "gosuslugi.ru", "dzen.ru", "sberbank.ru",
        "tinkoff.ru", "alfabank.ru", "vtb.ru", "mts.ru", "beeline.ru",
        "megafon.ru", "2gis.ru", "kinopoisk.ru", "ok.ru", "rambler.ru",
        "rbc.ru", "lenta.ru", "ria.ru", "sber.ru", "vkvideo.ru",
    )
    private val INITIAL_SALT_V1 = "38762cf7f55934b34d179ae6a4c80cadccbb7f0a".hexToBytes()
    private const val MIN_DATAGRAM = 1200
    private const val PN_LENGTH = 4
    private const val TAG_LENGTH = 16
    private val random = SecureRandom()

    /** Случайный популярный российский SNI для маскировки QUIC/TLS. */
    fun randomRuSni(): String = RU_SNI[random.nextInt(RU_SNI.size)]

    /** Спецификация I1 для конфига AmneziaWG в формате парсера wgtunnel. */
    fun randomRuQuicI1(): String = "<b 0x${quicInitial(randomRuSni()).toHex()}>"

    fun quicInitial(sni: String): ByteArray {
        val dcid = ByteArray(8).also(random::nextBytes)
        val initialSecret = hmacSha256(INITIAL_SALT_V1, dcid)
        val clientSecret = expandLabel(initialSecret, "client in", 32)
        val key = expandLabel(clientSecret, "quic key", 16)
        val iv = expandLabel(clientSecret, "quic iv", 12)
        val hp = expandLabel(clientSecret, "quic hp", 16)

        val crypto = cryptoFrame(clientHello(sni))
        val headerWithoutLength = ByteArrayOutputStream().apply {
            write(0xC0 or (PN_LENGTH - 1))
            write(byteArrayOf(0, 0, 0, 1))
            write(dcid.size); write(dcid)
            write(0)
            write(0)
        }.toByteArray()

        val payloadLength = MIN_DATAGRAM - headerWithoutLength.size - 2 - PN_LENGTH - TAG_LENGTH
        check(payloadLength >= crypto.size) { "ClientHello does not fit into one datagram" }
        val payload = crypto.copyOf(payloadLength)

        val header = headerWithoutLength +
            varint(PN_LENGTH + payload.size + TAG_LENGTH, forceLength = 2) +
            ByteBuffer.allocate(PN_LENGTH).putInt(0).array()

        val nonce = iv.copyOf()
        for (i in 0 until PN_LENGTH) {
            nonce[nonce.size - PN_LENGTH + i] =
                (nonce[nonce.size - PN_LENGTH + i].toInt() xor header[header.size - PN_LENGTH + i].toInt()).toByte()
        }
        val aead = Cipher.getInstance("AES/GCM/NoPadding")
        aead.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LENGTH * 8, nonce))
        aead.updateAAD(header)
        val ciphertext = aead.doFinal(payload)

        val sample = ciphertext.copyOfRange(4 - PN_LENGTH, 4 - PN_LENGTH + 16)
        val mask = headerProtectionMask(hp, sample)
        header[0] = (header[0].toInt() xor (mask[0].toInt() and 0x0f)).toByte()
        val pnOffset = header.size - PN_LENGTH
        for (i in 0 until PN_LENGTH) {
            header[pnOffset + i] = (header[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        }
        return header + ciphertext
    }

    private fun headerProtectionMask(hp: ByteArray, sample: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hp, "AES"))
        return ecb.doFinal(sample)
    }

    private fun expandLabel(secret: ByteArray, label: String, length: Int): ByteArray {
        val fullLabel = "tls13 $label".toByteArray()
        val info = ByteBuffer.allocate(4 + fullLabel.size)
            .putShort(length.toShort())
            .put(fullLabel.size.toByte())
            .put(fullLabel)
            .put(0)
            .array()
        return hmacSha256(secret, info + byteArrayOf(1)).copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    private fun cryptoFrame(data: ByteArray): ByteArray =
        byteArrayOf(0x06) + varint(0) + varint(data.size) + data

    private fun clientHello(sni: String): ByteArray {
        val extensions = ByteArrayOutputStream()
        fun ext(type: Int, body: ByteArray) {
            extensions.write(u16(type)); extensions.write(u16(body.size)); extensions.write(body)
        }
        val name = sni.toByteArray()
        ext(0x0000, u16(name.size + 3) + byteArrayOf(0) + u16(name.size) + name)
        ext(0x000a, u16(6) + u16(0x001d) + u16(0x0017) + u16(0x0018))
        val sigAlgs = intArrayOf(0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
        ext(0x000d, u16(sigAlgs.size * 2) + sigAlgs.fold(ByteArray(0)) { acc, a -> acc + u16(a) })
        ext(0x0010, u16(3) + byteArrayOf(2) + "h3".toByteArray())
        ext(0x002b, byteArrayOf(2) + u16(0x0304))
        ext(0x002d, byteArrayOf(1, 1))
        val share = ByteArray(32).also(random::nextBytes)
        ext(0x0033, u16(36) + u16(0x001d) + u16(32) + share)
        ext(0x0039, transportParameters())

        val body = ByteArrayOutputStream().apply {
            write(u16(0x0303))
            write(ByteArray(32).also(random::nextBytes))
            write(0)
            write(u16(6)); write(u16(0x1301)); write(u16(0x1302)); write(u16(0x1303))
            write(1); write(0)
            write(u16(extensions.size())); write(extensions.toByteArray())
        }.toByteArray()
        return byteArrayOf(1) + byteArrayOf((body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body
    }

    private fun transportParameters(): ByteArray {
        fun param(id: Int, value: Long) = varint(id) + varint(varint(value).size) + varint(value)
        return param(0x01, 30_000) +
            param(0x03, 1472) +
            param(0x04, 15_728_640) +
            param(0x05, 6_291_456) + param(0x06, 6_291_456) + param(0x07, 6_291_456) +
            param(0x08, 100) + param(0x09, 103) +
            varint(0x0f) + varint(0)
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun varint(v: Int, forceLength: Int = 0) = varint(v.toLong(), forceLength)

    private fun varint(v: Long, forceLength: Int = 0): ByteArray {
        val length = when {
            forceLength != 0 -> forceLength
            v < 0x40 -> 1
            v < 0x4000 -> 2
            v < 0x40000000 -> 4
            else -> 8
        }
        val prefix = when (length) { 1 -> 0x00; 2 -> 0x40; 4 -> 0x80; else -> 0xC0 }
        val out = ByteArray(length) { (v ushr (8 * (length - 1 - it))).toByte() }
        out[0] = (out[0].toInt() or prefix).toByte()
        return out
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) sb.append(digits[(b.toInt() shr 4) and 0xf]).append(digits[b.toInt() and 0xf])
        return sb.toString()
    }

    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0)
        return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
