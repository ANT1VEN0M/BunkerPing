package com.ant1ven0m.bunkerping.core

import android.content.Context
import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.TunnelBackend
import com.wgtunnel.backend.model.BackendMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

object Core {
    const val TUNNEL_ID = 1

    lateinit var appContext: Context
        private set
    lateinit var store: SecureStore
        private set
    lateinit var provider: AppProvider
        private set
    lateinit var networkMonitor: AndroidNetworkMonitor
        private set
    lateinit var backend: TunnelBackend
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _configs = MutableStateFlow<List<StoredConfig>>(emptyList())
    val configs: StateFlow<List<StoredConfig>> = _configs.asStateFlow()

    private val _selectedConfigId = MutableStateFlow<String?>(null)
    val selectedConfigId: StateFlow<String?> = _selectedConfigId.asStateFlow()

    private val _profiles = MutableStateFlow(defaultProfiles())
    val profiles: StateFlow<List<GameProfile>> = _profiles.asStateFlow()

    private val _selectedProfileId = MutableStateFlow("freefire")
    val selectedProfileId: StateFlow<String?> = _selectedProfileId.asStateFlow()

    private val _vpnState = MutableStateFlow<Tunnel.State>(Tunnel.State.Down)
    val vpnState: StateFlow<Tunnel.State> = _vpnState.asStateFlow()

    private val _activeName = MutableStateFlow<String?>(null)
    val activeName: StateFlow<String?> = _activeName.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _lastResult = MutableStateFlow<OptimizationResult?>(null)
    val lastResult: StateFlow<OptimizationResult?> = _lastResult.asStateFlow()

    @Volatile
    private var activeModel: TunnelModel? = null

    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        store = SecureStore(appContext)

        val loadedConfigs = store.loadConfigs()
        _configs.value = loadedConfigs
        _selectedConfigId.value = store.loadSelectedConfigId()
            ?.takeIf { id -> loadedConfigs.any { it.id == id } }
            ?: loadedConfigs.firstOrNull()?.id

        _profiles.value = store.loadProfiles(defaultProfiles())
        _selectedProfileId.value = store.loadSelectedProfileId()
            ?.takeIf { id -> _profiles.value.any { it.id == id } }
            ?: _profiles.value.first().id

        provider = AppProvider(appContext) { /* UI обновляется через StateFlow */ }
        networkMonitor = AndroidNetworkMonitor(appContext)
        backend = TunnelBackend(scope, provider, networkMonitor)

        scope.launch {
            backend.status.collect { st ->
                val active = st.activeTunnels[TUNNEL_ID]
                if (active == null) {
                    _vpnState.value = Tunnel.State.Down
                    _activeName.value = null
                } else {
                    _vpnState.value = active.transportState
                    _activeName.value = active.tunnel?.name
                }
            }
        }
    }

    fun selectedConfig(): StoredConfig? =
        _configs.value.firstOrNull { it.id == _selectedConfigId.value }

    fun selectedProfile(): GameProfile =
        _profiles.value.firstOrNull { it.id == _selectedProfileId.value } ?: _profiles.value.first()

    fun selectConfig(id: String) {
        _selectedConfigId.value = id
        store.saveSelectedConfigId(id)
    }

    fun selectProfile(id: String) {
        _selectedProfileId.value = id
        store.saveSelectedProfileId(id)
    }

    fun saveProfiles(profiles: List<GameProfile>) {
        _profiles.value = profiles
        store.saveProfiles(profiles)
        if (profiles.none { it.id == _selectedProfileId.value }) {
            _selectedProfileId.value = profiles.first().id
            store.saveSelectedProfileId(_selectedProfileId.value)
        }
    }

    fun addConfig(name: String, raw: String, source: String): StoredConfig {
        val parsed = ConfigTools.parse(raw)
        val cleanRaw = raw.trim().replace("\r\n", "\n").replace("\r", "\n") + "\n"
        val baseName = name.trim().ifBlank { parsed.name }
        val list = _configs.value
        var unique = baseName
        var i = 2
        while (list.any { it.name == unique }) {
            unique = "$baseName ($i)"
            i++
        }
        val cfg = StoredConfig(
            id = UUID.randomUUID().toString(),
            name = unique,
            raw = cleanRaw,
            source = source,
            createdAt = System.currentTimeMillis(),
            endpoint = parsed.endpoint,
            kind = parsed.kind,
        )
        _configs.value = list + cfg
        store.saveConfigs(_configs.value)
        selectConfig(cfg.id)
        return cfg
    }

    fun deleteConfig(id: String) {
        val list = _configs.value.filterNot { it.id == id }
        _configs.value = list
        store.saveConfigs(list)
        if (_selectedConfigId.value == id) {
            val next = list.firstOrNull()?.id
            _selectedConfigId.value = next
            store.saveSelectedConfigId(next)
            if (_vpnState.value !is Tunnel.State.Down) {
                scope.launch { disconnect() }
            }
        }
    }

    suspend fun registerWarp(): Result<StoredConfig> = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            val res = WarpApi.register()
            res.onSuccess { cfg ->
                val parsed = ConfigTools.parse(cfg.raw)
                val stored = StoredConfig(
                    id = cfg.id,
                    name = cfg.name,
                    raw = cfg.raw,
                    source = cfg.source,
                    createdAt = cfg.createdAt,
                    endpoint = parsed.endpoint,
                    kind = parsed.kind,
                )
                _configs.value = _configs.value + stored
                store.saveConfigs(_configs.value)
                selectConfig(stored.id)
            }
            res.map { created ->
                _configs.value.firstOrNull { it.id == created.id } ?: created
            }
        } finally {
            _busy.value = false
        }
    }

    suspend fun optimize(base: StoredConfig, profile: GameProfile, onProgress: (String) -> Unit): Result<OptimizationResult> =
        withContext(Dispatchers.Default) {
            _busy.value = true
            try {
                val res = Optimizer.optimize(base, profile, onProgress)
                val chosen = res.chosenStored
                if (chosen != null) {
                    // Заменяем прошлый авто-вариант этого же конфига, чтобы не копить дубли.
                    val filtered = _configs.value.filterNot {
                        it.source == "auto" && it.name.startsWith("${base.name} · ")
                    }
                    _configs.value = filtered + chosen
                    store.saveConfigs(_configs.value)
                    selectConfig(chosen.id)
                }
                _lastResult.value = res
                Result.success(res)
            } catch (e: Exception) {
                Result.failure(IllegalStateException(ConfigTools.formatError(e)))
            } finally {
                _busy.value = false
            }
        }

    suspend fun connect(
        config: StoredConfig,
        onProgress: (String) -> Unit = {},
    ): Result<Unit> = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            val parsed = ConfigTools.parse(config.raw)
            val isWarp = parsed.host != null && WarpProbe.isWarpHost(parsed.host)
            if (isWarp) {
                connectWarp(config, parsed, onProgress)
            } else {
                onProgress("Подключение: ${config.name}…")
                val started = startTunnel(config, config.raw)
                if (started.isSuccess) selectConfig(config.id)
                started
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(ConfigTools.formatError(e)))
        } finally {
            _busy.value = false
        }
    }

    private suspend fun startTunnel(config: StoredConfig, raw: String): Result<Unit> {
        val parsed = ConfigTools.parse(raw)
        if (backend.status.value.activeTunnels.isNotEmpty()) {
            backend.stopAllActiveTunnels()
        }
        val model = TunnelModel(TUNNEL_ID, config.name)
        activeModel = model
        val result = backend.start(model, BackendMode.Vpn(parsed.config))
        return if (result.isSuccess) {
            Result.success(Unit)
        } else {
            val err = result.exceptionOrNull()
            Result.failure(IllegalStateException(
                err?.let { ConfigTools.formatError(it) } ?: "Не удалось запустить VPN"
            ))
        }
    }

    private suspend fun awaitHealthy(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = backend.status.value.activeTunnels[TUNNEL_ID]?.transportState
            when (st) {
                is Tunnel.State.Up.Healthy -> return true
                is Tunnel.State.Up.HandshakeFailure -> return false
                null, Tunnel.State.Down -> return false
                else -> Unit
            }
            delay(120)
        }
        return false
    }

    private suspend fun connectWarp(
        config: StoredConfig,
        parsed: ParsedConfigInfo,
        onProgress: (String) -> Unit,
    ): Result<Unit> {
        val allCandidates = WarpProbe.candidateEndpoints(parsed.endpoint)
        onProgress("Проверка WARP-рукопожатием…")
        val probeOutcomes = WarpProbe.probeEndpoints(
            parsed = parsed,
            endpoints = allCandidates,
            timeoutMs = 1000,
            parallelism = 12,
            stopOnFirstSuccess = true,
            maxBatches = 4,
            onProgress = { checked, total ->
                onProgress("Проверка WARP-эндпоинтов: $checked/$total…")
            },
        )
        val working = probeOutcomes.filter { it.ok }.sortedBy { it.rttMs ?: Double.MAX_VALUE }
        val ordered = LinkedHashSet<String>()
        working.forEach { ordered.add(it.endpoint) }
        // Если быстрый handshake-probe ничего не нашёл, всё равно пробуем несколько
        // наиболее вероятных эндпоинтов туннелем (иногда UDP-проба блокируется иначе).
        allCandidates.take(if (working.isEmpty()) 4 else 6).forEach { ordered.add(it) }
        val attempts = ordered.take(6)
        var lastError: String? = null

        for ((index, endpoint) in attempts.withIndex()) {
            onProgress("WARP ${index + 1}/${attempts.size}: $endpoint…")
            val raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(config.raw, endpoint), 15)
            val start = startTunnel(config, raw)
            if (start.isFailure) {
                val msg = start.exceptionOrNull()?.message ?: "ошибка запуска"
                lastError = msg
                if (msg.contains("Permission", ignoreCase = true) ||
                    msg.contains("Unauthorized", ignoreCase = true)
                ) {
                    return Result.failure(IllegalStateException(msg))
                }
                continue
            }
            val healthy = awaitHealthy(if (working.isNotEmpty()) 3500 else 3000)
            if (healthy) {
                val updated = config.copy(
                    raw = raw,
                    endpoint = endpoint,
                    kind = ConfigTools.configKind(raw),
                )
                updateStoredConfig(updated)
                selectConfig(config.id)
                onProgress("")
                return Result.success(Unit)
            }
            lastError = "нет рукопожатия"
            runCatching { backend.stopAllActiveTunnels() }
        }
        runCatching { backend.stopAllActiveTunnels() }
        activeModel = null
        val suffix = lastError?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
        return Result.failure(IllegalStateException(
            "WARP не ответил на рукопожатие$suffix. Проверьте сеть или переключите Wi-Fi/мобильный интернет."
        ))
    }

    private fun updateStoredConfig(updated: StoredConfig) {
        val list = _configs.value
        val exists = list.any { it.id == updated.id }
        _configs.value = if (exists) list.map { if (it.id == updated.id) updated else it } else list + updated
        store.saveConfigs(_configs.value)
    }

    suspend fun disconnect(): Result<Unit> = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            return@withContext backend.stopAllActiveTunnels()
        } catch (e: Exception) {
            return@withContext Result.failure(IllegalStateException(ConfigTools.formatError(e)))
        } finally {
            activeModel = null
            _busy.value = false
        }
    }

    fun isVpnUp(): Boolean {
        val st = _vpnState.value
        return st !is Tunnel.State.Down && st != Tunnel.State.Stopping
    }

    fun stateLabel(): String = when (val st = _vpnState.value) {
        is Tunnel.State.Up.Healthy -> "Подключено"
        is Tunnel.State.Up.HandshakeFailure -> "Ожидание рукопожатия"
        Tunnel.State.Starting -> "Подключение…"
        Tunnel.State.Stopping -> "Отключение…"
        Tunnel.State.Down -> "Отключено"
    }

    fun defaultProfiles(): List<GameProfile> = listOf(
        GameProfile("freefire", "Free Fire", listOf("ff.garena.com:443", "1.1.1.1:443")),
        GameProfile("pubgm", "PUBG Mobile", listOf("www.pubgmobile.com:443", "1.1.1.1:443")),
        GameProfile("mlbb", "Mobile Legends", listOf("www.mobilelegends.com:443", "1.1.1.1:443")),
        GameProfile("standoff", "Standoff 2", listOf("standoff2.com:443", "1.1.1.1:443")),
        GameProfile("universal", "Универсальный", listOf("1.1.1.1:443", "8.8.8.8:443")),
    )
}
