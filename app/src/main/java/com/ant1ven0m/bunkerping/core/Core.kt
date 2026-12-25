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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

object Core {
    const val TUNNEL_ID = 1
    private const val GAME_ROUTE_ATTEMPTS = 8
    private const val HIGH_PING_RESCUE_MS = RoutePolicy.HIGH_PING_MS
    private const val PING_RESCUE_COOLDOWN_MS = 120_000L
    private const val ROUTE_PROBE_PARALLELISM = 32
    private const val ROUTE_PROBE_BATCHES = 5
    private const val ROUTE_PROBE_TARGET_WORKING = 14
    private val MTU_RETRY_STEPS = listOf(1280, 1200)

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

    private val _splitMode = MutableStateFlow(SplitMode.ALL)
    val splitMode: StateFlow<SplitMode> = _splitMode.asStateFlow()

    private val _splitPackages = MutableStateFlow<Set<String>>(emptySet())
    val splitPackages: StateFlow<Set<String>> = _splitPackages.asStateFlow()

    /** Автоматически добавлять сервисы входа (Google Play, браузер) в INCLUDE-режиме. */
    private val _splitGameDeps = MutableStateFlow(true)
    val splitGameDeps: StateFlow<Boolean> = _splitGameDeps.asStateFlow()

    /** Реальный выходной регион туннеля (Cloudflare trace). */
    private val _egress = MutableStateFlow<EgressInfo?>(null)
    val egress: StateFlow<EgressInfo?> = _egress.asStateFlow()

    /** Живой пинг до цели выбранного игрового профиля через активный VPN. */
    private val _livePing = MutableStateFlow<PingResult?>(null)
    val livePing: StateFlow<PingResult?> = _livePing.asStateFlow()

    /** Доступность ключевых сервисов через текущий туннель и их TCP-пинг. */
    private val _serviceStatuses = MutableStateFlow(DEFAULT_MONITORED_SERVICES)
    val serviceStatuses: StateFlow<List<ServiceStatus>> = _serviceStatuses.asStateFlow()

    @Volatile
    private var serviceProbeRequested = false

    data class CoreNotice(val id: Long, val message: String)

    private val _notice = MutableStateFlow<CoreNotice?>(null)
    val notice: StateFlow<CoreNotice?> = _notice.asStateFlow()

    @Volatile
    private var autoHandlingNetwork = false

    /** Пользователь хочет, чтобы туннель был поднят; нужно для авто-восстановления. */
    @Volatile
    private var desiredConnected = false

    private var reconnectAttempts = 0
    private var lastPingRescueAt = 0L

    @Volatile
    private var activeModel: TunnelModel? = null

    /** Текущий активный туннель — MASQUE, а не wgtunnel. */
    @Volatile
    private var masqueOwned = false

    private data class WarpVariant(
        val label: String,
        val raw: String,
        val parsed: ParsedConfigInfo,
    )

    private data class WarpAttempt(val variant: WarpVariant, val endpoint: String)

    private data class TunnelEvaluation(
        val ping: PingResult?,
        val egress: EgressInfo?,
        val route: RouteEvaluation,
    )

    private var routeBook = RouteBook()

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

        val storedProfiles = store.loadProfiles(defaultProfiles())
        val mergedProfiles = mergeProfiles(storedProfiles, defaultProfiles())
        if (mergedProfiles != storedProfiles) store.saveProfiles(mergedProfiles)
        _profiles.value = mergedProfiles
        _selectedProfileId.value = store.loadSelectedProfileId()
            ?.takeIf { id -> _profiles.value.any { it.id == id } }
            ?: _profiles.value.first().id

        _splitMode.value = store.loadSplitMode()
        _splitPackages.value = store.loadSplitPackages()
        _splitGameDeps.value = store.loadSplitGameDeps()

        provider = AppProvider(appContext) { /* UI обновляется через StateFlow */ }
        networkMonitor = AndroidNetworkMonitor(appContext)
        routeBook = store.loadRouteBook()
        backend = TunnelBackend(scope, provider, networkMonitor)

        scope.launch {
            backend.status.collect { st ->
                // Состояние wgtunnel не должно перетирать активный MASQUE-туннель.
                if (masqueOwned || MasqueRuntime.phase.value != MasquePhase.IDLE) return@collect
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
        scope.launch {
            MasqueRuntime.phase.collect { phase ->
                when (phase) {
                    MasquePhase.CONNECTING -> if (masqueOwned) _vpnState.value = Tunnel.State.Starting
                    MasquePhase.CONNECTED -> if (masqueOwned) _vpnState.value = Tunnel.State.Up.Healthy
                    MasquePhase.FAILED -> if (masqueOwned) {
                        masqueOwned = false
                        _vpnState.value = Tunnel.State.Down
                        _activeName.value = null
                        MasqueController.stopAsync()
                    }
                    MasquePhase.IDLE -> if (masqueOwned) {
                        masqueOwned = false
                        _vpnState.value = Tunnel.State.Down
                        _activeName.value = null
                    }
                }
            }
        }
        // Реакция на смену физической сети (Wi-Fi ↔ мобильная): автоподстройка
        // под игру или автоматическое переподключение, если VPN был активен.
        scope.launch {
            var lastKey: String? = null
            networkMonitor.underlyingKey.collect { key ->
                if (key == null) return@collect
                val previous = lastKey
                lastKey = key
                if (previous == null || previous == key) return@collect
                delay(1800)
                if (networkMonitor.underlyingKey.value != key) return@collect
                if (_busy.value || autoHandlingNetwork) return@collect
                autoHandlingNetwork = true
                try {
                    handleNetworkChanged()
                } finally {
                    autoHandlingNetwork = false
                }
            }
        }
        // Авто-восстановление: если туннель неожиданно упал, переподбираем маршрут
        // и переподключаемся (до 3 попыток), не трогая ручное отключение.
        scope.launch {
            var unhealthySince = 0L
            while (true) {
                delay(1500)
                val st = _vpnState.value
                if (st is Tunnel.State.Up.Healthy) {
                    unhealthySince = 0L
                    reconnectAttempts = 0
                    continue
                }
                val unhealthy = (st is Tunnel.State.Down || st is Tunnel.State.Up.HandshakeFailure)
                if (!desiredConnected || !unhealthy || _busy.value || autoHandlingNetwork) {
                    unhealthySince = 0L
                    continue
                }
                val now = System.currentTimeMillis()
                if (unhealthySince == 0L) {
                    unhealthySince = now
                    continue
                }
                if (now - unhealthySince < 4500) continue
                if (reconnectAttempts >= 3) {
                    if (reconnectAttempts == 3) {
                        reconnectAttempts = 4
                        postNotice("Туннель потерян. Автовосстановление не удалось — проверьте сеть")
                    }
                    continue
                }
                reconnectAttempts++
                unhealthySince = 0L
                autoHandlingNetwork = true
                try {
                    recoverTunnel("Туннель потерян")
                } finally {
                    autoHandlingNetwork = false
                }
            }
        }
        // Живой игровой пинг: обновляется только при здоровом туннеле.
        // При устойчиво высоком пинге через UDP WARP один раз в 3 минуты
        // пробуем переподобрать маршрут (и при необходимости уйти в MASQUE).
        scope.launch {
            var highStreak = 0
            while (true) {
                val healthy = _vpnState.value is Tunnel.State.Up.Healthy && !_busy.value
                if (healthy) {
                    val profile = selectedProfile()
                    val ping = measureGamePing(profile)
                    if (ping != null) _livePing.value = ping
                    val ms = ping?.takeIf { it.ok }?.avgMs
                    val now = System.currentTimeMillis()
                    val canRescue = desiredConnected &&
                        !autoHandlingNetwork && !_busy.value &&
                        now - lastPingRescueAt > PING_RESCUE_COOLDOWN_MS
                    if (ms != null && ms > HIGH_PING_RESCUE_MS) {
                        highStreak++
                        if (highStreak >= 2 && canRescue) {
                            highStreak = 0
                            lastPingRescueAt = now
                            autoHandlingNetwork = true
                            try {
                                postNotice("Высокий пинг (${"%.0f".format(ms)} мс) — переподбираю маршрут под игру…")
                                recoverTunnel("Высокий пинг")
                            } finally {
                                autoHandlingNetwork = false
                            }
                        }
                    } else {
                        highStreak = 0
                    }
                    delay(5_000)
                } else {
                    highStreak = 0
                    if (_livePing.value != null) _livePing.value = null
                    delay(2_000)
                }
            }
        }
        // Мониторинг ключевых сервисов (Telegram, Instagram, YouTube, Gemini):
        // TCP-проверка идёт через активный туннель, чтобы показать реальную
        // доступность и пинг именно с текущим конфигом.
        scope.launch {
            var lastRun = 0L
            while (true) {
                val healthy = _vpnState.value is Tunnel.State.Up.Healthy && !_busy.value
                if (!healthy) {
                    serviceProbeRequested = false
                    if (_serviceStatuses.value.any { it.ok != null }) {
                        _serviceStatuses.value = DEFAULT_MONITORED_SERVICES
                    }
                    delay(1_500)
                    continue
                }
                val now = System.currentTimeMillis()
                if (serviceProbeRequested || now - lastRun >= 8_000L) {
                    serviceProbeRequested = false
                    lastRun = now
                    val results = probeServices()
                    if (_vpnState.value is Tunnel.State.Up.Healthy) {
                        _serviceStatuses.value = results
                    }
                }
                delay(1_000)
            }
        }
    }

    /** Запросить внеочередную проверку сервисов через активный туннель. */
    fun requestServiceRefresh() {
        serviceProbeRequested = true
    }

    private suspend fun probeServices(): List<ServiceStatus> = coroutineScope {
        DEFAULT_MONITORED_SERVICES.map { svc ->
            async {
                val r = withTimeoutOrNull(2_600) {
                    NetworkTester.testTcpHost(svc.host, svc.port, 1)
                }
                if (r != null && r.ok) {
                    svc.copy(ok = true, pingMs = r.avgMs, error = null)
                } else {
                    svc.copy(
                        ok = false,
                        pingMs = null,
                        error = r?.error ?: "таймаут",
                    )
                }
            }
        }.awaitAll()
    }

    private fun postNotice(message: String) {
        _notice.value = CoreNotice(System.currentTimeMillis(), message)
    }

    /**
     * Сохраняем пользовательские правки профилей, добавляя новые игры из обновления.
     * Старые встроенные цели (без игровых доменов/порта 9339) заменяем на новые,
     * но только если пользователь их не менял.
     */
    private fun mergeProfiles(stored: List<GameProfile>, defaults: List<GameProfile>): List<GameProfile> {
        val defaultsById = defaults.associateBy { it.id }
        val upgraded = stored.map { p ->
            val legacy = LEGACY_DEFAULT_TARGETS[p.id]
            val def = defaultsById[p.id]
            if (legacy != null && def != null && p.targets == legacy) def else p
        }
        val ids = upgraded.map { it.id }.toSet()
        val additions = defaults.filterNot { it.id in ids }
        return if (additions.isEmpty()) upgraded else upgraded + additions
    }

    private fun installedPackages(candidates: Collection<String>): Set<String> {
        val pm = appContext.packageManager
        return candidates.filterTo(mutableSetOf()) { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }
    }

    /** Пакеты, которые реально попадут в IncludedApplications. */
    fun effectiveSplitPackages(mode: SplitMode, packages: Set<String>): Set<String> {
        if (mode != SplitMode.INCLUDE || !_splitGameDeps.value) return packages
        val deps = GameRouting.loginDependenciesFor(packages, installedPackages(GameRouting.LOGIN_DEPENDENCIES + packages))
        return packages + deps
    }

    private suspend fun handleNetworkChanged() {
        val profile = selectedProfile()
        val cfg = selectedConfig() ?: return
        if (isVpnUp()) {
            postNotice("Сеть изменилась — переподключаюсь под ${profile.name}…")
            doDisconnect()
            connect(cfg) {}
            postNotice(
                if (isVpnUp()) "Сеть изменилась: переподключено · ${profile.name}"
                else "Сеть изменилась: не удалось переподключиться"
            )
            return
        }
        if (!isWarpConfig(cfg)) return
        postNotice("Сеть изменилась — автоподстройка под ${profile.name}…")
        val res = optimize(cfg, profile) {}
        res.onSuccess { r ->
            val suffix = r.chosen?.rtt?.avgMs?.let { " · ${"%.0f".format(it)} мс" }
                ?: " · MASQUE TCP 443"
            postNotice("Сеть изменилась: конфиг подстроен под ${profile.name}$suffix")
        }.onFailure {
            postNotice("Сеть изменилась: автоподстройка не удалась")
        }
    }

    /**
     * TCP-замер цели игры через текущий туннель (приложение не protected).
     * Три замера усредняются, чтобы случайный всплеск не заставлял выбирать
     * худший маршрут; учитываются джиттер и потери, проверяем до трёх целей профиля.
     */
    private suspend fun measureGamePing(profile: GameProfile = selectedProfile()): PingResult? {
        val targets = profile.targets
        var last: PingResult? = null
        val deadline = System.currentTimeMillis() + 5_500
        for (target in targets.take(3)) {
            val remain = deadline - System.currentTimeMillis()
            if (remain < 600) break
            val (host, port) = NetworkTester.parseTarget(target)
            val r = withTimeoutOrNull(remain) { NetworkTester.testTcpHost(host, port, 3) }
            if (r != null) {
                last = r
                if (r.ok) return r
            }
        }
        return last
    }

    private fun routeNetworkKey(): String =
        networkMonitor.underlyingKey.value
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
            ?: "default"

    private fun rememberRoute(profile: GameProfile, endpoint: String, eval: RouteEvaluation) {
        routeBook.remember(routeNetworkKey(), profile.id, endpoint, eval.scoreMs)
        runCatching { store.saveRouteBook(routeBook) }
    }

    private fun forgetRoute(profile: GameProfile, endpoint: String) {
        routeBook.forget(routeNetworkKey(), profile.id, endpoint)
        runCatching { store.saveRouteBook(routeBook) }
    }

    /** Параллельно проверяет реальный выход Cloudflare и пинг до цели игры через туннель. */
    private suspend fun evaluateTunnel(profile: GameProfile): TunnelEvaluation = coroutineScope {
        val egressAsync = async { runCatching { Egress.check(4_500) }.getOrNull() }
        val pingAsync = async { runCatching { measureGamePing(profile) }.getOrNull() }
        val egress = egressAsync.await()
        val ping = pingAsync.await()
        TunnelEvaluation(
            ping = ping,
            egress = egress,
            route = RoutePolicy.evaluate(ping, egress, profile.id),
        )
    }

    /** Переподстраивает конфиг под новую игру и переподключает активный VPN. */
    suspend fun retuneAndReconnect(
        profile: GameProfile,
        onProgress: (String) -> Unit = {},
    ): Result<Unit> {
        if (_busy.value || autoHandlingNetwork) {
            return Result.failure(IllegalStateException("Подождите, идёт другая операция"))
        }
        val cfg = selectedConfig() ?: return Result.failure(IllegalStateException("Нет выбранного конфига"))
        autoHandlingNetwork = true
        try {
            postNotice("Переподстройка под ${profile.name}…")
            doDisconnect()
            val res = connect(cfg, onProgress)
            if (res.isSuccess) postNotice("Переподключено под ${profile.name}")
            else postNotice("Не удалось переподключиться: ${res.exceptionOrNull()?.message ?: "проверьте сеть"}")
            return res
        } finally {
            autoHandlingNetwork = false
        }
    }

    /** Переподключает активный VPN, чтобы применить новые настройки раздельного туннеля. */
    suspend fun reapplySplitAndReconnect(onProgress: (String) -> Unit = {}): Result<Unit> {
        if (_busy.value || autoHandlingNetwork) {
            return Result.failure(IllegalStateException("Подождите, идёт другая операция"))
        }
        val wasMasque = _activeName.value?.startsWith("WARP MASQUE") == true
        autoHandlingNetwork = true
        try {
            postNotice("Переподключение для применения маршрутизации…")
            doDisconnect()
            val res = if (wasMasque) {
                connectMasqueOnly(onProgress)
            } else {
                val cfg = selectedConfig()
                    ?: return Result.failure(IllegalStateException("Нет выбранного конфига"))
                connect(cfg, onProgress)
            }
            if (res.isSuccess) postNotice("Маршрутизация применена")
            else postNotice("Не удалось переподключиться: ${res.exceptionOrNull()?.message ?: "проверьте сеть"}")
            return res
        } finally {
            autoHandlingNetwork = false
        }
    }

    /** Поднимает упавший туннель: переподбор под игру + подключение. */
    private suspend fun recoverTunnel(reason: String = "Туннель потерян") {
        val profile = selectedProfile()
        val cfg = selectedConfig()
        if (cfg == null) {
            desiredConnected = false
            return
        }
        postNotice("$reason — восстанавливаю (${profile.name}, попытка $reconnectAttempts/3)…")
        doDisconnect()
        if (isWarpConfig(cfg)) {
            // connectWarp сам проверяет кэш маршрута, сканирует новые эндпоинты,
            // оценивает реальный выход и пинг до игры — optimize здесь только удвоил бы скан.
            connect(cfg) {}
        } else {
            connect(cfg) {}
        }
        if (isVpnUp()) {
            reconnectAttempts = 0
            postNotice("Туннель восстановлен · ${profile.name}")
        } else if (reconnectAttempts < 3) {
            postNotice("Восстановление не удалось, пробую ещё раз…")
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

    fun saveSplitTunnel(mode: SplitMode, packages: Set<String>, gameDeps: Boolean = _splitGameDeps.value) {
        _splitMode.value = mode
        _splitPackages.value = packages
        _splitGameDeps.value = gameDeps
        store.saveSplitMode(mode)
        store.saveSplitPackages(packages)
        store.saveSplitGameDeps(gameDeps)
    }

    /** Установленные на устройстве пакеты из списка кандидатов. */
    fun installedFrom(candidates: Collection<String>): Set<String> = installedPackages(candidates)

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

    suspend fun registerWarp(onProgress: (String) -> Unit = {}): Result<StoredConfig> = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            val res = WarpApi.register(onProgress = onProgress)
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
                val res = Optimizer.optimize(
                    base = base,
                    profile = profile,
                    account = store.loadMasqueAccount(),
                    onProgress = onProgress,
                )
                res.masquePlan?.let { store.saveMasquePlan(it) }
                val chosen = res.chosenStored
                if (chosen != null) {
                    // Заменяем прошлый авто-вариант этого же базового конфига, чтобы не копить дубли.
                    val root = base.name.substringBefore(" · ")
                    val filtered = _configs.value.filterNot {
                        it.source == "auto" && it.name.startsWith("$root · ")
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
            val result = if (isWarp) {
                connectWarp(config, parsed, onProgress)
            } else {
                onProgress("Подключение: ${config.name}…")
                val started = startTunnel(config, config.raw)
                if (started.isSuccess) selectConfig(config.id)
                started
            }
            if (result.isSuccess) {
                desiredConnected = true
                reconnectAttempts = 0
                scope.launch { refreshEgress() }
            }
            result
        } catch (e: Exception) {
            Result.failure(IllegalStateException(ConfigTools.formatError(e)))
        } finally {
            _busy.value = false
        }
    }

    private suspend fun refreshEgress() {
        val info = Egress.check() ?: return
        _egress.value = info
        val profile = selectedProfile()
        val supercell = GameRouting.isSupercellProfile(profile.id)
        when {
            info.isSupercellBlocked && supercell -> {
                postNotice(L10n.t("egress_ru_warning", info.loc.uppercase()))
            }
            info.isRussianNode && (supercell || profile.id == "roblox") -> {
                val where = info.colo.uppercase().ifBlank { info.loc.uppercase().ifBlank { "RU" } }
                postNotice(L10n.t("egress_ru_node_warning", where))
            }
        }
    }

    private suspend fun startTunnel(config: StoredConfig, raw: String): Result<Unit> {
        val splitRaw = ConfigTools.applySplitTunnel(
            raw = raw,
            mode = _splitMode.value,
            packages = effectiveSplitPackages(_splitMode.value, _splitPackages.value),
            selfPackage = appContext.packageName,
        )
        val parsed = ConfigTools.parse(splitRaw)
        // Освобождаем TUN, если до этого работал MASQUE: одновременно может быть только один VPN.
        if (MasqueRuntime.phase.value != MasquePhase.IDLE || masqueOwned) {
            masqueOwned = false
            MasqueController.stopAndWait()
            if (_activeName.value?.startsWith("WARP MASQUE") == true) _activeName.value = null
            _vpnState.value = Tunnel.State.Down
        }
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
        val profile = selectedProfile()
        val allCandidates = WarpProbe.candidateEndpoints(parsed.endpoint)
        val rawIsAmnezia = ConfigTools.isAmneziaRaw(config.raw)
        val plainVariant = if (rawIsAmnezia) null else WarpVariant("WG", config.raw, parsed)
        // Каждое подключение получает свежую QUIC-маску с российским SNI:
        // одинаковый I1 у всех установок — лишний признак для DPI.
        val rawAwg = ConfigTools.withAmneziaMask(config.raw, WarpMasks.randomRuQuicI1())
        val awgVariant = WarpVariant("AmneziaWG", rawAwg, ConfigTools.parse(rawAwg))
        val preferredVariant = plainVariant ?: awgVariant
        val networkKey = routeNetworkKey()

        fun buildRaw(attempt: WarpAttempt, endpoint: String, mtu: Int? = null): String {
            var raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(attempt.variant.raw, endpoint), 10)
            if (mtu != null) raw = ConfigTools.withMtu(raw, mtu)
            return raw
        }

        suspend fun accept(endpoint: String, raw: String, eval: TunnelEvaluation): Result<Unit> {
            val baseName = config.name.substringBefore(" · ").ifBlank { "WARP auto" }
            val updated = config.copy(
                name = if (config.source == "auto") "$baseName · $endpoint" else config.name,
                raw = raw,
                endpoint = endpoint,
                kind = ConfigTools.configKind(raw),
            )
            updateStoredConfig(updated)
            selectConfig(config.id)
            _egress.value = eval.egress ?: _egress.value
            if (eval.ping?.ok == true) _livePing.value = eval.ping
            rememberRoute(profile, endpoint, eval.route)
            postNotice("Маршрут $endpoint: ${eval.route.summary}")
            onProgress("")
            return Result.success(Unit)
        }

        var bestAttempt: WarpAttempt? = null
        var bestRaw: String? = null
        var bestEval: TunnelEvaluation? = null
        var lastError: String? = null

        // 1. Сначала проверяем запомненный для этой сети и игры маршрут:
        // если он всё ещё даёт низкий пинг и хороший выход — не тратим время на скан.
        val cached = routeBook.top(networkKey, profile.id, limit = 1).firstOrNull()
        val cachedAttempt = cached?.let { WarpAttempt(preferredVariant, it) }
        val cachedRaw = cachedAttempt?.let { buildRaw(it, cached ?: "") }
        if (cached != null && cachedAttempt != null && cachedRaw != null) {
            onProgress("Проверка сохранённого маршрута $cached…")
            val start = startTunnel(config, cachedRaw)
            if (start.isSuccess && awaitHealthy(2300)) {
                val eval = evaluateTunnel(profile)
                if (eval.route.acceptable) {
                    return accept(cached, cachedRaw, eval)
                }
                bestAttempt = cachedAttempt
                bestRaw = cachedRaw
                bestEval = eval
                onProgress("Сохранённый маршрут: ${eval.route.summary} — ищу лучше…")
                runCatching { backend.stopAllActiveTunnels() }
            } else {
                forgetRoute(profile, cached)
                runCatching { backend.stopAllActiveTunnels() }
            }
        }

        // 2. Сканируем больше разнообразных эндпоинтов (разные /24, порты, IPv6),
        // пока не наберём достаточно рабочих адресов или не кончатся батчи.
        suspend fun probeVariant(variant: WarpVariant, maxBatches: Int): List<WarpProbe.Outcome> {
            onProgress("Проверка ${variant.label} (handshake)…")
            val subset = allCandidates.take(maxBatches * ROUTE_PROBE_PARALLELISM)
            return WarpProbe.probeEndpoints(
                parsed = variant.parsed,
                endpoints = subset,
                timeoutMs = 800,
                parallelism = ROUTE_PROBE_PARALLELISM,
                stopOnFirstSuccess = false,
                maxBatches = maxBatches,
                targetWorking = ROUTE_PROBE_TARGET_WORKING,
                onProgress = { checked, total ->
                    onProgress("Проверка ${variant.label}: $checked/$total…")
                },
            )
        }

        val batches = if (bestAttempt != null) 3 else ROUTE_PROBE_BATCHES
        var plainWorking: List<WarpProbe.Outcome> = emptyList()
        if (plainVariant != null) {
            plainWorking = probeVariant(plainVariant, batches)
        }
        var awgWorking: List<WarpProbe.Outcome> = emptyList()
        if (plainVariant == null || plainWorking.none { it.ok }) {
            awgWorking = probeVariant(awgVariant, batches)
        }

        val attempts = mutableListOf<WarpAttempt>()
        fun addAttempt(variant: WarpVariant, endpoint: String) {
            val host = ConfigTools.splitEndpoint(endpoint)?.first ?: return
            if (!WarpProbe.isWarpHost(host)) return
            if (attempts.none { it.variant.label == variant.label && it.endpoint == endpoint }) {
                attempts.add(WarpAttempt(variant, endpoint))
            }
        }
        fun addWorking(variant: WarpVariant, outcomes: List<WarpProbe.Outcome>, limit: Int = 6) {
            WarpProbe.diverseWorkingEndpoints(outcomes, limit = limit)
                .forEach { addAttempt(variant, it) }
        }

        val hasWorkingProbe = plainWorking.any { it.ok } || awgWorking.any { it.ok }
        if (plainVariant != null) addWorking(plainVariant, plainWorking, 8)
        addWorking(awgVariant, awgWorking, 8)
        if (!hasWorkingProbe) {
            // Быстрый probe не получил ответа: всё равно пробуем несколько разных пар,
            // включая ещё не проверенные адреса за пределами выборки.
            val fallback = (WarpProbe.PRIORITY_ENDPOINTS.take(3) +
                allCandidates.drop(4 * ROUTE_PROBE_PARALLELISM).take(4)).distinct()
            fallback.forEach { addAttempt(awgVariant, it) }
            if (plainVariant != null) addAttempt(plainVariant, WarpProbe.PRIORITY_ENDPOINTS.first())
        } else {
            // Страховка: на лучших эндпоинтах пробуем и второй режим (WG/AmneziaWG).
            val bestEndpoints = attempts.take(4).map { it.endpoint }.distinct()
            if (plainVariant != null && awgWorking.isEmpty()) {
                bestEndpoints.take(2).forEach { addAttempt(awgVariant, it) }
            }
            if (plainVariant == null) {
                bestEndpoints.take(2).forEach { addAttempt(awgVariant, it) }
            }
        }
        // Уже проверенный сохранённый маршрут (хороший или плохой) повторно не гоняем.
        if (cached != null) attempts.removeAll { it.endpoint == cached }
        val maxUdpAttempts = when {
            bestAttempt != null -> 4
            hasWorkingProbe -> GAME_ROUTE_ATTEMPTS
            else -> 2
        }
        val finalAttempts = attempts.take(maxUdpAttempts)

        // 3. Поднимаем каждый кандидат, измеряем реальный выход Cloudflare и пинг до игры,
        // оставляем маршрут с лучшим итоговым баллом (пинг + джиттер/потери + штраф за RU/DME).
        for ((index, attempt) in finalAttempts.withIndex()) {
            val endpoint = attempt.endpoint
            onProgress("WARP ${index + 1}/${finalAttempts.size}: ${attempt.variant.label} $endpoint…")
            val raw = buildRaw(attempt, endpoint)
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
            if (!awaitHealthy(if (hasWorkingProbe) 2300 else 2600)) {
                lastError = if (attempt.variant.label == "AmneziaWG") {
                    "AmneziaWG $endpoint — нет рукопожатия"
                } else {
                    "$endpoint — нет рукопожатия"
                }
                forgetRoute(profile, endpoint)
                runCatching { backend.stopAllActiveTunnels() }
                continue
            }
            val eval = evaluateTunnel(profile)
            if (bestEval == null || eval.route.scoreMs < bestEval!!.route.scoreMs) {
                bestAttempt = attempt
                bestRaw = raw
                bestEval = eval
            }
            if (eval.route.acceptable) {
                return accept(endpoint, raw, eval)
            }
            val bestLabel = bestEval?.route?.summary?.let { " (лучший: $it)" } ?: ""
            onProgress("Маршрут $endpoint: ${eval.route.summary}$bestLabel, пробую следующий…")
            runCatching { backend.stopAllActiveTunnels() }
        }

        // 4. Если пинг высокий из-за потерь/джиттера, пробуем уменьшить MTU на лучшем маршруте.
        if (bestAttempt != null && bestRaw != null && bestEval != null &&
            bestEval!!.route.scoreMs > RoutePolicy.ACCEPT_SCORE_MS
        ) {
            val ping = bestEval!!.ping
            val needsMtuRetry = (ping?.lossPct ?: 0) > 0 || (ping?.jitterMs ?: 0.0) > 20.0
            if (needsMtuRetry) {
                for (mtu in MTU_RETRY_STEPS) {
                    onProgress("Проверка MTU $mtu на маршруте ${bestAttempt!!.endpoint}…")
                    val rawMtu = buildRaw(bestAttempt!!, bestAttempt!!.endpoint, mtu)
                    if (startTunnel(config, rawMtu).isSuccess && awaitHealthy(2300)) {
                        val eval = evaluateTunnel(profile)
                        if (eval.route.scoreMs < bestEval!!.route.scoreMs) {
                            bestRaw = rawMtu
                            bestEval = eval
                        }
                        if (eval.route.acceptable) break
                    }
                    runCatching { backend.stopAllActiveTunnels() }
                }
            }
        }

        // 5. Сравниваем UDP WARP с MASQUE (TCP 443 / HTTP/3): MASQUE выглядит как HTTPS
        // для DPI и может выходить через другой узел Cloudflare с меньшим пингом.
        val udpBest = bestEval
        var masqueStoppedForUdp = false
        if (udpBest == null || udpBest.route.scoreMs > RoutePolicy.ACCEPT_SCORE_MS ||
            RoutePolicy.routePenaltyMs(profile.id, udpBest.egress) > 0.0
        ) {
            if (udpBest != null) {
                onProgress("Сравниваю UDP WARP (${udpBest.route.summary}) и MASQUE (TCP 443)…")
            } else {
                onProgress("UDP WARP недоступен, пробую MASQUE (TCP 443)…")
            }
            runCatching { backend.stopAllActiveTunnels() }
            delay(250)
            val masque = connectMasque(onProgress)
            if (masque.isSuccess) {
                val mEval = evaluateTunnel(profile)
                if (udpBest == null || mEval.route.scoreMs < udpBest.route.scoreMs) {
                    selectConfig(config.id)
                    _egress.value = mEval.egress ?: _egress.value
                    if (mEval.ping?.ok == true) _livePing.value = mEval.ping
                    postNotice("MASQUE: ${mEval.route.summary}")
                    onProgress("")
                    return Result.success(Unit)
                }
                onProgress("UDP WARP быстрее (${udpBest.route.summary}) — возвращаюсь на него…")
                MasqueController.stopAndWait()
                masqueOwned = false
                masqueStoppedForUdp = true
                _vpnState.value = Tunnel.State.Down
                _activeName.value = null
            } else {
                lastError = masque.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: lastError
            }
        }

        // 6. Возвращаемся на лучший UDP-маршрут, если он был найден.
        if (bestAttempt != null && bestRaw != null && bestEval != null) {
            runCatching { backend.stopAllActiveTunnels() }
            if (startTunnel(config, bestRaw!!).isSuccess && awaitHealthy(2500)) {
                return accept(bestAttempt!!.endpoint, bestRaw!!, bestEval!!)
            }
        }
        // Если MASQUE подключался, но мы его остановили ради более быстрого UDP,
        // а UDP вернуть не удалось — поднимаем MASQUE обратно.
        if (masqueStoppedForUdp || MasqueRuntime.phase.value != MasquePhase.IDLE) {
            val again = connectMasque(onProgress)
            if (again.isSuccess) {
                val mEval = evaluateTunnel(profile)
                selectConfig(config.id)
                _egress.value = mEval.egress ?: _egress.value
                if (mEval.ping?.ok == true) _livePing.value = mEval.ping
                postNotice("MASQUE: ${mEval.route.summary}")
                onProgress("")
                return Result.success(Unit)
            }
        }
        runCatching { backend.stopAllActiveTunnels() }
        activeModel = null
        val detail = lastError?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
        return Result.failure(IllegalStateException(
            "WARP не ответил на UDP-рукопожатие$detail. MASQUE не подключился. " +
                "Нажмите «Диагностика WARP» и проверьте сеть или переключите Wi-Fi/мобильный интернет."
        ))
    }

    /** Регистрирует (один раз) MASQUE-устройство и поднимает туннель через TCP/QUIC. */
    private suspend fun connectMasque(onProgress: (String) -> Unit): Result<Unit> {
        var account = store.loadMasqueAccount()
        if (account == null) {
            onProgress("Регистрация MASQUE-устройства…")
            val registered = WarpApi.registerMasque { msg -> onProgress(msg) }
            account = registered.getOrElse { e ->
                return Result.failure(
                    IllegalStateException("MASQUE: ${e.message ?: "ошибка регистрации"}")
                )
            }
            store.saveMasqueAccount(account)
        }
        val plan = runCatching { store.loadMasquePlan() }.getOrNull()
        // Состояние «Подключение…» должно отображаться и для MASQUE-туннеля.
        masqueOwned = true
        _activeName.value = "WARP MASQUE (подключение…)"
        _vpnState.value = Tunnel.State.Starting
        val result = MasqueController.connect(account, plan, onProgress)
        return result.fold(
            onSuccess = { route ->
                masqueOwned = true
                _activeName.value = "WARP MASQUE (${route.title})"
                _vpnState.value = Tunnel.State.Up.Healthy
                onProgress("")
                Result.success(Unit)
            },
            onFailure = { e ->
                masqueOwned = false
                _vpnState.value = Tunnel.State.Down
                _activeName.value = null
                Result.failure(IllegalStateException(e.message ?: "MASQUE не подключился"))
            },
        )
    }

    /** Подключает WARP напрямую через MASQUE (TCP 443), минуя UDP-туннель. */
    suspend fun connectMasqueOnly(onProgress: (String) -> Unit = {}): Result<Unit> =
        withContext(Dispatchers.IO) {
            _busy.value = true
            try {
                if (backend.status.value.activeTunnels.isNotEmpty()) {
                    backend.stopAllActiveTunnels()
                }
                runCatching { MasqueController.stopAndWait() }
                val res = connectMasque(onProgress)
                if (res.isSuccess) {
                    desiredConnected = true
                    reconnectAttempts = 0
                    scope.launch { refreshEgress() }
                }
                res
            } catch (e: Exception) {
                Result.failure(IllegalStateException(ConfigTools.formatError(e)))
            } finally {
                _busy.value = false
            }
        }

    private fun updateStoredConfig(updated: StoredConfig) {
        val list = _configs.value
        val exists = list.any { it.id == updated.id }
        _configs.value = if (exists) list.map { if (it.id == updated.id) updated else it } else list + updated
        store.saveConfigs(_configs.value)
    }

    suspend fun disconnect(): Result<Unit> {
        desiredConnected = false
        reconnectAttempts = 0
        return doDisconnect()
    }

    private suspend fun doDisconnect(): Result<Unit> = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            if (MasqueRuntime.phase.value != MasquePhase.IDLE || masqueOwned) {
                masqueOwned = false
                MasqueController.stopAndWait()
            }
            val result = backend.stopAllActiveTunnels()
            _vpnState.value = Tunnel.State.Down
            _activeName.value = null
            _livePing.value = null
            _egress.value = null
            result
        } catch (e: Exception) {
            Result.failure(IllegalStateException(ConfigTools.formatError(e)))
        } finally {
            activeModel = null
            _busy.value = false
        }
    }

    fun isWarpConfig(config: StoredConfig): Boolean {
        val parsed = runCatching { ConfigTools.parse(config.raw) }.getOrNull() ?: return false
        return parsed.host != null && WarpProbe.isWarpHost(parsed.host)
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
        GameProfile("freefire", "Free Fire", listOf("ff.garena.com:443", "ff.garena.com:9339", "1.1.1.1:443", "8.8.8.8:443")),
        GameProfile("pubgm", "PUBG Mobile", listOf("www.pubgmobile.com:443", "1.1.1.1:443")),
        GameProfile("bgmi", "BGMI", listOf("www.battlegroundsmobileindia.com:443", "1.1.1.1:443")),
        GameProfile("mlbb", "Mobile Legends", listOf("www.mobilelegends.com:443", "1.1.1.1:443")),
        GameProfile("standoff", "Standoff 2", listOf("standoff2.com:443", "1.1.1.1:443")),
        GameProfile("codm", "Call of Duty: Mobile", listOf("www.callofduty.com:443", "1.1.1.1:443")),
        GameProfile("roblox", "Roblox", listOf("www.roblox.com:443", "gamejoin.roblox.com:443", "auth.roblox.com:443", "1.1.1.1:443")),
        GameProfile("brawlstars", "Brawl Stars", listOf("game.brawlstarsgame.com:9339", "id.supercell.com:443", "www.brawlstars.com:443", "1.1.1.1:443")),
        GameProfile("clashofclans", "Clash of Clans", listOf("game.clashofclans.com:9339", "gamea.clashofclans.com:9339", "id.supercell.com:443", "www.clashofclans.com:443", "1.1.1.1:443")),
        GameProfile("clashroyale", "Clash Royale", listOf("game.clashroyaleapp.com:9339", "id.supercell.com:443", "clashroyale.com:443", "1.1.1.1:443")),
        GameProfile("squadbusters", "Squad Busters", listOf("game.squadbustersgame.com:9339", "id.supercell.com:443", "squadbustersgame.com:443", "1.1.1.1:443")),
        GameProfile("hayday", "Hay Day", listOf("game.haydaygame.com:9339", "id.supercell.com:443", "haydaygame.com:443", "1.1.1.1:443")),
        GameProfile("boombeach", "Boom Beach", listOf("game.boombeachgame.com:9339", "id.supercell.com:443", "boombeachgame.com:443", "1.1.1.1:443")),
        GameProfile("supercellid", "Supercell ID", listOf("id.supercell.com:443", "1.1.1.1:443")),
        GameProfile("genshin", "Genshin Impact", listOf("genshin.hoyoverse.com:443", "1.1.1.1:443")),
        GameProfile("fortnite", "Fortnite", listOf("www.epicgames.com:443", "1.1.1.1:443")),
        GameProfile("wildrift", "Wild Rift", listOf("wildrift.leagueoflegends.com:443", "1.1.1.1:443")),
        GameProfile("arenaofvalor", "Arena of Valor", listOf("www.arenaofvalor.com:443", "1.1.1.1:443")),
        GameProfile("amongus", "Among Us", listOf("innersloth.com:443", "1.1.1.1:443")),
        GameProfile("universal", "Универсальный", listOf("1.1.1.1:443", "8.8.8.8:443")),
    )

    private val LEGACY_DEFAULT_TARGETS: Map<String, List<String>> = mapOf(
        "freefire" to listOf("ff.garena.com:443", "1.1.1.1:443", "8.8.8.8:443"),
        "pubgm" to listOf("www.pubgmobile.com:443", "1.1.1.1:443"),
        "bgmi" to listOf("www.battlegroundsmobileindia.com:443", "1.1.1.1:443"),
        "mlbb" to listOf("www.mobilelegends.com:443", "1.1.1.1:443"),
        "standoff" to listOf("standoff2.com:443", "1.1.1.1:443"),
        "codm" to listOf("www.callofduty.com:443", "1.1.1.1:443"),
        "roblox" to listOf("www.roblox.com:443", "1.1.1.1:443"),
        "brawlstars" to listOf("www.brawlstars.com:443", "1.1.1.1:443"),
        "clashofclans" to listOf("www.clashofclans.com:443", "1.1.1.1:443"),
        "clashroyale" to listOf("clashroyale.com:443", "1.1.1.1:443"),
        "genshin" to listOf("genshin.hoyoverse.com:443", "1.1.1.1:443"),
        "fortnite" to listOf("www.epicgames.com:443", "1.1.1.1:443"),
        "wildrift" to listOf("wildrift.leagueoflegends.com:443", "1.1.1.1:443"),
        "arenaofvalor" to listOf("www.arenaofvalor.com:443", "1.1.1.1:443"),
        "amongus" to listOf("innersloth.com:443", "1.1.1.1:443"),
        "universal" to listOf("1.1.1.1:443", "8.8.8.8:443"),
    )
}
