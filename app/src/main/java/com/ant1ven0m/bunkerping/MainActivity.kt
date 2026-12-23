package com.ant1ven0m.bunkerping

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.ant1ven0m.bunkerping.core.ConfigTools
import com.ant1ven0m.bunkerping.core.Core
import com.ant1ven0m.bunkerping.core.GameProfile
import com.ant1ven0m.bunkerping.core.NetworkTester
import com.ant1ven0m.bunkerping.core.OptimizationResult
import com.ant1ven0m.bunkerping.core.PingResult
import com.ant1ven0m.bunkerping.core.SplitMode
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
import java.text.Collator

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootView: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var configsBox: LinearLayout
    private lateinit var profilesSpinner: Spinner
    private lateinit var targetsText: TextView
    private lateinit var routingSummary: TextView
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
    private var lastNoticeId: Long = 0L
    private var progressMessage: String = ""
    private var configsKey: String? = null

    private val openDocRequest = 1001
    private val vpnRequest = 1002
    private val notifRequest = 1003

    companion object {
        private val COL_BG = Color.parseColor("#050506")
        private val COL_BAR = Color.parseColor("#09090B")
        private val COL_CARD = Color.parseColor("#101014")
        private val COL_CARD_SEL = Color.parseColor("#200C10")
        private val COL_SURFACE = Color.parseColor("#17171C")
        private val COL_BORDER = Color.parseColor("#24242B")
        private val COL_ACCENT = Color.parseColor("#FF2E3F")
        private val COL_ACCENT_SOFT = Color.parseColor("#2A0D11")
        private val COL_ACCENT_LINE = Color.parseColor("#6B1820")
        private val COL_TEXT = Color.parseColor("#F4F4F5")
        private val COL_MUTED = Color.parseColor("#8B8B94")
        private val COL_WARN = Color.parseColor("#FFB020")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        applySystemInsets()
        observeState()
        observeNotices()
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

    private fun accentFill(radiusDp: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#FF3B4C"), Color.parseColor("#D9142A"))
        ).apply {
            cornerRadius = dp(radiusDp).toFloat()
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
        letterSpacing = 0.02f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = accentFill(18)
        minHeight = dp(52)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun secondaryButton(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(COL_TEXT)
        background = rounded(COL_SURFACE, COL_BORDER, 16)
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun accentGhostButton(label: String): Button = secondaryButton(label).apply {
        setTextColor(COL_ACCENT)
        background = rounded(COL_ACCENT_SOFT, COL_ACCENT_LINE, 16)
    }

    private fun rowify(button: Button): Button = button.apply {
        textSize = 13.5f
        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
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
        style(11.5f, COL_MUTED, true)
        letterSpacing = 0.16f
        setPadding(dp(4), dp(20), 0, dp(8))
    }

    private fun card(radiusDp: Int = 20): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(COL_CARD, COL_BORDER, radiusDp)
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun buildUi() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(COL_BG)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
        }
        scroll.addView(content)

        // Шапка: логотип, название проекта и компактное меню
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(16))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo_mark)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val brand = SpannableString("BunkerPing").apply {
            setSpan(ForegroundColorSpan(COL_TEXT), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(COL_ACCENT), 6, 10, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        titles.addView(TextView(this).apply {
            text = brand
            style(24f, COL_TEXT, true)
            letterSpacing = -0.02f
            includeFontPadding = false
        })
        titles.addView(TextView(this).apply {
            text = "WARP · MASQUE · низкий пинг"
            style(11f, COL_MUTED)
            setPadding(0, dp(3), 0, 0)
            includeFontPadding = false
        })
        header.addView(titles)
        header.addView(TextView(this).apply {
            text = "⋯"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(COL_TEXT)
            background = rounded(COL_SURFACE, COL_BORDER, 20)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            stateListAnimator = null
            contentDescription = "Ещё"
            setOnClickListener { showMoreMenu() }
        })
        content.addView(header)

        // Статус
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#1C0E12"), COL_CARD)
            ).apply {
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), COL_BORDER)
            }
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        statusCard.addView(TextView(this).apply {
            text = "СТАТУС"
            style(10f, COL_MUTED, true)
            letterSpacing = 0.16f
        })
        statusText = TextView(this).apply {
            text = "Отключено"
            style(23f, COL_TEXT, true)
            setPadding(0, dp(4), 0, 0)
        }
        statusDetail = TextView(this).apply {
            text = "Сеть: проверка…"
            style(12f, COL_MUTED)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        }
        statusCard.addView(statusText)
        statusCard.addView(statusDetail)
        content.addView(statusCard)

        // Профиль игры
        content.addView(sectionTitle("Профиль"))
        val profileCard = card()
        profileCard.setPadding(dp(14), dp(10), dp(14), dp(14))
        profilesSpinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        profileCard.addView(profilesSpinner)
        targetsText = TextView(this).apply {
            style(11.5f, COL_MUTED)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(2), dp(4), dp(12))
        }
        profileCard.addView(targetsText)
        profileCard.addView(accentGhostButton("Автоподбор под профиль").apply {
            minHeight = dp(48)
            textSize = 14f
            setOnClickListener { runOptimize() }
        })
        content.addView(profileCard)

        // Маршрутизация и раздельный туннель
        content.addView(sectionTitle("Маршрутизация"))
        val routeCard = card().apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { showRoutingDialog() }
        }
        routingSummary = TextView(this).apply {
            text = "Весь трафик · Telegram, YouTube, игры"
            style(14.5f, COL_TEXT, true)
        }
        routeCard.addView(routingSummary)
        routeCard.addView(TextView(this).apply {
            text = "Нажмите, чтобы настроить раздельный туннель по приложениям"
            style(11f, COL_MUTED)
            setPadding(0, dp(3), 0, 0)
        })
        content.addView(routeCard)

        // Конфиги
        content.addView(sectionTitle("Конфиги"))
        configsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(configsBox)
        content.addView(buttonRow(
            rowify(accentGhostButton("WARP бесплатно")).apply { setOnClickListener { registerWarp() } },
            rowify(secondaryButton("Импорт")).apply { setOnClickListener { showImportMenu() } }
        ).apply { setPadding(0, dp(4), 0, 0) })

        // Результат автоподбора (показывается только после подбора)
        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(16), 0, 0)
        }
        content.addView(resultBox)

        content.addView(TextView(this).apply {
            text = "Конфиги и профили хранятся только на устройстве и зашифрованы (AES-256-GCM, Android Keystore). Телеметрии нет."
            style(10.5f, COL_MUTED)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(22), dp(4), 0)
        })

        // Нижняя панель с кнопкой подключения — всегда на экране
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BAR)
            setPadding(dp(18), dp(12), dp(18), dp(14))
        }
        busyText = TextView(this).apply {
            visibility = View.GONE
            style(12f, COL_TEXT)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        connectHint = TextView(this).apply {
            style(11f, COL_MUTED)
            setPadding(dp(4), 0, dp(4), dp(8))
            maxLines = 2
        }
        connectButton = primaryButton("ПОДКЛЮЧИТЬ VPN").apply {
            minHeight = dp(56)
            textSize = 15.5f
            letterSpacing = 0.04f
            background = accentFill(28)
            setOnClickListener { toggleConnect() }
        }
        bottomBar.addView(busyText)
        bottomBar.addView(connectHint)
        bottomBar.addView(connectButton)

        rootView.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        rootView.addView(View(this).apply {
            setBackgroundColor(COL_BORDER)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ))
        rootView.addView(bottomBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        setContentView(rootView)
    }

    private fun showImportMenu() {
        val items = arrayOf("Файл .conf", "Из буфера обмена")
        AlertDialog.Builder(this)
            .setTitle("Импорт конфига")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickFile()
                    1 -> importFromClipboard()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showMoreMenu() {
        val items = arrayOf(
            "Диагностика WARP",
            "MASQUE TCP 443",
            "Замерить пинг",
            "Изменить цели профиля",
            "Маршрутизация и раздельный туннель",
            "Удалить выбранный конфиг",
        )
        AlertDialog.Builder(this)
            .setTitle("Ещё")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runDiagnostics()
                    1 -> connectMasqueOnly()
                    2 -> measurePing()
                    3 -> editProfileTargets()
                    4 -> showRoutingDialog()
                    5 -> deleteSelected()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun observeNotices() {
        uiScope.launch {
            Core.notice.collect { notice ->
                if (notice != null && notice.id != lastNoticeId) {
                    lastNoticeId = notice.id
                    toast(notice.message)
                }
            }
        }
    }

    private fun observeState() {
        uiScope.launch {
            combine(
                Core.configs, Core.selectedConfigId, Core.vpnState, Core.busy,
                Core.selectedProfileId, Core.profiles, Core.lastResult, Core.activeName,
                Core.livePing, Core.splitMode, Core.splitPackages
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
                    livePing = values[8] as PingResult?,
                    splitMode = values[9] as SplitMode,
                    splitPackages = values[10] as Set<String>,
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
        val livePing: PingResult?,
        val splitMode: SplitMode,
        val splitPackages: Set<String>,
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
        val profileName = s.profiles.firstOrNull { it.id == s.profileId }?.name
            ?: s.profiles.firstOrNull()?.name ?: "игра"
        statusDetail.text = buildString {
            append("Сеть: ").append(networkLabel())
            if (s.vpnState !is Tunnel.State.Down && activeName != null) {
                append(" · туннель: ").append(activeName)
            }
            if (s.vpnState is Tunnel.State.Up.Healthy && activeName != null &&
                !activeName.startsWith("WARP MASQUE")
            ) {
                append(" · резерв MASQUE 443")
            }
            val live = s.livePing
            if (s.vpnState is Tunnel.State.Up.Healthy && live?.ok == true) {
                val ms = live.avgMs ?: 0.0
                val quality = when {
                    ms <= 80.0 -> "низкий"
                    ms <= 140.0 -> "средний"
                    else -> "высокий"
                }
                append(" · пинг ").append("%.0f".format(ms)).append(" мс (").append(quality).append(")")
            }
        }
        connectHint.text = when {
            s.vpnState !is Tunnel.State.Down -> "Игра: $profileName · ${activeName ?: "VPN"}"
            activeName != null -> "Автоподстройка: $profileName · $activeName"
            else -> "Сначала создайте WARP или импортируйте конфиг"
        }

        // Конфиги: перестраиваем список только при изменении набора/выбора
        val key = s.selectedId + "|" + s.configs.joinToString(";") {
            "${it.id}:${it.name}:${it.kind}:${it.endpoint}:${it.source}"
        }
        if (configsKey != key) {
            configsKey = key
            configsBox.removeAllViews()
            if (s.configs.isEmpty()) {
                configsBox.addView(TextView(this).apply {
                    text = "Конфигов пока нет. Нажмите «WARP бесплатно» или «Импорт»."
                    style(12f, COL_MUTED)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(dp(4), dp(4), dp(4), dp(8))
                })
            } else {
                s.configs.forEach { cfg ->
                val selected = cfg.id == s.selectedId
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(
                        if (selected) COL_CARD_SEL else COL_CARD,
                        if (selected) COL_ACCENT else COL_BORDER,
                        16
                    )
                    setPadding(dp(16), dp(12), dp(16), dp(12))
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
        }

        // Маршрутизация
        routingSummary.text = when (s.splitMode) {
            SplitMode.ALL -> "Весь трафик · Telegram, YouTube, игры"
            SplitMode.EXCLUDE -> "Исключено из VPN: ${s.splitPackages.size} прил."
            SplitMode.INCLUDE -> "Только через VPN: ${s.splitPackages.size} прил."
        }

        // Профили
        val names = s.profiles.map { it.name }
        val currentAdapter = profilesAdapter
        if (currentAdapter == null || currentAdapter.count != names.size ||
            (0 until names.size).any { currentAdapter.getItem(it) != names[it] }
        ) {
            updatingSpinner = true
            profilesAdapter = DarkSpinnerAdapter(names)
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
                        autoTuneForProfile(list[position])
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
            connectButton.background = accentFill(28)
            connectButton.setTextColor(Color.WHITE)
        } else {
            connectButton.text = "ОТКЛЮЧИТЬ VPN"
            connectButton.background = rounded(COL_ACCENT_SOFT, COL_ACCENT, 28)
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
            resultBox.visibility = View.GONE
            return
        }
        resultBox.visibility = View.VISIBLE
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER, 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "РЕЗУЛЬТАТ ПОДБОРА"
            style(10f, COL_MUTED, true)
            letterSpacing = 0.16f
        })
        card.addView(TextView(this).apply {
            text = "База: ${res.baseName}"
            style(13.5f, COL_TEXT, true)
            setPadding(0, dp(4), 0, 0)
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
            showReportDialog("Диагностика WARP", report, copyable = true)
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
            showReportDialog("Результаты замера", msg, copyable = true)
        }
    }

    /** При смене игры автоматически подстраивает WARP-конфиг под её низкий пинг. */
    private fun autoTuneForProfile(profile: GameProfile) {
        if (Core.busy.value) return
        val cfg = Core.selectedConfig() ?: return
        if (!Core.isWarpConfig(cfg)) return
        if (Core.isVpnUp()) {
            uiScope.launch {
                setProgress("Переподстройка под ${profile.name}…")
                val res = Core.retuneAndReconnect(profile) { msg ->
                    runOnUiThread { setProgress(msg) }
                }
                setProgress("")
                res.onSuccess { toast("Переподключено под ${profile.name}") }
                res.onFailure { toast(it.message ?: "Не удалось переподключиться") }
            }
            return
        }
        uiScope.launch {
            setProgress("Автоподстройка под ${profile.name}…")
            val res = Core.optimize(cfg, profile) { msg ->
                runOnUiThread { setProgress(msg) }
            }
            setProgress("")
            res.onSuccess { r ->
                val fastest = r.chosen?.rtt?.avgMs
                val suffix = if (fastest != null) " · ${"%.0f".format(fastest)} мс" else " · MASQUE TCP 443"
                toast("Подстроено под ${profile.name}$suffix")
            }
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
        showReportDialog(title, message, copyable = false)
    }

    private inner class DarkSpinnerAdapter(items: List<String>) :
        ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
        init {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = super.getView(position, convertView, parent) as TextView
            tv.setTextColor(COL_TEXT)
            tv.textSize = 15.5f
            tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            tv.includeFontPadding = false
            return tv
        }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = super.getDropDownView(position, convertView, parent) as TextView
            tv.setTextColor(COL_TEXT)
            tv.textSize = 14.5f
            tv.setBackgroundColor(COL_SURFACE)
            tv.setPadding(dp(14), dp(12), dp(14), dp(12))
            return tv
        }
    }

    private data class InstalledApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val icon: android.graphics.drawable.Drawable? = null,
    )

    private fun loadInstalledApps(): List<InstalledApp> {
        val pm = packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())
        val result = ArrayList<InstalledApp>(apps.size)
        for (ai in apps) {
            val pkg = ai.packageName ?: continue
            if (pkg == packageName) continue
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg)
                .ifBlank { pkg }
            val system = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            val icon = runCatching { ai.loadIcon(pm) }.getOrNull()
            result.add(InstalledApp(pkg, label, system, icon))
        }
        val collator = Collator.getInstance()
        // Пользовательские приложения сверху, системные — ниже; внутри групп по алфавиту.
        return result.sortedWith { a, b ->
            if (a.isSystem != b.isSystem) {
                if (a.isSystem) 1 else -1
            } else {
                collator.compare(a.label, b.label)
            }
        }
    }

    private fun showRoutingDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER, 24)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "BUNKERPING · ТРАФИК"
            style(10f, COL_ACCENT, true)
            letterSpacing = 0.18f
        })
        root.addView(TextView(this).apply {
            text = "Маршрутизация"
            style(19f, COL_TEXT, true)
            setPadding(0, dp(4), 0, dp(6))
        })
        root.addView(TextView(this).apply {
            text = "Весь трафик идёт через VPN: Telegram, YouTube, браузер и игры. Раздельный туннель исключает выбранные приложения из VPN или пускает через VPN только нужные."
            style(11.5f, COL_MUTED)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, 0, 0, dp(10))
        })

        val scrollHeight = minOf(dp(440), (resources.displayMetrics.heightPixels * 0.52f).toInt())
        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, scrollHeight)
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)

        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rbAll = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Весь трафик (универсальный)"
            textSize = 14f
            setTextColor(COL_TEXT)
            setPadding(0, dp(4), 0, dp(4))
        }
        val rbExclude = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Исключить выбранные приложения"
            textSize = 14f
            setTextColor(COL_TEXT)
            setPadding(0, dp(4), 0, dp(4))
        }
        val rbInclude = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Только выбранные приложения"
            textSize = 14f
            setTextColor(COL_TEXT)
            setPadding(0, dp(4), 0, dp(4))
        }
        group.addView(rbAll)
        group.addView(rbExclude)
        group.addView(rbInclude)
        val initialMode = Core.splitMode.value
        when (initialMode) {
            SplitMode.ALL -> rbAll.isChecked = true
            SplitMode.EXCLUDE -> rbExclude.isChecked = true
            SplitMode.INCLUDE -> rbInclude.isChecked = true
        }
        body.addView(group)

        data class Row(val row: View, val check: CheckBox, val app: InstalledApp)
        val rows = mutableListOf<Row>()
        var cachedApps: List<InstalledApp> = emptyList()
        val checkRefresh = mutableListOf<() -> Unit>()
        val selected = Core.splitPackages.value.toMutableSet()
        val selectedInfo = TextView(this).apply {
            style(11.5f, COL_MUTED)
            setPadding(0, dp(2), 0, dp(6))
            visibility = if (initialMode == SplitMode.ALL) View.GONE else View.VISIBLE
        }
        fun updateSelectedInfo() {
            selectedInfo.text = "Выбрано: ${selected.size}"
        }
        updateSelectedInfo()
        body.addView(selectedInfo)

        val bulkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = if (initialMode == SplitMode.ALL) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val search = EditText(this).apply {
            hint = "Поиск приложения…"
            textSize = 13.5f
            setTextColor(COL_TEXT)
            setHintTextColor(COL_MUTED)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            background = rounded(COL_BG, COL_BORDER, 12)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            visibility = if (initialMode == SplitMode.ALL) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8); topMargin = dp(4) }
        }
        body.addView(search)

        fun refreshChecks() {
            checkRefresh.forEach { it() }
            updateSelectedInfo()
        }
        fun visibleApps(): List<InstalledApp> {
            val q = search.text?.toString()?.trim()?.lowercase() ?: ""
            return if (q.isEmpty()) cachedApps else cachedApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        val btnSelectAll = smallChip("Выбрать все")
        val btnClear = smallChip("Снять")
        bulkRow.addView(btnSelectAll.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                visibleApps().forEach { selected.add(it.packageName) }
                refreshChecks()
            }
        })
        bulkRow.addView(btnClear.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) }
            setOnClickListener {
                visibleApps().forEach { selected.remove(it.packageName) }
                refreshChecks()
            }
        })
        body.addView(bulkRow)

        val allHint = TextView(this).apply {
            text = "При режиме «Весь трафик» через VPN идут все приложения — выбирать ничего не нужно."
            style(11.5f, COL_MUTED)
            setPadding(0, dp(8), 0, dp(4))
            visibility = if (initialMode == SplitMode.ALL) View.VISIBLE else View.GONE
        }
        body.addView(allHint)

        val appsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (initialMode == SplitMode.ALL) View.GONE else View.VISIBLE
        }
        body.addView(appsBox)
        val loading = TextView(this).apply {
            text = "Загрузка приложений…"
            style(12f, COL_MUTED)
            setPadding(0, dp(8), 0, dp(8))
        }
        appsBox.addView(loading)

        fun applyFilter(query: String) {
            val q = query.trim().lowercase()
            rows.forEach { r ->
                val hit = q.isEmpty() || r.app.label.lowercase().contains(q) ||
                    r.app.packageName.lowercase().contains(q)
                r.row.visibility = if (hit) View.VISIBLE else View.GONE
            }
        }
        fun updateModeUi(mode: SplitMode) {
            val all = mode == SplitMode.ALL
            search.visibility = if (all) View.GONE else View.VISIBLE
            appsBox.visibility = if (all) View.GONE else View.VISIBLE
            selectedInfo.visibility = if (all) View.GONE else View.VISIBLE
            bulkRow.visibility = if (all) View.GONE else View.VISIBLE
            allHint.visibility = if (all) View.VISIBLE else View.GONE
            if (all) {
                search.text.clear()
                applyFilter("")
            }
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                rbExclude.id -> SplitMode.EXCLUDE
                rbInclude.id -> SplitMode.INCLUDE
                else -> SplitMode.ALL
            }
            updateModeUi(mode)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter(s?.toString() ?: "")
        })

        uiScope.launch {
            val apps = withContext(Dispatchers.IO) { loadInstalledApps() }
            cachedApps = apps
            appsBox.removeAllViews()
            rows.clear()
            checkRefresh.clear()
            if (apps.isEmpty()) {
                appsBox.addView(TextView(this@MainActivity).apply {
                    text = "Установленные приложения не найдены"
                    style(12f, COL_MUTED)
                    setPadding(0, dp(8), 0, dp(8))
                })
            } else {
                val iconSize = dp(24)
                apps.forEach { app ->
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(2), 0, dp(2))
                        isClickable = true
                        setOnClickListener { }
                    }
                    val iv = android.widget.ImageView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
                            .apply { marginEnd = dp(10) }
                        setImageDrawable(app.icon)
                        alpha = if (app.isSystem) 0.85f else 1f
                    }
                    val cb = CheckBox(this@MainActivity).apply {
                        text = if (app.isSystem) "${app.label} · системное" else app.label
                        textSize = 13.5f
                        setTextColor(COL_TEXT)
                        isChecked = app.packageName in selected
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) selected.add(app.packageName) else selected.remove(app.packageName)
                            updateSelectedInfo()
                        }
                    }
                    row.addView(iv)
                    row.addView(cb, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ))
                    row.setOnClickListener { cb.toggle() }
                    checkRefresh.add {
                        cb.isChecked = app.packageName in selected
                    }
                    appsBox.addView(row)
                    rows.add(Row(row, cb, app))
                }
                applyFilter(search.text?.toString() ?: "")
                updateSelectedInfo()
            }
        }

        root.addView(scroll)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        row.addView(rowify(secondaryButton("Отмена")).apply {
            setOnClickListener { dialog.dismiss() }
        })
        row.addView(rowify(accentGhostButton("Сохранить")).apply {
            setOnClickListener {
                val mode = when (group.checkedRadioButtonId) {
                    rbExclude.id -> SplitMode.EXCLUDE
                    rbInclude.id -> SplitMode.INCLUDE
                    else -> SplitMode.ALL
                }
                if (mode != SplitMode.ALL && selected.isEmpty()) {
                    toast("Выберите хотя бы одно приложение")
                    return@setOnClickListener
                }
                Core.saveSplitTunnel(mode, selected.toSet())
                dialog.dismiss()
                if (Core.isVpnUp()) {
                    toast("Маршрутизация сохранена · переподключаю VPN…")
                    uiScope.launch {
                        setProgress("Применение маршрутизации…")
                        val res = Core.reapplySplitAndReconnect { msg ->
                            runOnUiThread { setProgress(msg) }
                        }
                        setProgress("")
                        res.onSuccess { toast("Маршрутизация применена") }
                        res.onFailure { toast(it.message ?: "Не удалось переподключиться") }
                    }
                } else {
                    toast("Маршрутизация сохранена")
                }
            }
        })
        root.addView(row)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.78f)
            val width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun smallChip(text: String): TextView = TextView(this).apply {
        this.text = text
        style(12f, COL_TEXT, true)
        gravity = Gravity.CENTER
        background = rounded(COL_BG, COL_BORDER, 12)
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }

    private fun showReportDialog(title: String, message: String, copyable: Boolean) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, COL_BORDER, 24)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "BUNKERPING"
            style(10f, COL_ACCENT, true)
            letterSpacing = 0.18f
        })
        root.addView(TextView(this).apply {
            text = title
            style(19f, COL_TEXT, true)
            setPadding(0, dp(4), 0, dp(12))
        })
        val body = TextView(this).apply {
            text = message
            textSize = 12.5f
            setTextColor(Color.parseColor("#D6D6DC"))
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(COL_BG, COL_BORDER, 14)
        }
        val maxReportHeight = minOf(dp(430), (resources.displayMetrics.heightPixels * 0.54f).toInt())
        val scroll = ScrollView(this).apply {
            addView(body)
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (message.length > 700) maxReportHeight else ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(scroll)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        if (copyable) {
            row.addView(rowify(secondaryButton("Копировать")).apply {
                setOnClickListener {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText(title, message))
                    toast("Скопировано")
                    dialog.dismiss()
                }
            })
        }
        row.addView(rowify(accentGhostButton("OK")).apply {
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(row)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.78f)
            val width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }
}
