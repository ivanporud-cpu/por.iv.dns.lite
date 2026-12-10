package ru.muratoptimizer.smartdns.tvlite

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.muratoptimizer.smartdns.BuildConfig
import ru.muratoptimizer.smartdns.DiagLogger
import ru.muratoptimizer.smartdns.R
import ru.muratoptimizer.smartdns.dpi.DpiProtocol
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class TvLiteActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var cfg: TvLiteConfig
    private var strategies: List<LiteStrategyResult> = emptyList()

    private var busy = false
    private val cancelFlag = AtomicBoolean(false)
    private var suppressModeSpinner = false
    private var suppressDnsSpinner = false
    private var suppressStratSpinner = false

    // Views
    private lateinit var tvHeaderMeta: TextView
    private lateinit var btnPower: LinearLayout
    private lateinit var tvPowerTitle: TextView
    private lateinit var tvPowerSub: TextView
    private lateinit var btnAutoSolve: TextView
    private lateinit var btnTestVideoNow: TextView
    private lateinit var btnNextWorkaround: TextView
    private lateinit var btnScanListVideo: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var tvStatusBanner: TextView

    private lateinit var spinnerConnMode: Spinner
    private lateinit var tvModeHint: TextView
    private lateinit var spinnerDnsPreset: Spinner
    private lateinit var btnChangeSni: TextView
    private lateinit var spinnerStrategies: Spinner
    private lateinit var tvActiveCmd: TextView

    private lateinit var btnAntiKillToggle: TextView
    private lateinit var btnAutoBootToggle: TextView
    private lateinit var btnTvPermissions: TextView
    private lateinit var tvMiniLog: TextView

    private val stateListener: (TvLiteRuntimeState) -> Unit = { snap ->
        runOnUiThread { renderRuntime(snap) }
    }

    private val logListener: (List<String>) -> Unit = { lines ->
        runOnUiThread {
            tvMiniLog.text = if (lines.isEmpty()) "Событий пока нет." else lines.takeLast(6).joinToString("\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tv_lite)

        cfg = TvLiteSettings.load(this)
        val savedList = TvLiteSettings.loadStrategies(this)
        strategies = if (savedList.isNotEmpty()) {
            TvLiteStrategies.sortResults(savedList)
        } else {
            TvLiteStrategies.buildInitialList(this, cfg.dpiSni)
        }

        bindViews()
        setupFocusKeys()
        setupSpinners()
        setupClicks()
        renderConfig()
        renderStrategySpinner(selectActive = true)
        renderRuntime(TvLiteBus.snapshot())

        btnPower.post { btnPower.requestFocus() }
    }

    override fun onStart() {
        super.onStart()
        TvLiteBus.addListener(stateListener)
        DiagLogger.addListener(logListener)
        updateRamHeader()
    }

    override fun onStop() {
        super.onStop()
        TvLiteBus.removeListener(stateListener)
        DiagLogger.removeListener(logListener)
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        scope.cancel()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_PERM) {
            if (resultCode == RESULT_OK) {
                startSelectedEngine()
            } else {
                Toast.makeText(
                    this,
                    "VPN отклонён ТВ — переключаюсь на режим SOCKS5 127.0.0.1:1080 без VPN!",
                    Toast.LENGTH_LONG
                ).show()
                saveConfig(cfg.copy(connectionMode = TvConnectionMode.SOCKS5_ONLY_NO_VPN), restartIfRunning = false)
                TvLiteProxyService.startService(this)
            }
        } else if (requestCode == REQ_PERM_SCREEN) {
            renderConfig()
        }
    }

    private fun bindViews() {
        tvHeaderMeta = findViewById(R.id.tvHeaderMeta)
        btnPower = findViewById(R.id.btnPower)
        tvPowerTitle = findViewById(R.id.tvPowerTitle)
        tvPowerSub = findViewById(R.id.tvPowerSub)
        btnAutoSolve = findViewById(R.id.btnAutoSolve)
        btnTestVideoNow = findViewById(R.id.btnTestVideoNow)
        btnNextWorkaround = findViewById(R.id.btnNextWorkaround)
        btnScanListVideo = findViewById(R.id.btnScanListVideo)
        pbProgress = findViewById(R.id.pbProgress)
        tvStatusBanner = findViewById(R.id.tvStatusBanner)

        spinnerConnMode = findViewById(R.id.spinnerConnMode)
        tvModeHint = findViewById(R.id.tvModeHint)
        spinnerDnsPreset = findViewById(R.id.spinnerDnsPreset)
        btnChangeSni = findViewById(R.id.btnChangeSni)
        spinnerStrategies = findViewById(R.id.spinnerStrategies)
        tvActiveCmd = findViewById(R.id.tvActiveCmd)

        btnAntiKillToggle = findViewById(R.id.btnAntiKillToggle)
        btnAutoBootToggle = findViewById(R.id.btnAutoBootToggle)
        btnTvPermissions = findViewById(R.id.btnTvPermissions)
        tvMiniLog = findViewById(R.id.tvMiniLog)
    }

    private fun setupFocusKeys() {
        val views = listOf<View>(
            btnPower, btnAutoSolve, btnTestVideoNow, btnNextWorkaround, btnScanListVideo,
            btnChangeSni, tvActiveCmd, btnAntiKillToggle, btnAutoBootToggle, btnTvPermissions
        )
        for (v in views) {
            v.setOnKeyListener { view, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    view.performClick()
                    true
                } else false
            }
        }
    }

    private fun setupSpinners() {
        val modes = TvConnectionMode.values().toList()
        val modeAdapter = ArrayAdapter(this, R.layout.item_spinner_lite, modes.map { it.shortTitle }).apply {
            setDropDownViewResource(R.layout.item_spinner_lite_dropdown)
        }
        suppressModeSpinner = true
        spinnerConnMode.adapter = modeAdapter
        spinnerConnMode.setSelection(modes.indexOf(cfg.connectionMode).coerceAtLeast(0), false)
        spinnerConnMode.post { suppressModeSpinner = false }
        spinnerConnMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (suppressModeSpinner || busy) return
                val chosen = modes.getOrNull(pos) ?: return
                if (chosen != cfg.connectionMode) {
                    saveConfig(cfg.copy(connectionMode = chosen), restartIfRunning = true)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val dnsList = TvDnsPreset.values().toList()
        val dnsAdapter = ArrayAdapter(this, R.layout.item_spinner_lite, dnsList.map { it.title }).apply {
            setDropDownViewResource(R.layout.item_spinner_lite_dropdown)
        }
        suppressDnsSpinner = true
        spinnerDnsPreset.adapter = dnsAdapter
        spinnerDnsPreset.setSelection(dnsList.indexOf(cfg.dnsPreset).coerceAtLeast(0), false)
        spinnerDnsPreset.post { suppressDnsSpinner = false }
        spinnerDnsPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (suppressDnsSpinner || busy) return
                val chosen = dnsList.getOrNull(pos) ?: return
                if (chosen != cfg.dnsPreset) {
                    saveConfig(cfg.copy(dnsPreset = chosen), restartIfRunning = true)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerStrategies.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (suppressStratSpinner || busy) return
                val chosen = strategies.getOrNull(pos) ?: return
                if (chosen.command != cfg.dpiCommand) {
                    saveConfig(cfg.copy(dpiCommand = chosen.command), restartIfRunning = true)
                    showBanner("Применена стратегия №${pos + 1}: ${chosen.command}", "#34D399")
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupClicks() {
        btnPower.setOnClickListener {
            if (TvLiteBus.isRunning()) {
                TvLiteAntiKill.stopAll(this)
                showBanner("ByeDPI TV Lite остановлен.", "#94A3B8")
            } else {
                requestStartSelectedEngine()
            }
        }

        btnAutoSolve.setOnClickListener { toggleFullAutoSolve() }
        btnTestVideoNow.setOnClickListener { runSingleVideoTestNow() }
        btnNextWorkaround.setOnClickListener { switchToNextWorkaroundAndTest() }
        btnScanListVideo.setOnClickListener { toggleScanSortedList() }
        btnChangeSni.setOnClickListener { showEditSniDialog() }
        tvActiveCmd.setOnClickListener { showEditCommandDialog() }

        btnAntiKillToggle.setOnClickListener {
            val next = !cfg.antiKillEnabled
            saveConfig(cfg.copy(antiKillEnabled = next), restartIfRunning = false)
            if (next && TvLiteBus.isRunning()) {
                TvLiteAntiKill.scheduleKeepAlive(this)
            } else if (!next) {
                TvLiteAntiKill.cancelKeepAlive(this)
            }
            Toast.makeText(
                this,
                if (next) "✓ Защита от выгрузки из памяти ВКЛ" else "Защита от выгрузки ВЫКЛ",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnAutoBootToggle.setOnClickListener {
            val next = !cfg.autoStartOnBoot
            saveConfig(cfg.copy(autoStartOnBoot = next), restartIfRunning = false)
            Toast.makeText(
                this,
                if (next) "✓ Автозапуск при включении ТВ ВКЛ" else "Автозапуск ВЫКЛ",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnTvPermissions.setOnClickListener { showPermissionsDialog() }
    }

    private fun requestStartSelectedEngine() {
        if (cfg.connectionMode.isSocksOnly) {
            TvLiteProxyService.startService(this)
            return
        }
        val prep = try { VpnService.prepare(this) } catch (_: Exception) { null }
        if (prep != null) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(prep, REQ_VPN_PERM)
            } catch (_: Exception) {
                Toast.makeText(this, "VpnService недоступен на этом ТВ — запускаю SOCKS5 :1080!", Toast.LENGTH_LONG).show()
                saveConfig(cfg.copy(connectionMode = TvConnectionMode.SOCKS5_ONLY_NO_VPN), restartIfRunning = false)
                TvLiteProxyService.startService(this)
            }
        } else {
            startSelectedEngine()
        }
    }

    private fun startSelectedEngine() {
        if (cfg.connectionMode.isSocksOnly) {
            TvLiteProxyService.startService(this)
        } else {
            TvLiteVpnService.startService(this)
        }
    }

    private fun saveConfig(next: TvLiteConfig, restartIfRunning: Boolean) {
        cfg = next
        TvLiteSettings.save(this, next)
        renderConfig()
        if (restartIfRunning && TvLiteBus.isRunning()) {
            requestStartSelectedEngine()
        }
    }

    private fun renderConfig() {
        val modes = TvConnectionMode.values().toList()
        suppressModeSpinner = true
        spinnerConnMode.setSelection(modes.indexOf(cfg.connectionMode).coerceAtLeast(0), false)
        spinnerConnMode.post { suppressModeSpinner = false }

        val dnsList = TvDnsPreset.values().toList()
        suppressDnsSpinner = true
        spinnerDnsPreset.setSelection(dnsList.indexOf(cfg.dnsPreset).coerceAtLeast(0), false)
        spinnerDnsPreset.post { suppressDnsSpinner = false }

        tvModeHint.text = cfg.connectionMode.description
        btnChangeSni.text = "SNI: ${cfg.dpiSni}"
        tvActiveCmd.text = "Команда (OK — править): ${cfg.dpiCommand}"

        btnAntiKillToggle.text = if (cfg.antiKillEnabled) "🛡 Не выгружать: ВКЛ" else "🛡 Не выгружать: ВЫКЛ"
        btnAntiKillToggle.setTextColor(Color.parseColor(if (cfg.antiKillEnabled) "#34D399" else "#94A3B8"))

        btnAutoBootToggle.text = if (cfg.autoStartOnBoot) "📺 Автостарт ТВ: ВКЛ" else "📺 Автостарт ТВ: ВЫКЛ"
        btnAutoBootToggle.setTextColor(Color.parseColor(if (cfg.autoStartOnBoot) "#34D399" else "#94A3B8"))

        val batOk = TvLiteAntiKill.isBatteryIgnored(this)
        val ovOk = TvLiteAntiKill.isOverlayGranted(this)
        val vpnOk = TvLiteAntiKill.isVpnGranted(this)
        btnTvPermissions.text = if (batOk && ovOk && vpnOk) {
            "✓ Права ТВ выданы"
        } else {
            "⚙ Выдать права ТВ"
        }
        btnTvPermissions.setTextColor(Color.parseColor(if (batOk && ovOk && vpnOk) "#34D399" else "#FBBF24"))
        updateRamHeader()
    }

    private fun renderStrategySpinner(selectActive: Boolean) {
        if (strategies.isEmpty()) {
            strategies = TvLiteStrategies.buildInitialList(this, cfg.dpiSni)
        }
        val labels = strategies.mapIndexed { idx, item -> item.spinnerLabel(rankNumber = idx + 1) }
        val adapter = ArrayAdapter(this, R.layout.item_spinner_lite, labels).apply {
            setDropDownViewResource(R.layout.item_spinner_lite_dropdown)
        }
        val selIdx = if (selectActive) {
            strategies.indexOfFirst { it.command == cfg.dpiCommand }.coerceAtLeast(0)
        } else 0

        suppressStratSpinner = true
        spinnerStrategies.adapter = adapter
        spinnerStrategies.setSelection(selIdx, false)
        spinnerStrategies.post { suppressStratSpinner = false }
    }

    private fun renderRuntime(snap: TvLiteRuntimeState) {
        if (snap.running) {
            btnPower.setBackgroundResource(R.drawable.bg_lite_power_on)
            tvPowerTitle.text = "● ВКЛЮЧЁН · НАЖМИТЕ ДЛЯ СТОПА"
            val restTxt = if (snap.nativeRestarts > 0) " · перезапусков :native=${snap.nativeRestarts}" else ""
            tvPowerSub.text = "${snap.statusLine}$restTxt"
        } else {
            btnPower.setBackgroundResource(R.drawable.bg_lite_power_off)
            tvPowerTitle.text = "▶ ВКЛЮЧИТЬ BYEDPI LITE"
            tvPowerSub.text = if (snap.lastError.isNotBlank()) "✖ ${snap.lastError}" else "Выключен · ${cfg.connectionMode.shortTitle}"
        }
        updateRamHeader()
    }

    private fun updateRamHeader() {
        val am = getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        val ramStr = try {
            am?.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024L * 1024L)
            val totalMb = mi.totalMem / (1024L * 1024L)
            "ОЗУ свободно: ${availMb}/${totalMb} МБ"
        } catch (_: Exception) {
            "Lite TV"
        }
        tvHeaderMeta.text = "v${BuildConfig.VERSION_NAME} · DPI-only · $ramStr"
    }

    private fun showBanner(text: String, colorHex: String) {
        tvStatusBanner.text = text
        tvStatusBanner.setTextColor(Color.parseColor(colorHex))
    }

    // ==================== ДЕЙСТВИЯ: АВТО-ПОДБОР / ТЕСТ ВИДЕО / СМЕНА РЕЖИМА ====================

    private fun toggleFullAutoSolve() {
        if (busy) {
            cancelFlag.set(true)
            showBanner("Останавливаю авто-подбор…", "#FBBF24")
            return
        }
        if (!cfg.connectionMode.isSocksOnly && !TvLiteAntiKill.isVpnGranted(this)) {
            val prep = try { VpnService.prepare(this) } catch (_: Exception) { null }
            if (prep != null) {
                Toast.makeText(this, "Сначала выдайте разрешение VPN (или выберите SOCKS5 без VPN)", Toast.LENGTH_LONG).show()
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(prep, REQ_VPN_PERM)
                } catch (_: Exception) {}
                return
            }
        }

        busy = true
        cancelFlag.set(false)
        btnAutoSolve.text = "■ ОСТАНОВИТЬ АВТО-ПОДБОР"
        pbProgress.progress = 3
        showBanner("⚡ Запуск полного авто-подбора (стратегии + все 7 режимов подключения)…", "#FBBF24")

        val snapCfg = cfg
        val snapStrats = strategies.toList()

        scope.launch {
            val summary = withContext(Dispatchers.IO) {
                TvLiteAutoSolver.runFullAutoSolve(
                    context = this@TvLiteActivity,
                    currentConfig = snapCfg,
                    currentStrategies = snapStrats,
                    cancelFlag = cancelFlag
                ) { pct, status, updatedList ->
                    runOnUiThread {
                        pbProgress.progress = pct
                        showBanner(status, "#38BDF8")
                        strategies = updatedList
                        renderStrategySpinner(selectActive = false)
                    }
                }
            }

            busy = false
            btnAutoSolve.text = "⚡ АВТО-ПОДБОР (режимы + видео YouTube)"
            pbProgress.progress = 100
            strategies = summary.checkedStrategies
            cfg = TvLiteSettings.load(this@TvLiteActivity)
            renderConfig()
            renderStrategySpinner(selectActive = true)
            showBanner(summary.message, if (summary.success) "#34D399" else "#F87171")
            Toast.makeText(this@TvLiteActivity, summary.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleScanSortedList() {
        if (busy) {
            cancelFlag.set(true)
            showBanner("Останавливаю проверку списка…", "#FBBF24")
            return
        }
        busy = true
        cancelFlag.set(false)
        btnScanListVideo.text = "■ Стоп проверки"
        pbProgress.progress = 0
        showBanner("🎬 Перебираю отсортированные стратегии (загрузка 256 КБ видео YouTube)…", "#38BDF8")

        val snapList = strategies.toList()
        val snapSni = cfg.dpiSni

        scope.launch {
            val sorted = withContext(Dispatchers.IO) {
                TvLiteAutoSolver.scanStrategiesForVideo(
                    context = this@TvLiteActivity,
                    initialList = snapList,
                    sni = snapSni,
                    cancelFlag = cancelFlag,
                    stopOnFirstGoodCount = 0,
                    maxToCheck = 35
                ) { done, total, curList, msg ->
                    runOnUiThread {
                        pbProgress.progress = (done * 100 / maxOf(1, total)).coerceIn(0, 100)
                        showBanner(msg, "#38BDF8")
                        strategies = curList
                        renderStrategySpinner(selectActive = true)
                    }
                }
            }

            busy = false
            btnScanListVideo.text = "▶ Проверить видео по списку"
            pbProgress.progress = 100
            strategies = sorted
            TvLiteSettings.saveStrategies(this@TvLiteActivity, sorted)

            val okList = sorted.filter { it.videoStatus == 1 }
            val best = okList.firstOrNull()
            if (best != null) {
                saveConfig(cfg.copy(dpiCommand = best.command), restartIfRunning = true)
                showBanner("✓ Видео грузится на ${okList.size} стратегиях · применена №1 (${best.speedKbps} КБ/с)", "#34D399")
            } else {
                showBanner("✖ Ни одна стратегия не загрузила видео — нажмите «⚡ АВТО-ПОДБОР» для смены SNI/режима!", "#F87171")
            }
            renderStrategySpinner(selectActive = true)
        }
    }

    private fun runSingleVideoTestNow() {
        if (busy) return
        busy = true
        pbProgress.progress = 20
        showBanner("🎬 Скачиваю тестовый кусок видео 256 КБ с googlevideo.com…", "#38BDF8")

        val isRunning = TvLiteBus.isRunning()
        val snapCfg = cfg

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                if (isRunning && TvLiteVideoProber.isTcpPortOpen(DpiProtocol.VPN_PROXY_HOST, DpiProtocol.VPN_PROXY_PORT, 600)) {
                    TvLiteVideoProber.probeActiveSocks5(DpiProtocol.VPN_PROXY_HOST, DpiProtocol.VPN_PROXY_PORT)
                } else {
                    TvLiteVideoProber.probeStrategyIsolated(this@TvLiteActivity, snapCfg.dpiCommand, snapCfg.dpiSni, AtomicBoolean(false))
                }
            }
            busy = false
            pbProgress.progress = 100
            if (res.ok) {
                showBanner("✓ Видео YouTube грузится! ${res.detail}", "#34D399")
            } else {
                showBanner("✖ Видео НЕ грузится (${res.detail}) — нажмите «⏭ Не грузится? Следующий путь»!", "#F87171")
            }
        }
    }

    /**
     * Быстрая смена обходного пути в 1 нажатие пульта, если в YouTube / SmartTube крутится загрузка:
     * перебирает все 7 режимов подключения по кругу (1 -> 2 -> 3 -> 4 -> 5 -> 6 -> 7) и сразу тестирует видео.
     */
    private fun switchToNextWorkaroundAndTest() {
        if (busy) return
        val modes = TvConnectionMode.values().toList()
        val nextIdx = (modes.indexOf(cfg.connectionMode) + 1) % modes.size
        val nextMode = modes[nextIdx]

        // Если прошли все режимы по кругу — берём следующую подтверждённую стратегию
        var nextCmd = cfg.dpiCommand
        if (nextIdx == 0) {
            val okStrats = strategies.filter { it.videoStatus == 1 }.ifEmpty { strategies }
            val curStratIdx = okStrats.indexOfFirst { it.command == cfg.dpiCommand }
            nextCmd = okStrats[(curStratIdx + 1) % okStrats.size].command
        }

        saveConfig(cfg.copy(connectionMode = nextMode, dpiCommand = nextCmd), restartIfRunning = false)
        requestStartSelectedEngine()
        showBanner("⏭ Переключено на [${nextMode.shortTitle}] — проверьте видео в плеере!", "#FBBF24")
        Toast.makeText(this, nextMode.shortTitle, Toast.LENGTH_LONG).show()
    }

    private fun showEditSniDialog() {
        val items = (TvLiteStrategies.CANDIDATE_SNIS + listOf("✎ Ввести свой SNI")).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выбор фейкового SNI ({sni})")
            .setItems(items) { _, which ->
                if (which < TvLiteStrategies.CANDIDATE_SNIS.size) {
                    val chosen = TvLiteStrategies.CANDIDATE_SNIS[which]
                    applyNewSni(chosen)
                } else {
                    val et = EditText(this).apply { setText(cfg.dpiSni); setSingleLine(true) }
                    AlertDialog.Builder(this)
                        .setTitle("Свой SNI")
                        .setView(et)
                        .setPositiveButton("Сохранить") { _, _ ->
                            val v = et.text.toString().trim().ifEmpty { TvLiteStrategies.DEFAULT_SNI }
                            applyNewSni(v)
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun applyNewSni(newSni: String) {
        strategies = TvLiteStrategies.buildInitialList(this, newSni)
        TvLiteSettings.saveStrategies(this, strategies)
        saveConfig(cfg.copy(dpiSni = newSni), restartIfRunning = true)
        renderStrategySpinner(selectActive = true)
    }

    private fun showEditCommandDialog() {
        val et = EditText(this).apply {
            setText(cfg.dpiCommand)
            hint = "-d1 -s1+s -a1"
        }
        AlertDialog.Builder(this)
            .setTitle("Команда ByeDPI (ciadpi)")
            .setView(et)
            .setPositiveButton("Применить") { _, _ ->
                val cmd = et.text.toString().trim().ifEmpty { TvLiteStrategies.DEFAULT_YAOS_COMMAND }
                saveConfig(cfg.copy(dpiCommand = cmd), restartIfRunning = true)
                renderStrategySpinner(selectActive = true)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showPermissionsDialog() {
        val bat = TvLiteAntiKill.isBatteryIgnored(this)
        val ov = TvLiteAntiKill.isOverlayGranted(this)
        val vpn = TvLiteAntiKill.isVpnGranted(this)
        val items = arrayOf(
            "${if (bat) "✓" else "✖"} Без ограничений батареи (запрет выгрузки)",
            "${if (ov) "✓" else "✖"} Поверх других окон (автостарт в фоне)",
            "${if (vpn) "✓" else "✖"} Разрешение VPN",
            "⚙ Системные настройки приложения (Автозапуск / Память)"
        )
        AlertDialog.Builder(this)
            .setTitle("Права ТВ против выгрузки из памяти")
            .setItems(items) { _, which ->
                try {
                    @Suppress("DEPRECATION")
                    when (which) {
                        0 -> startActivityForResult(TvLiteAntiKill.buildBatteryIntent(this), REQ_PERM_SCREEN)
                        1 -> startActivityForResult(TvLiteAntiKill.buildOverlayIntent(this), REQ_PERM_SCREEN)
                        2 -> {
                            val prep = VpnService.prepare(this)
                            if (prep != null) startActivityForResult(prep, REQ_VPN_PERM)
                            else Toast.makeText(this, "VPN уже разрешён ✓", Toast.LENGTH_SHORT).show()
                        }
                        3 -> startActivityForResult(TvLiteAntiKill.buildAppDetailsIntent(this), REQ_PERM_SCREEN)
                    }
                } catch (e: Exception) {
                    try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(TvLiteAntiKill.buildAppDetailsIntent(this), REQ_PERM_SCREEN)
                    } catch (_: Exception) {
                        Toast.makeText(this, "Не удалось открыть настройки ТВ: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    companion object {
        private const val REQ_VPN_PERM = 1001
        private const val REQ_PERM_SCREEN = 1002
    }
}
