package com.ant1ven0m.bunkerping

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.ant1ven0m.bunkerping.core.ConfigTools
import com.ant1ven0m.bunkerping.core.Core
import com.ant1ven0m.bunkerping.core.GameProfile
import com.ant1ven0m.bunkerping.core.NetworkTester
import com.ant1ven0m.bunkerping.core.OptimizationResult
import com.ant1ven0m.bunkerping.core.StoredConfig
import com.ant1ven0m.bunkerping.core.WarpDiagnostics
import com.wgtunnel.backend.Tunnel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootView: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var configsBox: LinearLayout
    private lateinit var profilesSpinner: Spinner
    private lateinit var targetsText: TextView
    private lateinit var connectButton: Button
    private lateinit var connectHint: TextView
    private lateinit var busyText: TextView
    private lateinit var resultBox: LinearLayout

    private var profilesAdapter: ArrayAdapter<String>? = null
    private var updatingSpinner = false
    private var spinnerListenerSet = false
    private var pendingConnect: StoredConfig? = null
    private var pendingMasque = false
    private var lastResultShown: OptimizationResult? = null
    private var lastSnapshot: StateSnapshot? = null
    private var progressMessage: String = ""

    private val openDocRequest = 1001
    private val vpnRequest = 1002
    private val notifRequest = 1003

    companion object {
        private val COL_BG = Color.parseColor("#050506")
        private val COL_BAR = Color.parseColor("#0B0B0D")
        private val COL_CARD = Color.parseColor("#121216")
        private val COL_CARD_SEL = Color.parseColor("#260B0D")
        private val COL_BORDER = Color.parseColor("#26262C")
        private val COL_ACCENT = Color.parseColor("#E11D2E")
        private val COL_ACCENT_SOFT = Color.parseColor("#3A1015")
        private val COL_TEXT = Color.parseColor("#F4F4F5")
        private val COL_MUTED = Color.parseColor("#9A9AA3")
        private val COL_WARN = Color.parseColor("#FFB020")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        applySystemInsets()
        observeState()
        handleIntent(intent)
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), notifRequest)
            } catch (_: Exception) {
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun applySystemInsets() {
        window.statusBarColor = COL_BG
        window.navigationBarColor = COL_BG
        if (Build.VERSION.SDK_INT >= 35) {
            window.setDecorFitsSystemWindows(false)
            if (Build.VERSION.SDK_INT >= 29) {
                window.isNavigationBarContrastEnforced = false
            }
            rootView.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            rootView.requestApplyInsets()
        } else {
            rootView.setPadding(0, 0, 0, 0)
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, strokeColor: Int? = null, radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
    }

    private fun TextView.style(sizeSp: Float, color: Int = COL_TEXT, bold: Boolean = false) {
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun primaryButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = rounded(COL_ACCENT, null, 14)
        minHeight = dp(50)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun secondaryButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(COL_TEXT)
        background = rounded(Color.parseColor("#1A1A20"), COL_BORDER, 12)
        minHeight = dp(46)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun rowButton(label: String, primary: Boolean = false): Button =
        (if (primary) primaryButton(label) else secondaryButton(label)).apply {
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(4)
                marginStart = dp(4)
            }
        }

    private fun buttonRow(vararg buttons: Button): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) }
        buttons.forEach { addView(it) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text.uppercase()
        style(12f, COL_MUTED, true)
        letterSpacing = 0.12f
        setPadding(dp(2), dp(18), 0, dp(8))
    }

    private fun buildUi() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(COL_BG)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        scroll.addView(content)

        // Шапка
        content.addView(TextView(this).apply {
            text = "BunkerPing"
            style(26f, COL_ACCENT, true)
        })
        content.addView(TextView(this).apply {
            text = "WARP · AmneziaWG · MASQUE · низкий пинг"
            style(12f, COL_MUTED)
            setPadding(0, dp(2), 0, dp(12))
        })

        // Статус
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        statusText = TextView(this).apply { text = "Отключено"; style(18f, COL_TEXT, true) }
        statusDetail = TextView(this).apply {
            text = "Сеть: проверка…"; style(12f, COL_MUTED); setPadding(0, dp(4), 0, 0)
        }
        statusCard.addView(statusText)
        statusCard.addView(statusDetail)
        content.addView(statusCard)

        // Профиль игры
        content.addView(sectionTitle("Профиль игры"))
        val profileCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        profilesSpinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        profileCard.addView(profilesSpinner)
        targetsText = TextView(this).apply {
            style(11f, COL_MUTED)
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        profileCard.addView(targetsText)
        profileCard.addView(buttonRow(
            rowButton("Изменить цели").apply { setOnClickListener { editProfileTargets() } },
            rowButton("Замерить пинг").apply { setOnClickListener { measurePing() } }
        ))
        profileCard.addView(buttonRow(
            rowButton("Автоподбор под профиль", true).apply {
                setOnClickListener { runOptimize() }
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        content.addView(profileCard)

        // Конфиги
        content.addView(sectionTitle("Конфиги"))
        configsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(configsBox)

        content.addView(buttonRow(
            rowButton("Импорт файла").apply { setOnClickListener { pickFile() } },
            rowButton("Из буфера").apply { setOnClickListener { importFromClipboard() } }
        ))
        content.addView(buttonRow(
            rowButton("WARP бесплатно", true).apply { setOnClickListener { registerWarp() } },
            rowButton("Удалить").apply { setOnClickListener { deleteSelected() } }
        ))
        content.addView(buttonRow(
            rowButton("Диагностика WARP").apply { setOnClickListener { runDiagnostics() } },
            rowButton("MASQUE TCP 443").apply { setOnClickListener { connectMasqueOnly() } }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        })

        // Результат автоподбора
        content.addView(sectionTitle("Результат автоподбора"))
        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(resultBox)

        content.addView(TextView(this).apply {
            text = "Конфиги и профили хранятся только на устройстве и зашифрованы (AES-256-GCM, Android Keystore). Телеметрии нет. При регистрации WARP в Cloudflare уходит только публичный ключ, созданный на телефоне."
            style(11f, COL_MUTED)
            setPadding(dp(2), dp(18), dp(2), 0)
        })

        // Нижняя панель с кнопкой подключения — всегда на экране
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BAR)
            setPadding(dp(16), dp(8), dp(16), dp(10))
        }
        busyText = TextView(this).apply {
            visibility = View.GONE
            style(12f, COL_TEXT)
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        connectHint = TextView(this).apply {
            style(11f, COL_MUTED)
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        connectButton = primaryButton("ПОДКЛЮЧИТЬ VPN").apply {
            minHeight = dp(54)
            textSize = 15.5f
            setOnClickListener { toggleConnect() }
        }
        bottomBar.addView(busyText)
        bottomBar.addView(connectHint)
        bottomBar.addView(connectButton)

        rootView.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        rootView.addView(bottomBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        setContentView(rootView)
    }

    private fun observeState() {
        uiScope.launch {
            combine(
                Core.configs, Core.selectedConfigId, Core.vpnState, Core.busy,
                Core.selectedProfileId, Core.profiles, Core.lastResult, Core.activeName
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                StateSnapshot(
                    configs = values[0] as List<StoredConfig>,
                    selectedId = values[1] as String?,
                    vpnState = values[2] as Tunnel.State,
                    busy = values[3] as Boolean,
                    profileId = values[4] as String?,
                    profiles = values[5] as List<GameProfile>,
                    lastResult = values[6] as OptimizationResult?,
                    activeName = values[7] as String?,
                )
            }.collect { render(it) }
        }
        uiScope.launch {
            while (true) {
                delay(4000)
                lastSnapshot?.let { render(it) }
            }
        }
    }

    private data class StateSnapshot(
        val configs: List<StoredConfig>,
        val selectedId: String?,
        val vpnState: Tunnel.State,
        val busy: Boolean,
        val profileId: String?,
        val profiles: List<GameProfile>,
        val lastResult: OptimizationResult?,
        val activeName: String?,
    )

    private fun networkLabel(): String {
        return runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            when {
                caps == null -> "нет сети"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "мобильная"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "сеть"
            }
        }.getOrDefault("сеть")
    }

    private fun render(s: StateSnapshot) {
        lastSnapshot = s

        val vpnLabel = when (val st = s.vpnState) {
            is Tunnel.State.Up.Healthy -> "Подключено"
            is Tunnel.State.Up.HandshakeFailure -> "Ожидание рукопожатия"
            Tunnel.State.Starting -> "Подключение…"
            Tunnel.State.Stopping -> "Отключение…"
            Tunnel.State.Down -> "Отключено"
        }
        statusText.text = vpnLabel
        statusText.setTextColor(
            when (s.vpnState) {
                is Tunnel.State.Up.Healthy -> COL_ACCENT
                is Tunnel.State.Up.HandshakeFailure -> COL_WARN
                Tunnel.State.Starting, Tunnel.State.Stopping -> COL_TEXT
                Tunnel.State.Down -> COL_TEXT
            }
        )
        val selectedName = s.configs.firstOrNull { it.id == s.selectedId }?.name
        val activeName = if (s.vpnState !is Tunnel.State.Down) s.activeName ?: selectedName else selectedName
        statusDetail.text = buildString {
            append("Сеть: ").append(networkLabel())
            if (s.vpnState !is Tunnel.State.Down && activeName != null) {
                append(" · туннель: ").append(activeName)
            }
        }
        connectHint.text = when {
            s.vpnState !is Tunnel.State.Down -> "Активный туннель: ${activeName ?: "VPN"}"
            activeName != null -> "Выбран конфиг: $activeName"
            else -> "Сначала импортируйте конфиг или создайте WARP"
        }

        // Конфиги
        configsBox.removeAllViews()
        if (s.configs.isEmpty()) {
            configsBox.addView(TextView(this).apply {
                text = "Конфигов пока нет. Нажмите «WARP бесплатно» или импортируйте .conf."
                style(12f, COL_MUTED)
                setPadding(dp(2), dp(4), dp(2), dp(8))
            })
        } else {
            s.configs.forEach { cfg ->
                val selected = cfg.id == s.selectedId
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(
                        if (selected) COL_CARD_SEL else COL_CARD,
                        if (selected) COL_ACCENT else COL_BORDER
                    )
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        if (!s.busy) Core.selectConfig(cfg.id)
                    }
                }
                item.addView(TextView(this).apply {
                    text = (if (selected) "● " else "○ ") + cfg.name
                    style(14f, if (selected) COL_ACCENT else COL_TEXT, true)
                })
                item.addView(TextView(this).apply {
                    val src = when (cfg.source) {
                        "warp-api" -> "WARP (сгенерирован)"
                        "auto" -> "автоподбор"
                        "import" -> "импорт"
                        else -> cfg.source
                    }
                    text = "${cfg.kind} · ${cfg.endpoint ?: "endpoint не указан"} · $src"
                    style(11f, COL_MUTED)
                    setPadding(0, dp(2), 0, 0)
                })
                configsBox.addView(item)
            }
        }

        // Профили
        val names = s.profiles.map { it.name }
        val currentAdapter = profilesAdapter
        if (currentAdapter == null || currentAdapter.count != names.size ||
            (0 until names.size).any { currentAdapter.getItem(it) != names[it] }
        ) {
            updatingSpinner = true
            profilesAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            profilesSpinner.adapter = profilesAdapter
            updatingSpinner = false
        }
        val selectedProfile = s.profiles.firstOrNull { it.id == s.profileId } ?: s.profiles.firstOrNull()
        val idx = s.profiles.indexOfFirst { it.id == s.profileId }.coerceAtLeast(0)
        if (profilesSpinner.selectedItemPosition != idx) {
            updatingSpinner = true
            profilesSpinner.setSelection(idx, false)
            updatingSpinner = false
        }
        if (!spinnerListenerSet) {
            spinnerListenerSet = true
            profilesSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (updatingSpinner) return
                    val list = Core.profiles.value
                    if (position in list.indices && list[position].id != Core.selectedProfileId.value) {
                        Core.selectProfile(list[position].id)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        if (selectedProfile != null) {
            targetsText.text = "Цели: " + selectedProfile.targets.joinToString(" · ")
        }

        // Кнопка подключения
        val isDown = s.vpnState is Tunnel.State.Down
        connectButton.isEnabled = !s.busy
        connectButton.alpha = if (s.busy) 0.6f else 1f
        if (isDown) {
            connectButton.text = "ПОДКЛЮЧИТЬ VPN"
            connectButton.background = rounded(COL_ACCENT, null, 14)
            connectButton.setTextColor(Color.WHITE)
        } else {
            connectButton.text = "ОТКЛЮЧИТЬ VPN"
            connectButton.background = rounded(COL_ACCENT_SOFT, COL_ACCENT, 14)
            connectButton.setTextColor(COL_ACCENT)
        }

        busyText.visibility = if (s.busy || progressMessage.isNotBlank()) View.VISIBLE else View.GONE
        busyText.text = progressMessage.ifBlank { if (s.busy) "Выполняется…" else "" }

        if (s.lastResult !== lastResultShown) {
            lastResultShown = s.lastResult
            renderResult(s.lastResult)
        }
    }

    private fun setProgress(msg: String) {
        progressMessage = msg
        busyText.visibility = if (msg.isNotBlank()) View.VISIBLE else View.GONE
        busyText.text = msg
    }

    private fun renderResult(res: OptimizationResult?) {
        resultBox.removeAllViews()
        if (res == null) {
            resultBox.addView(TextView(this).apply {
                text = "Нажмите «Автоподбор под профиль»: приложение проверит WARP-эндпоинты, выберет лучший маршрут и создаст оптимизированный конфиг."
                style(12f, COL_MUTED)
            })
            return
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(TextView(this).apply {
            text = "База: ${res.baseName}"
            style(13f, COL_TEXT, true)
        })
        res.directPing?.let {
            card.addView(TextView(this).apply {
                text = "Напрямую до ${it.target}: ${it.short()}"
                style(12f, COL_MUTED)
                setPadding(0, dp(4), 0, dp(2))
            })
        }
        val best = res.chosen
        card.addView(TextView(this).apply {
            text = when {
                best != null -> "Лучший UDP-эндпоинт: ${best.endpoint} · ${best.rtt.short()}"
                res.masquePlan != null -> "UDP WARP заблокирован — подобран путь MASQUE (TCP 443)."
                else -> "Рабочих эндпоинтов не найдено, оставлен исходный конфиг."
            }
            style(12f, if (best != null || res.masquePlan != null) COL_ACCENT else COL_WARN, true)
            setPadding(0, dp(6), 0, dp(4))
        })
        res.masquePlan?.let { plan ->
            val rtt = plan.rttMs?.let { " · ${"%.1f".format(it)} мс" }.orEmpty()
            val mode = if (plan.preferHttp3) "HTTP/3, запасной HTTP/2" else "HTTP/2 (TCP 443)"
            card.addView(TextView(this).apply {
                text = "MASQUE: $mode · ${plan.endpointH2}$rtt"
                style(11f, COL_MUTED)
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        res.candidates.take(6).forEachIndexed { i, c ->
            card.addView(TextView(this).apply {
                text = "${i + 1}. ${c.endpoint} — ${c.rtt.short()}"
                style(11f, COL_MUTED)
            })
        }
        resultBox.addView(card)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun selectedConfigOrToast(): StoredConfig? {
        val cfg = Core.selectedConfig()
        if (cfg == null) toast("Сначала импортируйте конфиг или создайте WARP")
        return cfg
    }

    private fun registerWarp() {
        if (Core.busy.value) return
        setProgress("Регистрация бесплатного WARP…")
        uiScope.launch {
            val res = Core.registerWarp { msg ->
                runOnUiThread { setProgress(msg) }
            }
            setProgress("")
            res.onSuccess { toast("WARP-конфиг создан: ${it.name}") }
            res.onFailure { alert("Не удалось создать WARP", it.message ?: "Ошибка регистрации WARP") }
        }
    }

    private fun runDiagnostics() {
        if (Core.busy.value) return
        setProgress("Диагностика WARP…")
        uiScope.launch {
            val report = runCatching { WarpDiagnostics.run(Core.selectedConfig()) }
                .getOrElse { "Ошибка диагностики: ${ConfigTools.formatError(it)}" }
            setProgress("")
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Диагностика WARP")
                .setMessage(report)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun importFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            toast("Буфер обмена пуст")
            return
        }
        if (text.contains("://") && !text.contains("[Interface]", true)) {
            importFromUriOrText(text.trim())
        } else {
            importRawConfig(text, "буфер обмена")
        }
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, openDocRequest)
        } catch (_: Exception) {
            toast("Не удалось открыть файловый менеджер")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == openDocRequest && resultCode == RESULT_OK) {
            data?.data?.let { uri -> importFromUri(uri) }
        } else if (requestCode == vpnRequest) {
            val cfg = pendingConnect
            val masque = pendingMasque
            pendingConnect = null
            pendingMasque = false
            if (resultCode == RESULT_OK && masque) {
                doConnectMasque()
            } else if (resultCode == RESULT_OK && cfg != null) {
                doConnect(cfg)
            } else if (cfg != null || masque) {
                toast("Разрешение VPN не выдано")
            }
        }
    }

    private fun importFromUri(uri: Uri) {
        uiScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                toast("Не удалось прочитать файл")
            } else {
                importRawConfig(text, "файл")
            }
        }
    }

    private fun importRawConfig(text: String, source: String) {
        val clean = text.trim()
        if (!clean.contains("[Interface]", true) || !clean.contains("[Peer]", true)) {
            toast("Это не похоже на WireGuard/AmneziaWG конфиг")
            return
        }
        val parsed = ConfigTools.describe(clean)
        parsed.onSuccess { info ->
            val cfg = Core.addConfig(info.name, clean, "import")
            toast("Импортирован: ${cfg.name} (${cfg.kind})")
        }.onFailure { e ->
            AlertDialog.Builder(this)
                .setTitle("Конфиг не подходит")
                .setMessage(e.message ?: "Ошибка разбора конфига")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun importFromUriOrText(text: String) {
        val schemes = listOf("wireguard://", "wg://", "amneziawg://", "awg://")
        val matched = schemes.firstOrNull { text.startsWith(it, true) }
        if (matched == null) {
            if (text.startsWith("http://", true) || text.startsWith("https://", true)) {
                toast("Импорт по ссылке не поддерживается: сохраните .conf и откройте файлом")
            } else {
                importRawConfig(text, "импорт")
            }
            return
        }
        val body = text.substring(matched.length)
        val parts = body.split("#", limit = 2)
        val query = parts[0]
        val params = query.split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i > 0) it.substring(0, i).lowercase() to Uri.decode(it.substring(i + 1)) else null
        }.toMap()
        val priv = params["privatekey"] ?: params["private_key"] ?: params["key"]
        val addr = params["address"] ?: params["ip"]
        val pub = params["publickey"] ?: params["public_key"] ?: params["peer"]
        val endpoint = params["endpoint"] ?: params["host"]
        if (priv.isNullOrBlank() || pub.isNullOrBlank() || endpoint.isNullOrBlank()) {
            toast("В ссылке не хватает ключей или endpoint")
            return
        }
        val raw = buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $priv")
            if (!addr.isNullOrBlank()) appendLine("Address = $addr")
            appendLine("DNS = 1.1.1.1")
            params["mtu"]?.toIntOrNull()?.let { appendLine("MTU = $it") }
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $pub")
            params["presharedkey"]?.takeIf { it.isNotBlank() }?.let { appendLine("PresharedKey = $it") }
            appendLine("AllowedIPs = 0.0.0.0/0, ::/0")
            appendLine("Endpoint = $endpoint")
        }
        importRawConfig(raw, "ссылка")
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                intent.data?.let { importFromUri(it) }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!text.isNullOrBlank()) {
                    if (text.contains("[Interface]", true)) importRawConfig(text, "отправка")
                    else importFromUriOrText(text.trim())
                }
            }
        }
        intent.action = null
        intent.data = null
    }

    private fun deleteSelected() {
        val cfg = selectedConfigOrToast() ?: return
        AlertDialog.Builder(this)
            .setTitle("Удалить конфиг?")
            .setMessage(cfg.name)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                Core.deleteConfig(cfg.id)
                toast("Удалено")
            }
            .show()
    }

    private fun editProfileTargets() {
        val profile = Core.selectedProfile()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(profile.targets.joinToString("\n"))
            minLines = 3
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Цели для «${profile.name}»")
            .setMessage("Хост или host:port, по одному на строке. Используется TCP-замер с fallback на ICMP.")
            .setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить") { _, _ ->
                val targets = input.text.toString().split('\n', ',', ' ')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                if (targets.isEmpty()) {
                    toast("Нужна хотя бы одна цель")
                    return@setPositiveButton
                }
                val updated = Core.profiles.value.map {
                    if (it.id == profile.id) it.copy(targets = targets) else it
                }
                Core.saveProfiles(updated)
                toast("Цели сохранены")
            }
            .show()
    }

    private fun measurePing() {
        if (Core.busy.value) return
        val profile = Core.selectedProfile()
        setProgress("Замер пинга: ${profile.name}…")
        uiScope.launch {
            val results = withContext(Dispatchers.IO) {
                profile.targets.map { NetworkTester.testTarget(it, 3) }
            }
            setProgress("")
            val msg = buildString {
                appendLine("Профиль: ${profile.name}")
                appendLine("Сеть: ${networkLabel()}")
                appendLine()
                results.forEach { r ->
                    appendLine("${r.target}")
                    appendLine("  ${r.short()} [${r.method}]")
                }
                appendLine()
                if (Core.isVpnUp()) {
                    append("Замер выполнен через активный VPN. Это оценка маршрута до указанных целей, а не гарантированный игровой пинг.")
                } else {
                    append("Замер выполнен напрямую, без VPN. Подключите VPN и повторите замер, чтобы оценить путь через туннель.")
                }
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Результаты замера")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun runOptimize() {
        if (Core.busy.value) return
        val base = selectedConfigOrToast() ?: return
        val profile = Core.selectedProfile()
        setProgress("Автоподбор…")
        uiScope.launch {
            val res = Core.optimize(base, profile) { msg ->
                runOnUiThread { setProgress(msg) }
            }
            setProgress("")
            res.onFailure {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Ошибка автоподбора")
                    .setMessage(it.message ?: "Не удалось выполнить подбор")
                    .setPositiveButton("OK", null)
                    .show()
            }
            res.onSuccess {
                toast(
                    when {
                        it.chosen != null -> "Создан оптимизированный конфиг"
                        it.masquePlan != null -> "UDP WARP недоступен: подобран путь MASQUE"
                        else -> "Рабочих эндпоинтов не найдено"
                    }
                )
            }
        }
    }

    private fun toggleConnect() {
        if (Core.busy.value) return
        val vpnActive = Core.vpnState.value !is Tunnel.State.Down
        if (vpnActive) {
            setProgress("Отключение…")
            uiScope.launch {
                val res = Core.disconnect()
                setProgress("")
                res.onFailure { toast(it.message ?: "Ошибка отключения") }
            }
            return
        }
        val cfg = selectedConfigOrToast() ?: return
        val prepare = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            alert("VPN недоступен", e.message ?: e.javaClass.simpleName)
            return
        }
        if (prepare != null) {
            pendingConnect = cfg
            try {
                startActivityForResult(prepare, vpnRequest)
            } catch (e: Exception) {
                pendingConnect = null
                alert("VPN недоступен", e.message ?: e.javaClass.simpleName)
            }
        } else {
            doConnect(cfg)
        }
    }

    private fun connectMasqueOnly() {
        if (Core.busy.value) return
        val prepare = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            alert("VPN недоступен", e.message ?: e.javaClass.simpleName)
            return
        }
        if (prepare != null) {
            pendingMasque = true
            try {
                startActivityForResult(prepare, vpnRequest)
            } catch (e: Exception) {
                pendingMasque = false
                alert("VPN недоступен", e.message ?: e.javaClass.simpleName)
            }
        } else {
            doConnectMasque()
        }
    }

    private fun doConnectMasque() {
        setProgress("Подключение WARP MASQUE (TCP 443)…")
        uiScope.launch {
            val res = Core.connectMasqueOnly { msg ->
                runOnUiThread { setProgress(msg) }
            }
            setProgress("")
            res.onFailure { alert("MASQUE не подключился", it.message ?: "Ошибка VPN") }
        }
    }

    private fun doConnect(cfg: StoredConfig) {
        setProgress("Подключение: ${cfg.name}…")
        uiScope.launch {
            val res = Core.connect(cfg) { msg ->
                runOnUiThread { setProgress(msg) }
            }
            setProgress("")
            res.onFailure { alert("Не удалось подключиться", it.message ?: "Ошибка VPN") }
        }
    }

    private fun alert(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }
}
