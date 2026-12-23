package com.ant1ven0m.bunkerping.core

import android.util.Base64
import com.wgtunnel.parser.AmneziaPresets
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
 * Регистрация бесплатного Cloudflare WARP и генерация AmneziaWG-конфига
 * (QUIC-имитация I1 + junk-пакеты, чтобы handshake проходил через DPI/ТСПУ).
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
                    appendLine("DNS = 1.1.1.1")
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
                    appendLine("I1 = ${AmneziaPresets.Mimic.QUIC.i1}")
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

    private sealed interface ApiResult {
        data class Ok(val body: String) : ApiResult
        data class Error(val message: String) : ApiResult
    }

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
                        is ApiResult.Ok -> ApiResult.Ok(r.body)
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

    private fun isEnabledRegistration(body: String): Boolean = runCatching {
        JSONObject(body).optBoolean("warp_enabled", false)
    }.getOrDefault(false)

    private fun doJson(
        baseUrl: String,
        path: String,
        method: String,
        body: String? = null,
        bearer: String? = null,
    ): ApiResult {
        val conn: HttpURLConnection = URL("$baseUrl$path").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("CF-Client-Version", "a-7.21-0721")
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
