package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.crypto.Curve25519
import com.wgtunnel.parser.crypto.Key
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * Проверка WARP-эндпоинтов настоящим WireGuard handshake initiation.
 *
 * Обычный ping/TCP до Cloudflare ничего не говорит о том, пропускает ли сеть
 * конкретный UDP endpoint. Здесь строится корректный Noise_IKpsk2 initiation
 * с ключами из конфига и ожидается handshake response (type 2).
 */
object WarpProbe {
    /**
     * UDP-порты, на которых отвечает Cloudflare WARP (каталог ByeByeRKN).
     * Сначала самые распространённые, затем остальные — чтобы заблокированный
     * стандартный порт не мешал найти рабочий.
     */
    val WARP_PORTS = listOf(
        2408, 500, 1701, 4500, 880, 894, 988,
        854, 859, 864, 878, 890, 891, 903, 908, 928, 934, 939, 942, 943,
        945, 946, 955, 968, 987, 1002, 1010, 1014, 1018, 1070, 1074, 1180,
        1387, 1843, 2371, 2506, 3138, 3476, 3581, 3854, 4177, 4198, 4233,
        5279, 5956, 7103, 7152, 7156, 7281, 7559, 8319, 8742, 8854, 8886,
        443,
    )

    /** Префиксы /24, где отвечают WARP-эндпоинты (162.159.204.x не отвечает). */
    val WARP_PREFIXES = listOf(
        "188.114.96.", "188.114.97.", "188.114.98.", "188.114.99.",
        "162.159.192.", "162.159.195.",
        "8.6.112.", "8.34.70.", "8.34.146.", "8.35.211.",
        "8.39.125.", "8.39.204.", "8.39.214.", "8.47.69.",
    )

    /** IPv6-префиксы WARP: в последних 32 битах зашит IPv4 (a29f:c001 = 162.159.192.1). */
    val WARP_IPV6_PREFIXES = listOf(
        "2606:4700:d0::a29f:c0",
        "2606:4700:d1::a29f:c0",
        "2606:4700:d0::a29f:c3",
        "2606:4700:d1::a29f:c3",
    )

    /** Базовые IPv4-хосты (по три на префикс). */
    val WARP_EDGES: List<String> = buildList {
        WARP_PREFIXES.forEach { p -> add("${p}1") }
        WARP_PREFIXES.forEach { p -> add("${p}2"); add("${p}3") }
    }

    /**
     * Приоритетные пары edge:port: разные хосты/порты и IPv6, чтобы за один
     * короткий батч проверить несколько независимых маршрутов.
     */
    val PRIORITY_ENDPOINTS = listOf(
        "188.114.96.1:2408",
        "162.159.192.1:500",
        "8.39.125.1:880",
        "162.159.195.1:2408",
        "188.114.96.1:880",
        "8.34.70.1:500",
        "162.159.192.1:2408",
        "188.114.97.1:1701",
        "8.6.112.1:1701",
        "162.159.195.1:880",
        "8.47.69.1:4500",
        "188.114.96.1:500",
        "8.34.146.1:2408",
        "162.159.192.1:1701",
        "188.114.98.1:880",
        "8.35.211.1:1701",
        "162.159.195.1:500",
        "8.39.204.1:880",
        "8.39.214.1:500",
        "188.114.96.1:894",
        "[2606:4700:d0::a29f:c001]:2408",
        "[2606:4700:d1::a29f:c001]:500",
    )

    data class Outcome(
        val host: String,
        val port: Int,
        val ok: Boolean,
        val rttMs: Double? = null,
        val error: String? = null,
    ) {
        val endpoint: String get() = endpointString(host, port)
    }

    fun endpointString(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun hostPrefixKey(host: String): String {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.contains(':')) return h.substringBeforeLast(':')
        val parts = h.split('.')
        return if (parts.size >= 4) parts.take(3).joinToString(".") else h
    }

    /**
     * Рабочие эндпоинты для реального замера пинга через туннель:
     * сначала лучший из каждого /24-префикса (разные маршруты/колокации),
     * затем остальные хосты из низкого RTT-коридора. Это позволяет найти
     * маршрут с меньшим пингом именно до игры, а не только до edge.
     */
    fun diverseWorkingEndpoints(
        outcomes: List<Outcome>,
        limit: Int = 6,
        bandMs: Double = 90.0,
    ): List<String> {
        fun effective(o: Outcome): Double {
            val base = o.rttMs ?: Double.MAX_VALUE
            // IPv6-эндпоинт может ответить на handshake, но туннель поверх него
            // на мобильных сетях часто не поднимается: ставим его после IPv4.
            return if (o.host.contains(':')) base + IPV6_ORDER_PENALTY_MS else base
        }
        val ok = outcomes.filter { it.ok && it.rttMs != null }.sortedBy { effective(it) }
        if (ok.isEmpty()) return emptyList()
        val best = effective(ok.first())
        val near = ok.filter { effective(it) - best <= bandMs }.ifEmpty { ok }
        val out = LinkedHashSet<String>()
        val prefixes = HashSet<String>()
        val hosts = HashSet<String>()
        for (o in near) {
            if (out.size >= limit) break
            if (prefixes.add(hostPrefixKey(o.host))) {
                out.add(o.endpoint)
                hosts.add(o.host)
            }
        }
        for (o in near) {
            if (out.size >= limit) break
            if (hosts.add(o.host)) out.add(o.endpoint)
        }
        for (o in near) {
            if (out.size >= limit) break
            out.add(o.endpoint)
        }
        return out.toList()
    }

    private const val IPV6_ORDER_PENALTY_MS = 25.0

    /**
     * Хосты для скана: сначала .1 из всех префиксов, затем .2/.3, случайные
     * адреса в /24 (обходят блокировку по конкретному IP) и IPv6.
     */
    fun scanHosts(extraHosts: List<String> = emptyList()): List<String> {
        val random = SecureRandom()
        val out = LinkedHashSet<String>()
        extraHosts.forEach { out.add(it) }
        WARP_PREFIXES.forEach { p -> out.add("${p}1") }
        WARP_PREFIXES.forEach { p -> out.add("${p}2"); out.add("${p}3") }
        WARP_PREFIXES.forEach { p -> out.add("${p}${4 + random.nextInt(251)}") }
        WARP_IPV6_PREFIXES.forEach { p ->
            out.add(p + "01")
            out.add(p + "02")
            out.add(p + "%02x".format(1 + random.nextInt(254)))
        }
        return out.toList()
    }

    fun candidateEndpoints(currentEndpoint: String?): List<String> {
        val out = LinkedHashSet<String>()
        val current = currentEndpoint?.trim()?.takeIf { it.isNotEmpty() }
        var currentHost: String? = null
        if (current != null) {
            val parts = ConfigTools.splitEndpoint(current)
            val host = parts?.first
            val port = parts?.second?.toIntOrNull()
            if (host != null && port != null) {
                out.add(endpointString(host, port))
                if (isWarpHost(host)) currentHost = host
            }
        }
        out.addAll(PRIORITY_ENDPOINTS)
        // Решётка host × port: в каждом подряд идущем батче разные хосты и
        // циклически сдвинутые порты, так что выборка быстро покрывает всё.
        val hosts = scanHosts(listOfNotNull(currentHost))
        val ports = WARP_PORTS
        for (round in ports.indices) {
            for (h in hosts.indices) {
                val port = ports[(round + h) % ports.size]
                out.add(endpointString(hosts[h], port))
            }
        }
        return out.toList()
    }

    /** Компактная, но разнообразная выборка для диагностики. */
    fun diagnosticsEndpoints(currentEndpoint: String?, limit: Int = 64): List<String> =
        candidateEndpoints(currentEndpoint).take(limit)

    fun isWarpHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.equals("engage.cloudflareclient.com", ignoreCase = true)) return true
        if (h.contains(':')) {
            val lower = h.lowercase()
            return lower.startsWith("2606:4700:d0::a29f:") || lower.startsWith("2606:4700:d1::a29f:")
        }
        return WARP_PREFIXES.any { h.startsWith(it) } ||
            h.startsWith("162.159.193.") || h.startsWith("162.159.204.")
    }

    fun errorLabel(error: String?): String {
        val e = error?.trim().orEmpty()
        return when {
            e.isEmpty() -> "нет ответа"
            e.equals("таймаут", ignoreCase = true) -> "таймаут"
            e.contains("PortUnreachable", ignoreCase = true) ||
                e.contains("UDP недоступен", ignoreCase = true) -> "UDP недоступен (ICMP)"
            e.contains("unreachable", ignoreCase = true) -> "нет маршрута"
            e.contains("Permission", ignoreCase = true) || e.contains("EACCES", ignoreCase = true) -> "нет доступа"
            else -> e
        }
    }

    /**
     * Проверяет эндпоинты батчами. При [stopOnFirstSuccess] возвращает батч,
     * в котором нашёлся хотя бы один рабочий endpoint (для быстрого подключения).
     * [targetWorking] задаёт, сколько рабочих endpoint'ов достаточно собрать,
     * чтобы остановиться и не сканировать остальные батчи впустую.
     * Иначе проверяет все и возвращает полный список.
     */
    suspend fun probeEndpoints(
        parsed: ParsedConfigInfo,
        endpoints: List<String>,
        timeoutMs: Int = 1100,
        parallelism: Int = 8,
        stopOnFirstSuccess: Boolean = false,
        maxBatches: Int = Int.MAX_VALUE,
        targetWorking: Int = 0,
        onProgress: (checked: Int, total: Int) -> Unit = { _, _ -> },
    ): List<Outcome> = withContext(Dispatchers.IO) {
        val results = mutableListOf<Outcome>()
        val batches = endpoints.chunked(parallelism.coerceAtLeast(1))
        val stopAt = when {
            targetWorking > 0 -> targetWorking
            stopOnFirstSuccess -> 1
            else -> Int.MAX_VALUE
        }
        var working = 0
        var batchIndex = 0
        for (chunk in batches) {
            if (batchIndex >= maxBatches) break
            val batch = coroutineScope {
                chunk.map { ep ->
                    async {
                        val parts = ConfigTools.splitEndpoint(ep)
                        val host = parts?.first
                        val port = parts?.second?.toIntOrNull()
                        if (host == null || port == null) {
                            Outcome(ep, 0, false, error = "Некорректный endpoint")
                        } else {
                            probe(parsed, host, port, timeoutMs)
                        }
                    }
                }.awaitAll()
            }
            results.addAll(batch)
            working += batch.count { it.ok }
            batchIndex++
            onProgress(results.size, endpoints.size)
            if (working >= stopAt) break
        }
        results
    }

    suspend fun probe(
        parsed: ParsedConfigInfo,
        host: String,
        port: Int,
        timeoutMs: Int = 1100,
    ): Outcome = withContext(Dispatchers.IO) {
        probeBlocking(parsed, host, port, timeoutMs)
    }

    private fun probeBlocking(
        parsed: ParsedConfigInfo,
        host: String,
        port: Int,
        timeoutMs: Int,
    ): Outcome {
        val iface = parsed.config.`interface`
        val peer = parsed.config.peers.firstOrNull()
            ?: return Outcome(host, port, false, error = "Нет peer")
        var outcome: Outcome? = null
        try {
            val privateKey = Key.fromBase64(iface.privateKey).getBytes()
            val peerPub = Key.fromBase64(peer.publicKey).getBytes()
            val sender = SecureRandom().nextInt()
            val now = System.currentTimeMillis()
            val packet = WarpCrypto.buildInitiation(
                privateKey = privateKey,
                peerPublicKey = peerPub,
                senderIndex = sender,
                epochSeconds = now / 1000,
                nanos = ((now % 1000) * 1_000_000).toInt(),
            )
            val obfuscation = buildObfuscationPackets(iface)
            val address = InetSocketAddress(host, port)
            val started = System.nanoTime()
            openSocket(host).use { socket ->
                socket.connect(address)
                fun sendInitiationSequence(sendObfuscation: Boolean) {
                    if (sendObfuscation) {
                        obfuscation.forEach { data ->
                            socket.send(DatagramPacket(data, data.size, address))
                        }
                    }
                    socket.send(DatagramPacket(packet, packet.size, address))
                }
                sendInitiationSequence(sendObfuscation = true)
                val deadline = started + timeoutMs * 1_000_000L
                var retried = false
                val buf = ByteArray(512)
                loop@ while (true) {
                    val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                    if (remainingMs <= 0) {
                        outcome = Outcome(host, port, false, error = "таймаут")
                        break@loop
                    }
                    socket.soTimeout = minOf(remainingMs, 450)
                    val response = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(response)
                    } catch (e: SocketTimeoutException) {
                        val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                        if (!retried && left > 200) {
                            retried = true
                            sendInitiationSequence(sendObfuscation = false)
                            continue@loop
                        }
                        outcome = Outcome(host, port, false, error = "таймаут")
                        break@loop
                    }
                    val rtt = (System.nanoTime() - started) / 1_000_000.0
                    if (response.length >= 92 && buf[0].toInt() == 2) {
                        val receiver = (buf[8].toLong() and 0xFF) or
                            ((buf[9].toLong() and 0xFF) shl 8) or
                            ((buf[10].toLong() and 0xFF) shl 16) or
                            ((buf[11].toLong() and 0xFF) shl 24)
                        if (receiver.toInt() == sender) {
                            outcome = Outcome(host, port, true, rttMs = rtt)
                            break@loop
                        }
                    }
                    // Чужой/шумовой ответ: если время ещё есть, повторим initiation один раз.
                    if (!retried && System.nanoTime() < deadline - 250_000_000L) {
                        retried = true
                        sendInitiationSequence(sendObfuscation = false)
                        continue@loop
                    }
                    outcome = Outcome(host, port, false, error = "нет handshake response")
                    break@loop
                }
            }
        } catch (e: Exception) {
            outcome = Outcome(host, port, false, error = describeProbeError(e))
        }
        return outcome ?: Outcome(host, port, false, error = "таймаут")
    }

    private fun openSocket(host: String): DatagramSocket {
        val socket = DatagramSocket(null)
        val bindAddr = if (host.contains(':')) InetAddress.getByName("::") else InetAddress.getByName("0.0.0.0")
        socket.bind(InetSocketAddress(bindAddr, 0))
        return socket
    }

    private fun describeProbeError(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("unreachable", ignoreCase = true) ||
                msg.contains("No route to host", ignoreCase = true) -> "нет маршрута"
            msg.contains("Permission", ignoreCase = true) ||
                msg.contains("EACCES", ignoreCase = true) -> "нет доступа"
            e is java.net.PortUnreachableException -> "UDP недоступен (ICMP)"
            msg.contains("Port unreachable", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) -> "UDP недоступен (ICMP)"
            e is java.net.SocketException && msg.isNotBlank() -> "SocketException: ${msg.take(50)}"
            else -> e.javaClass.simpleName
        }
    }

    /**
     * Пакеты, которые native-движок шлёт перед handshake initiation:
     * I1..I5 (в нашем случае QUIC-пакет из AmneziaPresets) и Jc junk-пакетов.
     */
    internal fun buildObfuscationPackets(iface: com.wgtunnel.parser.InterfaceSection): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        val specs = listOf(iface.i1, iface.i2, iface.i3, iface.i4, iface.i5)
        for (spec in specs) {
            if (spec.isNullOrBlank()) continue
            val data = parseObfSpec(spec)
            if (data.isNotEmpty()) out.add(data)
        }
        val count = (iface.jC ?: 0).coerceIn(0, 16)
        val min = (iface.jMin ?: 40).coerceAtLeast(0)
        val max = (iface.jMax ?: 70).coerceAtLeast(min)
        val random = SecureRandom()
        repeat(count) {
            val size = if (max > min) min + random.nextInt(max - min) else min
            val junk = ByteArray(size.coerceIn(1, 1200))
            random.nextBytes(junk)
            out.add(junk)
        }
        return out
    }

    internal fun parseObfSpec(spec: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val regex = Regex("<([a-zA-Z]+)(?:\\s+([^>]*))?>")
        val random = SecureRandom()
        regex.findAll(spec).forEach { m ->
            val tag = m.groupValues[1].lowercase()
            val arg = m.groupValues[2].trim()
            when (tag) {
                "b" -> {
                    val hex = arg.removePrefix("0x").removePrefix("0X").filter { it.isLetterOrDigit() }
                    if (hex.length >= 2 && hex.length % 2 == 0) {
                        runCatching {
                            out.write(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                        }
                    }
                }
                "r" -> {
                    val n = arg.toIntOrNull()?.coerceIn(0, 1200) ?: 0
                    if (n > 0) {
                        val bytes = ByteArray(n)
                        random.nextBytes(bytes)
                        out.write(bytes)
                    }
                }
                "rc", "rd" -> {
                    val n = arg.toIntOrNull()?.coerceIn(0, 1200) ?: 0
                    if (n > 0) {
                        val bytes = ByteArray(n)
                        if (tag == "rd") {
                            for (i in 0 until n) bytes[i] = ('0' + random.nextInt(10)).code.toByte()
                        } else {
                            val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                            for (i in 0 until n) bytes[i] = chars[random.nextInt(chars.length)].code.toByte()
                        }
                        out.write(bytes)
                    }
                }
            }
        }
        return out.toByteArray()
    }
}

/** Минимальная реализация используемых в WireGuard примитивов (без внешних зависимостей). */
internal object WarpCrypto {
    private const val NOISE_CONSTRUCTION = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s"
    private const val WG_IDENTIFIER = "WireGuard v1 zx2c4 Jason@zx2c4.com"
    private const val LABEL_MAC1 = "mac1----"

    fun buildInitiation(
        privateKey: ByteArray,
        peerPublicKey: ByteArray,
        senderIndex: Int,
        epochSeconds: Long,
        nanos: Int,
        reserved: ByteArray = ByteArray(3),
        ephemeralPrivateKey: ByteArray? = null,
    ): ByteArray {
        require(privateKey.size == 32)
        require(peerPublicKey.size == 32)
        require(reserved.size == 3)
        val localPub = x25519(privateKey, null)
        val ephPriv = ephemeralPrivateKey ?: Key.generatePrivateKey().getBytes()
        val ephPub = x25519(ephPriv, null)

        var chainKey = Blake2s.hash(NOISE_CONSTRUCTION.toByteArray())
        var hash = Blake2s.hash(chainKey + WG_IDENTIFIER.toByteArray())
        hash = Blake2s.hash(hash + peerPublicKey)

        chainKey = Kdf.kdf1(chainKey, ephPub)
        hash = Blake2s.hash(hash + ephPub)

        var shared = x25519(ephPriv, peerPublicKey)
        var keys = Kdf.kdf2(chainKey, shared)
        chainKey = keys.first
        val staticEnc = ChaCha20Poly1305.seal(keys.second, ByteArray(12), localPub, hash)
        hash = Blake2s.hash(hash + staticEnc)

        shared = x25519(privateKey, peerPublicKey)
        keys = Kdf.kdf2(chainKey, shared)
        val tai = 0x400000000000000aL + epochSeconds
        val timestamp = ByteArray(12)
        for (i in 0 until 8) timestamp[i] = (tai ushr (56 - 8 * i)).toByte()
        for (i in 0 until 4) timestamp[8 + i] = (nanos ushr (24 - 8 * i)).toByte()
        val tsEnc = ChaCha20Poly1305.seal(keys.second, ByteArray(12), timestamp, hash)

        val out = ByteArray(148)
        out[0] = 1
        System.arraycopy(reserved, 0, out, 1, 3)
        out[4] = senderIndex.toByte()
        out[5] = (senderIndex ushr 8).toByte()
        out[6] = (senderIndex ushr 16).toByte()
        out[7] = (senderIndex ushr 24).toByte()
        System.arraycopy(ephPub, 0, out, 8, 32)
        System.arraycopy(staticEnc, 0, out, 40, 48)
        System.arraycopy(tsEnc, 0, out, 88, 28)

        val mac1Key = Blake2s.hash(LABEL_MAC1.toByteArray() + peerPublicKey)
        val mac1 = Blake2s.hash(out.copyOfRange(0, 116), key = mac1Key, outLen = 16)
        System.arraycopy(mac1, 0, out, 116, 16)
        // mac2 остаётся нулевыми 16 байтами (cookie не запрашивался).
        return out
    }

    fun x25519(privateKey: ByteArray, publicKey: ByteArray?): ByteArray {
        val out = ByteArray(32)
        Curve25519.eval(out, 0, privateKey, publicKey)
        return out
    }
}

internal object Blake2s {
    private val IV = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19,
    )
    private val SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
    )

    fun hash(input: ByteArray, outLen: Int = 32, key: ByteArray = ByteArray(0)): ByteArray {
        require(outLen in 1..32)
        require(key.size <= 32)
        val h = IV.copyOf()
        h[0] = h[0] xor 0x01010000 xor (key.size shl 8) xor outLen

        var offset = 0
        var counter = 0L
        if (key.isNotEmpty()) {
            val block = ByteArray(64)
            System.arraycopy(key, 0, block, 0, key.size)
            if (input.isEmpty()) {
                compress(h, block, 0, true, 64L)
                return output(h, outLen)
            }
            compress(h, block, 0, false, 64L)
            counter = 64
        }
        while (input.size - offset > 64) {
            compress(h, input, offset, false, counter + 64)
            offset += 64
            counter += 64
        }
        val remaining = input.size - offset
        val last = ByteArray(64)
        if (remaining > 0) System.arraycopy(input, offset, last, 0, remaining)
        compress(h, last, 0, true, counter + remaining)
        return output(h, outLen)
    }

    private fun output(h: IntArray, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        for (i in 0 until outLen) {
            out[i] = (h[i / 4] ushr (8 * (i % 4))).toByte()
        }
        return out
    }

    private fun compress(h: IntArray, block: ByteArray, off: Int, last: Boolean, t: Long) {
        val m = IntArray(16)
        for (i in 0 until 16) {
            val p = off + i * 4
            m[i] = (block.getOrZero(p)) or
                (block.getOrZero(p + 1) shl 8) or
                (block.getOrZero(p + 2) shl 16) or
                (block.getOrZero(p + 3) shl 24)
        }
        val v = IntArray(16)
        for (i in 0 until 8) {
            v[i] = h[i]
            v[i + 8] = IV[i]
        }
        v[12] = v[12] xor t.toInt()
        v[13] = v[13] xor (t ushr 32).toInt()
        if (last) v[14] = v[14].inv()
        for (round in 0 until 10) {
            val s = SIGMA[round]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
    }

    private fun ByteArray.getOrZero(index: Int): Int =
        if (index < size) this[index].toInt() and 0xFF else 0

    private fun g(v: IntArray, a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
        v[a] = v[a] + v[b] + x
        v[d] = Integer.rotateRight(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = Integer.rotateRight(v[b] xor v[c], 12)
        v[a] = v[a] + v[b] + y
        v[d] = Integer.rotateRight(v[d] xor v[a], 8)
        v[c] = v[c] + v[d]
        v[b] = Integer.rotateRight(v[b] xor v[c], 7)
    }
}

internal object Kdf {
    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        var k = if (key.size > 64) Blake2s.hash(key) else key
        val block = ByteArray(64)
        System.arraycopy(k, 0, block, 0, k.size)
        val ipad = ByteArray(64)
        val opad = ByteArray(64)
        for (i in 0 until 64) {
            ipad[i] = (block[i].toInt() xor 0x36).toByte()
            opad[i] = (block[i].toInt() xor 0x5c).toByte()
        }
        val inner = Blake2s.hash(ipad + data)
        return Blake2s.hash(opad + inner)
    }

    fun kdf1(key: ByteArray, input: ByteArray): ByteArray {
        val prk = hmac(key, input)
        return hmac(prk, byteArrayOf(1))
    }

    fun kdf2(key: ByteArray, input: ByteArray): Pair<ByteArray, ByteArray> {
        val prk = hmac(key, input)
        val t0 = hmac(prk, byteArrayOf(1))
        val t1 = hmac(prk, t0 + byteArrayOf(2))
        return t0 to t1
    }
}

internal object ChaCha20Poly1305 {
    private val P = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val MASK128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == 32)
        require(nonce.size == 12)
        val polyKey = chachaBlock(key, 0, nonce).copyOfRange(0, 32)
        val ciphertext = ByteArray(plaintext.size)
        if (plaintext.isNotEmpty()) {
            val stream = chachaXor(key, nonce, 1, plaintext)
            System.arraycopy(stream, 0, ciphertext, 0, plaintext.size)
        }
        val macData = buildMacData(aad, ciphertext)
        val tag = poly1305(polyKey, macData)
        return ciphertext + tag
    }

    private fun chachaXor(key: ByteArray, nonce: ByteArray, startCounter: Int, input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var counter = startCounter
        var offset = 0
        while (offset < input.size) {
            val block = chachaBlock(key, counter, nonce)
            val take = minOf(64, input.size - offset)
            for (i in 0 until take) out[offset + i] = (input[offset + i].toInt() xor block[i].toInt()).toByte()
            offset += take
            counter++
        }
        return out
    }

    private fun chachaBlock(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646E
        state[2] = 0x79622D32
        state[3] = 0x6B206574
        for (i in 0 until 8) {
            val p = i * 4
            state[4 + i] = (key[p].toInt() and 0xFF) or
                ((key[p + 1].toInt() and 0xFF) shl 8) or
                ((key[p + 2].toInt() and 0xFF) shl 16) or
                ((key[p + 3].toInt() and 0xFF) shl 24)
        }
        state[12] = counter
        for (i in 0 until 3) {
            val p = i * 4
            state[13 + i] = (nonce[p].toInt() and 0xFF) or
                ((nonce[p + 1].toInt() and 0xFF) shl 8) or
                ((nonce[p + 2].toInt() and 0xFF) shl 16) or
                ((nonce[p + 3].toInt() and 0xFF) shl 24)
        }
        val x = state.copyOf()
        for (round in 0 until 10) {
            quarter(x, 0, 4, 8, 12)
            quarter(x, 1, 5, 9, 13)
            quarter(x, 2, 6, 10, 14)
            quarter(x, 3, 7, 11, 15)
            quarter(x, 0, 5, 10, 15)
            quarter(x, 1, 6, 11, 12)
            quarter(x, 2, 7, 8, 13)
            quarter(x, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = x[i] + state[i]
            out[i * 4] = v.toByte()
            out[i * 4 + 1] = (v ushr 8).toByte()
            out[i * 4 + 2] = (v ushr 16).toByte()
            out[i * 4 + 3] = (v ushr 24).toByte()
        }
        return out
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    private fun buildMacData(aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val padAad = (16 - (aad.size % 16)) % 16
        val padCt = (16 - (ciphertext.size % 16)) % 16
        val out = ByteArray(aad.size + padAad + ciphertext.size + padCt + 16)
        var p = 0
        System.arraycopy(aad, 0, out, p, aad.size); p += aad.size + padAad
        System.arraycopy(ciphertext, 0, out, p, ciphertext.size); p += ciphertext.size + padCt
        putLe64(out, p, aad.size.toLong())
        putLe64(out, p + 8, ciphertext.size.toLong())
        return out
    }

    private fun poly1305(key: ByteArray, msg: ByteArray): ByteArray {
        val rBytes = key.copyOfRange(0, 16)
        rBytes[3] = (rBytes[3].toInt() and 15).toByte()
        rBytes[7] = (rBytes[7].toInt() and 15).toByte()
        rBytes[11] = (rBytes[11].toInt() and 15).toByte()
        rBytes[15] = (rBytes[15].toInt() and 15).toByte()
        rBytes[4] = (rBytes[4].toInt() and 252).toByte()
        rBytes[8] = (rBytes[8].toInt() and 252).toByte()
        rBytes[12] = (rBytes[12].toInt() and 252).toByte()
        val r = leToBigInt(rBytes)
        val s = leToBigInt(key.copyOfRange(16, 32))
        var acc = BigInteger.ZERO
        var offset = 0
        while (offset < msg.size) {
            val len = minOf(16, msg.size - offset)
            val chunk = msg.copyOfRange(offset, offset + len)
            val n = leToBigInt(chunk).add(BigInteger.ONE.shiftLeft(8 * len))
            acc = acc.add(n).multiply(r).mod(P)
            offset += len
        }
        val tag = acc.add(s).and(MASK128)
        return bigIntToLe(tag, 16)
    }

    private fun leToBigInt(bytes: ByteArray): BigInteger {
        val rev = bytes.reversedArray()
        return BigInteger(1, rev)
    }

    private fun bigIntToLe(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray() // big-endian, possibly with a leading sign byte
        val out = ByteArray(size)
        val srcLen = minOf(raw.size, size)
        for (i in 0 until srcLen) {
            out[i] = raw[raw.size - 1 - i]
        }
        return out
    }

    private fun putLe64(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) out[offset + i] = (value ushr (8 * i)).toByte()
    }
}
