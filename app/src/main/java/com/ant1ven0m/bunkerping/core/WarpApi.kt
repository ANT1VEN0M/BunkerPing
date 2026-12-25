package com.ant1ven0m.bunkerping.core

import android.util.Base64
import com.wgtunnel.parser.crypto.Key
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Устройство WARP, зарегистрированное для MASQUE (Connect-IP поверх HTTP/2 или HTTP/3).
 * Это отдельное устройство: при включении MASQUE Cloudflare заменяет ключ устройства,
 * поэтому AmneziaWG-аккаунт не может использоваться одновременно с ним.
 */
data class MasqueAccount(
    val id: String,
    val token: String,
    /** Приватный ключ P-256: base64 DER (PKCS#8 или SEC 1). */
    val privateKey: String,
    /** Публичный ключ сервера для пиннинга, PEM. */
    val endpointPublicKey: String,
    val endpointV4: String,
    val endpointV6: String,
    val addressV4: String,
    val addressV6: String,
) {
    fun toJson(): String = JSONObject()
        .put("id", id).put("token", token).put("privateKey", privateKey)
        .put("endpointPublicKey", endpointPublicKey)
        .put("endpointV4", endpointV4).put("endpointV6", endpointV6)
        .put("addressV4", addressV4).put("addressV6", addressV6)
        .toString()

    companion object {
        fun fromJson(json: String): MasqueAccount = JSONObject(json).run {
            MasqueAccount(
                id = getString("id"),
                token = getString("token"),
                privateKey = getString("privateKey"),
                endpointPublicKey = getString("endpointPublicKey"),
                endpointV4 = optString("endpointV4"),
                endpointV6 = optString("endpointV6"),
                addressV4 = getString("addressV4"),
                addressV6 = optString("addressV6"),
            )
        }

        /** "162.159.198.2:0" или "[2606:4700:103::]:0" без порта и скобок. */
        fun hostOf(endpoint: String): String =
            if (endpoint.startsWith("[")) {
                endpoint.substringBefore(']').removePrefix("[")
            } else {
                endpoint.substringBeforeLast(':', endpoint)
            }
    }
}

/**
 * Регистрация бесплатного Cloudflare WARP и генерация AmneziaWG-конфига
 * (QUIC-имитация I1 + junk-пакеты, чтобы handshake проходил через DPI/ТСПУ),
 * а также регистрация MASQUE-устройства для сетей, где UDP почти полностью блокируется.
 * Ключи создаются на устройстве и никуда не отправляются, кроме публичного ключа в API WARP.
 */
object WarpApi {
    // api.devices.cloudflare.com — актуальный хост API, доступен там, где
    // api.cloudflareclient.com блокируется/таймаутит.
    private val API_HOSTS = listOf("api.devices.cloudflare.com", "api.cloudflareclient.com")
    private val API_PATHS = listOf("/v0a2158/reg", "/v0a3531/reg")
    private const val ROUND_TIMEOUT_MS = 5_000L
    private const val CONNECT_TIMEOUT_MS = 2_000
    private const val READ_TIMEOUT_MS = 3_500

    // MASQUE использует ту же регистрацию официального Android-клиента (v0a4471).
    private val MASQUE_HOSTS = listOf(
        "api.devices.cloudflare.com",
        "zero-trust-client.cloudflareclient.com",
        "api.cloudflareclient.com",
    )
    private const val MASQUE_PATH = "/v0a4471/reg"
    private val MASQUE_HEADERS = mapOf(
        "User-Agent" to "WARP for Android",
        "CF-Client-Version" to "a-6.35-4471",
    )
    private const val MASQUE_TIMEOUT_MS = 6_000L
    private const val MASQUE_CONNECT_TIMEOUT_MS = 2_500
    private const val MASQUE_READ_TIMEOUT_MS = 4_000

    private val random = SecureRandom()

    private val apiExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "warp-api").apply { isDaemon = true }
    }

    suspend fun register(
        edgeHost: String = "188.114.96.1",
        port: Int = 880,
        onProgress: (String) -> Unit = {},
    ): Result<StoredConfig> =
        withContext(Dispatchers.IO) {
            try {
                // Чистая реализация Curve25519 из парсера wgtunnel — работает на всех API без провайдера X25519.
                val privKey = Key.generatePrivateKey()
                val pubKey = Key.generatePublicKey(privKey)
                val pubB64 = Base64.encodeToString(pubKey.getBytes(), Base64.NO_WRAP)
                val privB64 = Base64.encodeToString(privKey.getBytes(), Base64.NO_WRAP)

                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                val reqBody = JSONObject().apply {
                    put("key", pubB64)
                    put("install_id", "")
                    put("fcm_token", "")
                    put("tos", sdf.format(Date()))
                    put("model", "PC")
                    put("serial_number", UUID.randomUUID().toString().replace("-", "").take(16))
                    put("key_type", "curve25519")
                    put("tunnel_type", "wireguard")
                    put("locale", "en_US")
                    put("warp_enabled", true)
                }.toString()

                var response: ApiResult.Ok? = null
                var lastDetail = ""
                for (round in 0 until 2) {
                    onProgress(
                        if (round == 0) "Регистрация WARP: запрос к Cloudflare…"
                        else "Регистрация WARP: повторная попытка…"
                    )
                    when (val res = requestRegistration(reqBody)) {
                        is ApiResult.Ok -> {
                            response = res
                            break
                        }
                        is ApiResult.Error -> {
                            lastDetail = res.message
                            if (round == 0) delay(350)
                        }
                    }
                }
                val ok = response
                    ?: return@withContext Result.failure(
                        IllegalStateException(
                            "Не удалось зарегистрировать WARP (таймаут ~10 с)" +
                                (if (lastDetail.isNotBlank()) ": $lastDetail" else "") +
                                ". Проверьте доступ к ${API_HOSTS.joinToString(" / ")} кнопкой «Диагностика WARP»."
                        )
                    )

                val root = JSONObject(ok.body)
                if (!root.optBoolean("warp_enabled", false)) {
                    return@withContext Result.failure(
                        IllegalStateException("Cloudflare не включил WARP для нового устройства (warp_enabled=false)")
                    )
                }
                val cfg = root.getJSONObject("config")
                val iface = cfg.getJSONObject("interface")
                val addresses = iface.getJSONObject("addresses")
                val v4 = addresses.optString("v4", "172.16.0.2")
                val v6 = addresses.optString("v6", "")
                val peers = cfg.getJSONArray("peers")
                val peerPub = peers.getJSONObject(0).getString("public_key")
                val addr = if (v6.isNotBlank()) "$v4/32, $v6/128" else "$v4/32"
                val raw = buildString {
                    appendLine("[Interface]")
                    appendLine("PrivateKey = $privB64")
                    appendLine("Address = $addr")
                    appendLine("DNS = 1.1.1.1, 1.0.0.1")
                    appendLine("MTU = 1280")
                    appendLine("Jc = 4")
                    appendLine("Jmin = 40")
                    appendLine("Jmax = 70")
                    appendLine("S1 = 0")
                    appendLine("S2 = 0")
                    appendLine("S3 = 0")
                    appendLine("S4 = 0")
                    appendLine("H1 = 1")
                    appendLine("H2 = 2")
                    appendLine("H3 = 3")
                    appendLine("H4 = 4")
                    appendLine("I1 = ${WarpMasks.randomRuQuicI1()}")
                    appendLine()
                    appendLine("[Peer]")
                    appendLine("PublicKey = $peerPub")
                    appendLine("AllowedIPs = 0.0.0.0/0, ::/0")
                    appendLine("Endpoint = $edgeHost:$port")
                    appendLine("PersistentKeepalive = 15")
                }
                // Проверяем, что сгенерированный конфиг корректен для движка.
                ConfigTools.parse(raw)
                val stored = StoredConfig(
                    id = UUID.randomUUID().toString(),
                    name = "WARP auto",
                    raw = raw,
                    source = "warp-api",
                    createdAt = System.currentTimeMillis(),
                    endpoint = "$edgeHost:$port",
                    kind = "WARP",
                )
                Result.success(stored)
            } catch (e: Exception) {
                Result.failure(
                    IllegalStateException("Не удалось зарегистрировать WARP: ${ConfigTools.formatError(e)}")
                )
            }
        }

    /**
     * Регистрирует устройство WARP для MASQUE так же, как официальный Android-клиент:
     * сначала регистрация с Curve25519-ключом, затем PATCH ключа на P-256 (secp256r1)
     * и переключение туннеля на masque.
     */
    suspend fun registerMasque(onProgress: (String) -> Unit = {}): Result<MasqueAccount> =
        withContext(Dispatchers.IO) {
            try {
                val wgPriv = Key.generatePrivateKey()
                val wgPub = Key.generatePublicKey(wgPriv)
                val wgPubB64 = Base64.encodeToString(wgPub.getBytes(), Base64.NO_WRAP)
                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                val serial = ByteArray(8).also { random.nextBytes(it) }
                    .joinToString("") { "%02x".format(it) }
                val regBody = JSONObject().apply {
                    put("key", wgPubB64)
                    put("install_id", "")
                    put("fcm_token", "")
                    put("tos", sdf.format(Date()))
                    put("model", "PC")
                    put("serial_number", serial)
                    put("os_version", "")
                    put("key_type", "curve25519")
                    put("tunnel_type", "wireguard")
                    put("locale", "en_US")
                }.toString()

                var reply: ApiResult.Ok? = null
                var lastDetail = ""
                for (round in 0 until 2) {
                    onProgress(
                        if (round == 0) "Регистрация MASQUE: запрос к Cloudflare…"
                        else "Регистрация MASQUE: повторная попытка…"
                    )
                    when (val res = requestMasqueRegistration(regBody)) {
                        is ApiResult.Ok -> {
                            reply = res
                            break
                        }
                        is ApiResult.Error -> {
                            lastDetail = res.message
                            if (round == 0) delay(350)
                        }
                    }
                }
                val ok = reply ?: return@withContext Result.failure(
                    IllegalStateException(
                        "Не удалось зарегистрировать MASQUE-устройство" +
                            (if (lastDetail.isNotBlank()) ": $lastDetail" else "") + "."
                    )
                )
                val root = unwrap(JSONObject(ok.body))
                val id = root.optString("id")
                val token = root.optString("token")
                if (id.isBlank() || token.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException("Cloudflare вернул неполные данные регистрации MASQUE")
                    )
                }

                val ec = KeyPairGenerator.getInstance("EC").apply {
                    initialize(ECGenParameterSpec("secp256r1"))
                }.generateKeyPair()
                val patchBody = JSONObject().apply {
                    put("key", Base64.encodeToString(ec.public.encoded, Base64.NO_WRAP))
                    put("key_type", "secp256r1")
                    put("tunnel_type", "masque")
                }.toString()

                val hosts = listOf(ok.host) + MASQUE_HOSTS.filter { it != ok.host }
                var enrolled: JSONObject? = null
                var patchDetail = ""
                for (host in hosts) {
                    when (
                        val res = doJson(
                            baseUrl = "https://$host",
                            path = "$MASQUE_PATH/$id",
                            method = "PATCH",
                            body = patchBody,
                            bearer = token,
                            headers = MASQUE_HEADERS,
                            connectTimeoutMs = MASQUE_CONNECT_TIMEOUT_MS,
                            readTimeoutMs = MASQUE_READ_TIMEOUT_MS,
                        )
                    ) {
                        is ApiResult.Ok -> {
                            enrolled = unwrap(JSONObject(res.body))
                            break
                        }
                        is ApiResult.Error -> patchDetail = res.message
                    }
                }
                val enrolledRoot = enrolled ?: return@withContext Result.failure(
                    IllegalStateException(
                        "Не удалось включить MASQUE для устройства" +
                            (if (patchDetail.isNotBlank()) ": $patchDetail" else "")
                    )
                )
                val cfg = enrolledRoot.getJSONObject("config")
                val iface = cfg.getJSONObject("interface")
                val addresses = iface.getJSONObject("addresses")
                val peer = cfg.getJSONArray("peers").getJSONObject(0)
                val endpoint = peer.getJSONObject("endpoint")
                val account = MasqueAccount(
                    id = id,
                    token = token,
                    privateKey = Base64.encodeToString(ec.private.encoded, Base64.NO_WRAP),
                    endpointPublicKey = peer.getString("public_key"),
                    endpointV4 = MasqueAccount.hostOf(endpoint.optString("v4")),
                    endpointV6 = MasqueAccount.hostOf(endpoint.optString("v6")),
                    addressV4 = addresses.getString("v4"),
                    addressV6 = addresses.optString("v6"),
                )
                Result.success(account)
            } catch (e: Exception) {
                Result.failure(
                    IllegalStateException("Не удалось зарегистрировать MASQUE: ${ConfigTools.formatError(e)}")
                )
            }
        }

    private sealed interface ApiResult {
        data class Ok(val body: String, val host: String = "") : ApiResult
        data class Error(val message: String) : ApiResult
    }

    private fun unwrap(json: JSONObject): JSONObject = json.optJSONObject("result") ?: json

    /**
     * Параллельно пробует оба хоста и оба пути API с жёстким общим дедлайном [ROUND_TIMEOUT_MS].
     * HttpURLConnection/DNS могут игнорировать таймауты на этапе TLS/резолва,
     * поэтому запросы вынесены в daemon-executor и ожидаются через CompletionService.
     */
    private fun requestRegistration(body: String): ApiResult {
        val targets = API_HOSTS.flatMap { host ->
            API_PATHS.map { path -> Triple(host, "https://$host", path) }
        }
        val completion = ExecutorCompletionService<Pair<String, ApiResult>>(apiExecutor)
        targets.forEach { (host, baseUrl, path) ->
            completion.submit(Callable {
                try {
                    val res = when (val r = doJson(baseUrl, path, "POST", body)) {
                        is ApiResult.Ok -> ApiResult.Ok(r.body, host)
                        is ApiResult.Error -> ApiResult.Error("$path: ${r.message}")
                    }
                    host to res
                } catch (e: Exception) {
                    host to ApiResult.Error(describeNetworkError(e))
                }
            })
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ROUND_TIMEOUT_MS)
        var pending = targets.size
        val errors = mutableListOf<String>()
        var fallbackOk: ApiResult.Ok? = null
        while (pending > 0) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            val future = completion.poll(left, TimeUnit.NANOSECONDS) ?: break
            pending--
            val pair = try {
                future.get()
            } catch (e: Exception) {
                errors.add(describeNetworkError(e))
                continue
            }
            when (val res = pair.second) {
                is ApiResult.Ok -> {
                    if (isEnabledRegistration(res.body)) return res
                    // Ответ 200, но без включённого WARP: ждём другой endpoint,
                    // а если его нет — вернём этот для понятной ошибки.
                    if (fallbackOk == null) fallbackOk = res
                }
                is ApiResult.Error -> errors.add("${pair.first}${res.message}")
            }
        }
        fallbackOk?.let { return it }
        return ApiResult.Error(
            if (errors.isEmpty()) "таймаут соединения с API WARP"
            else errors.distinct().joinToString("; ")
        )
    }

    private fun requestMasqueRegistration(body: String): ApiResult {
        val completion = ExecutorCompletionService<Pair<String, ApiResult>>(apiExecutor)
        MASQUE_HOSTS.forEach { host ->
            completion.submit(Callable {
                try {
                    val res = when (
                        val r = doJson(
                            baseUrl = "https://$host",
                            path = MASQUE_PATH,
                            method = "POST",
                            body = body,
                            headers = MASQUE_HEADERS,
                            connectTimeoutMs = MASQUE_CONNECT_TIMEOUT_MS,
                            readTimeoutMs = MASQUE_READ_TIMEOUT_MS,
                        )
                    ) {
                        is ApiResult.Ok -> ApiResult.Ok(r.body, host)
                        is ApiResult.Error -> ApiResult.Error("$MASQUE_PATH: ${r.message}")
                    }
                    host to res
                } catch (e: Exception) {
                    host to ApiResult.Error(describeNetworkError(e))
                }
            })
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MASQUE_TIMEOUT_MS)
        var pending = MASQUE_HOSTS.size
        val errors = mutableListOf<String>()
        var fallbackOk: ApiResult.Ok? = null
        while (pending > 0) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            val future = completion.poll(left, TimeUnit.NANOSECONDS) ?: break
            pending--
            val pair = try {
                future.get()
            } catch (e: Exception) {
                errors.add(describeNetworkError(e))
                continue
            }
            when (val res = pair.second) {
                is ApiResult.Ok -> {
                    val root = runCatching { unwrap(JSONObject(res.body)) }.getOrNull()
                    if (root?.optString("id").orEmpty().isNotBlank()) return res
                    if (fallbackOk == null) fallbackOk = res
                }
                is ApiResult.Error -> errors.add("${pair.first}${res.message}")
            }
        }
        fallbackOk?.let { return it }
        return ApiResult.Error(
            if (errors.isEmpty()) "таймаут соединения с API WARP"
            else errors.distinct().joinToString("; ")
        )
    }

    private fun isEnabledRegistration(body: String): Boolean = runCatching {
        JSONObject(body).optBoolean("warp_enabled", false)
    }.getOrDefault(false)

    private fun doJson(
        baseUrl: String,
        path: String,
        method: String,
        body: String? = null,
        bearer: String? = null,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): ApiResult {
        val conn: HttpURLConnection = URL("$baseUrl$path").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("CF-Client-Version", "a-7.21-0721")
            headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                conn.doOutput = true
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errText = runCatching {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull().orEmpty()
                val shortErr = errText.replace(Regex("\\s+"), " ").take(140)
                return ApiResult.Error(
                    if (shortErr.isBlank()) "HTTP $code" else "HTTP $code ($shortErr)"
                )
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            ApiResult.Ok(text)
        } catch (e: Exception) {
            ApiResult.Error(describeNetworkError(e))
        } finally {
            conn.disconnect()
        }
    }

    private fun describeNetworkError(e: Throwable): String = when (e) {
        is UnknownHostException -> "DNS не нашёл API WARP"
        is SocketTimeoutException -> "таймаут соединения с API WARP"
        is SSLException -> "ошибка TLS до API WARP (${e.javaClass.simpleName})"
        is ConnectException -> "нет соединения с API WARP"
        else -> ConfigTools.formatError(e)
    }
}
