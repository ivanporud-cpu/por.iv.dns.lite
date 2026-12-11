package ru.muratoptimizer.byedpitvlite

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings
import ru.muratoptimizer.byedpitvlite.data.TvRoutingMode
import ru.muratoptimizer.byedpitvlite.data.TvSettingsSnapshot
import ru.muratoptimizer.byedpitvlite.data.TvStrategyCatalog
import ru.muratoptimizer.byedpitvlite.data.TvStrategyResult
import ru.muratoptimizer.byedpitvlite.prober.TvYoutubeVideoProber
import ru.muratoptimizer.byedpitvlite.services.TvLiteAntiKill
import ru.muratoptimizer.byedpitvlite.updater.TvGithubUpdater
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var tvAppTitle: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvPrivateDnsWarn: TextView
    private lateinit var btnDiagnostics: TextView
    private lateinit var btnAntiKillWizard: TextView
    private lateinit var btnCheckUpdates: TextView
    private lateinit var btnPower: TextView
    private lateinit var tvProxyHint: TextView
    private lateinit var btnRoutingMode: TextView
    private lateinit var btnAppList: TextView
    private lateinit var btnDnsServer: TextView
    private lateinit var btnFakeSni: TextView
    private lateinit var btnToggleIpv6: TextView
    private lateinit var btnToggleOverlayAnchor: TextView
    private lateinit var btnToggleAutoCloseGui: TextView
    private lateinit var btnToggleDropSack: TextView
    private lateinit var btnActiveCmd: TextView
    private lateinit var btnScanAll: TextView
    private lateinit var btnTestCurrentYtVideo: TextView
    private lateinit var btnBatchYtVideo: TextView
    private lateinit var btnImportGithub: TextView
    private lateinit var pbScan: ProgressBar
    private lateinit var tvScanStatus: TextView
    private lateinit var lvStrategies: ListView

    private var settings: TvSettingsSnapshot = TvSettingsSnapshot()
    private var results: List<TvStrategyResult> = emptyList()
    private var scanRunning = false
    private val cancelFlag = AtomicBoolean(false)
    private var isActivityVisible = false
    private var awaitingExternalResult = false
    private var pendingApk: File? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val autoCloseRunnable = Runnable {
        if (!isActivityVisible && !isFinishing && !isDestroyed &&
            settings.autoCloseGuiOnMinimize && !scanRunning && !awaitingExternalResult &&
            TvLiteAntiKill.getRunningServiceMode(this) != null
        ) {
            finish()
        }
    }

    private val statusPollRunnable = object : Runnable {
        override fun run() {
            if (isActivityVisible) {
                refreshLiveStatus()
                mainHandler.postDelayed(this, 1800L)
            }
        }
    }

    private val vpnPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            TvLiteAntiKill.startConfiguredService(this)
            mainHandler.postDelayed({ refreshLiveStatus() }, 500L)
        } else {
            Toast.makeText(this, "Разрешите VPN для запуска туннеля (или выберите режим SOCKS5 без VPN)", Toast.LENGTH_LONG).show()
        }
    }

    private val fileImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importStrategiesFromFile(uri)
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        pendingApk?.takeIf { it.exists() }?.let { apk ->
            val err = TvGithubUpdater.launchInstall(this, apk)
            if (err == null) pendingApk = null
        }
    }

    private val dnsPresets = listOf("1.1.1.1", "8.8.8.8", "77.88.8.8", "9.9.9.9")
    private val sniPresets = listOf("google.com", "www.iana.org", "vk.com", "rutube.ru", "ya.ru")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        settings = TvLiteSettings.load(this)
        loadOrBuildInitialStrategies()
        wireClicks()
        renderAll()
        btnPower.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        isActivityVisible = true
        awaitingExternalResult = false
        mainHandler.removeCallbacks(autoCloseRunnable)
        refreshLiveStatus()
        mainHandler.removeCallbacks(statusPollRunnable)
        mainHandler.postDelayed(statusPollRunnable, 1500L)
        updateAntiSleepLocks()
    }

    override fun onStop() {
        super.onStop()
        isActivityVisible = false
        mainHandler.removeCallbacks(statusPollRunnable)
        if (settings.autoCloseGuiOnMinimize && !scanRunning && !awaitingExternalResult &&
            TvLiteAntiKill.getRunningServiceMode(this) != null
        ) {
            mainHandler.removeCallbacks(autoCloseRunnable)
            mainHandler.postDelayed(autoCloseRunnable, 5_000L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        cancelFlag.set(true)
        releaseAntiSleepLocks()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        tvAppTitle = findViewById(R.id.tvAppTitle)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvPrivateDnsWarn = findViewById(R.id.tvPrivateDnsWarn)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        btnAntiKillWizard = findViewById(R.id.btnAntiKillWizard)
        btnCheckUpdates = findViewById(R.id.btnCheckUpdates)
        btnPower = findViewById(R.id.btnPower)
        tvProxyHint = findViewById(R.id.tvProxyHint)
        btnRoutingMode = findViewById(R.id.btnRoutingMode)
        btnAppList = findViewById(R.id.btnAppList)
        btnDnsServer = findViewById(R.id.btnDnsServer)
        btnFakeSni = findViewById(R.id.btnFakeSni)
        btnToggleIpv6 = findViewById(R.id.btnToggleIpv6)
        btnToggleOverlayAnchor = findViewById(R.id.btnToggleOverlayAnchor)
        btnToggleAutoCloseGui = findViewById(R.id.btnToggleAutoCloseGui)
        btnToggleDropSack = findViewById(R.id.btnToggleDropSack)
        btnActiveCmd = findViewById(R.id.btnActiveCmd)
        btnScanAll = findViewById(R.id.btnScanAll)
        btnTestCurrentYtVideo = findViewById(R.id.btnTestCurrentYtVideo)
        btnBatchYtVideo = findViewById(R.id.btnBatchYtVideo)
        btnImportGithub = findViewById(R.id.btnImportGithub)
        pbScan = findViewById(R.id.pbScan)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        lvStrategies = findViewById(R.id.lvStrategies)
    }

    private fun loadOrBuildInitialStrategies() {
        val saved = TvLiteSettings.loadResults(this)
        if (saved.isNotEmpty()) {
            results = saved
        } else {
            val all = TvStrategyCatalog.loadAllStrategies(this, settings.fakeSni)
            results = all.mapIndexed { idx, cmd -> TvStrategyResult(idx + 1, cmd) }
        }
    }

    private fun wireClicks() {
        btnPower.setOnClickListener { togglePower() }
        btnDiagnostics.setOnClickListener { runDiagnosticsDialog() }
        btnAntiKillWizard.setOnClickListener { showAntiKillAndTvGuideDialog() }
        btnCheckUpdates.setOnClickListener { showUpdateMenuDialog() }

        btnRoutingMode.setOnClickListener {
            val next = settings.routingMode.next()
            updateSettings(settings.copy(routingMode = next), restartIfRunning = true)
        }

        btnAppList.setOnClickListener { showAppPickerDialog() }

        btnDnsServer.setOnClickListener {
            val idx = (dnsPresets.indexOf(settings.dnsPrimary) + 1) % dnsPresets.size
            updateSettings(settings.copy(dnsPrimary = dnsPresets[idx]), restartIfRunning = true)
        }

        btnFakeSni.setOnClickListener {
            val idx = (sniPresets.indexOf(settings.fakeSni) + 1) % sniPresets.size
            updateSettings(settings.copy(fakeSni = sniPresets[idx]), restartIfRunning = true)
        }

        btnToggleIpv6.setOnClickListener {
            updateSettings(settings.copy(captureIpv6 = !settings.captureIpv6), restartIfRunning = true)
        }

        btnToggleOverlayAnchor.setOnClickListener {
            val next = !settings.overlayAnchorEnabled
            if (next && !TvLiteAntiKill.hasOverlayPermission(this)) {
                openOverlayPermissionSettings()
            }
            updateSettings(settings.copy(overlayAnchorEnabled = next), restartIfRunning = true)
        }

        btnToggleAutoCloseGui.setOnClickListener {
            updateSettings(settings.copy(autoCloseGuiOnMinimize = !settings.autoCloseGuiOnMinimize), restartIfRunning = false)
        }

        btnToggleDropSack.setOnClickListener {
            updateSettings(settings.copy(appendDropSackAndUdp = !settings.appendDropSackAndUdp), restartIfRunning = true)
        }

        btnActiveCmd.setOnClickListener { showEditStrategyDialog() }
        btnScanAll.setOnClickListener { onScanAllClicked() }
        btnTestCurrentYtVideo.setOnClickListener { onTestCurrentVideoClicked() }
        btnBatchYtVideo.setOnClickListener { onBatchVideoClicked() }
        btnImportGithub.setOnClickListener { showGithubAndFileImportMenu() }

        lvStrategies.setOnItemClickListener { _, _, position, _ ->
            val picked = results.getOrNull(position) ?: return@setOnItemClickListener
            updateSettings(settings.copy(dpiCommand = picked.command), restartIfRunning = true)
            Toast.makeText(this, "✓ Применена стратегия №${position + 1}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSettings(next: TvSettingsSnapshot, restartIfRunning: Boolean) {
        settings = next
        TvLiteSettings.save(this, next)
        renderAll()
        if (restartIfRunning && TvLiteAntiKill.getRunningServiceMode(this) != null) {
            TvLiteAntiKill.stopAllServices(this)
            mainHandler.postDelayed({ startBypassWithPermCheck() }, 450L)
        }
    }

    private fun togglePower() {
        val runningMode = TvLiteAntiKill.getRunningServiceMode(this)
        if (runningMode != null) {
            TvLiteAntiKill.stopAllServices(this)
            mainHandler.postDelayed({ refreshLiveStatus() }, 400L)
            Toast.makeText(this, "Обход остановлен", Toast.LENGTH_SHORT).show()
        } else {
            startBypassWithPermCheck()
        }
    }

    private fun startBypassWithPermCheck() {
        if (settings.routingMode == TvRoutingMode.SOCKS5_ONLY) {
            TvLiteAntiKill.startConfiguredService(this)
            mainHandler.postDelayed({ refreshLiveStatus() }, 500L)
            Toast.makeText(this, "✓ SOCKS5 запущен на 127.0.0.1:1080 (укажите в SmartTube)", Toast.LENGTH_LONG).show()
            return
        }
        val prep = try { VpnService.prepare(this) } catch (_: Exception) { null }
        if (prep != null) {
            awaitingExternalResult = true
            vpnPermLauncher.launch(prep)
        } else {
            TvLiteAntiKill.startConfiguredService(this)
            mainHandler.postDelayed({ refreshLiveStatus() }, 500L)
            Toast.makeText(this, "✓ Запускаю ${settings.routingMode.label}…", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderAll() {
        tvAppTitle.text = "ByeDPI TV Lite v${BuildConfig.VERSION_NAME}"
        btnRoutingMode.text = "Режим: ${settings.routingMode.label}"
        btnAppList.text = "📺 Приложения (${settings.selectedApps.size} выбрано + авто SmartTube/YT)"
        btnDnsServer.text = "DNS: ${settings.dnsPrimary}"
        btnFakeSni.text = "SNI: ${settings.fakeSni}"
        btnToggleIpv6.text = "Захват IPv6 в туннель (нет утечек): ${if (settings.captureIpv6) "ВКЛ" else "ВЫКЛ"}"
        btnToggleOverlayAnchor.text = "Якорь поверх окон (Антикилл YaOS): ${if (settings.overlayAnchorEnabled) "ВКЛ" else "ВЫКЛ"}"
        btnToggleAutoCloseGui.text = "Выгружать GUI через 5с (ОЗУ): ${if (settings.autoCloseGuiOnMinimize) "ВКЛ" else "ВЫКЛ"}"
        btnToggleDropSack.text = "Усиление ByeByeDPI (-a1 UDP/QUIC): ${if (settings.appendDropSackAndUdp) "ВКЛ" else "ВЫКЛ"}"
        btnActiveCmd.text = "Активная: ${settings.dpiCommand}"

        val totalStrats = TvStrategyCatalog.loadAllStrategies(this, settings.fakeSni).size
        if (!scanRunning) {
            btnScanAll.text = "▶ Подбор всех ($totalStrats)"
        }
        val impLabel = TvLiteSettings.getImportedSourceLabel(this)
        btnImportGithub.text = if (impLabel.isNotBlank()) "📥 $impLabel" else "📥 GitHub / Файл"

        lvStrategies.adapter = StrategyAdapter()
        refreshLiveStatus()
    }

    private fun refreshLiveStatus() {
        val runningMode = TvLiteAntiKill.getRunningServiceMode(this)
        if (runningMode != null) {
            tvStatusBadge.text = "● РАБОТАЕТ (${runningMode.label})"
            tvStatusBadge.setTextColor(Color.parseColor("#34D399"))
            btnPower.text = "■ ОСТАНОВИТЬ ОБХОД"
            btnPower.setBackgroundResource(R.drawable.bg_tv_power_on)
            tvProxyHint.text = "SOCKS5: 127.0.0.1:1080 · IPv6=${if (settings.captureIpv6) "захвачен" else "выкл"} · Антикилл активен"
        } else {
            tvStatusBadge.text = "● ОТКЛЮЧЕНО"
            tvStatusBadge.setTextColor(Color.parseColor("#94A3B8"))
            btnPower.text = "▶ ВКЛЮЧИТЬ ОБХОД"
            btnPower.setBackgroundResource(R.drawable.bg_tv_power_off)
            tvProxyHint.text = "Нажмите OK на кнопке выше · SmartTube прокси: 127.0.0.1:1080"
        }

        val privDns = TvLiteAntiKill.getPrivateDnsHost(this)
        tvPrivateDnsWarn.text = if (!privDns.isNullOrBlank()) {
            "⚠ Включён Private DNS ($privDns) — отключите в настройках ТВ!"
        } else ""
    }

    // ==================== ПОДБОР СТРАТЕГИЙ И ТЕСТ ВИДЕО YOUTUBE ====================

    private fun onScanAllClicked() {
        if (scanRunning) {
            cancelFlag.set(true)
            tvScanStatus.text = "Останавливаю подбор…"
            return
        }
        val strats = TvStrategyCatalog.loadAllStrategies(this, settings.fakeSni)
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Перебрать все ${strats.size} стратегий заново?")
            .setMessage("Текущие результаты обновятся. ТВ не будет засыпать во время подбора.\n\nЗапустить?")
            .setPositiveButton("Запустить") { _, _ -> startScanAllConfirmed(strats) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startScanAllConfirmed(strats: List<String>) {
        scanRunning = true
        cancelFlag.set(false)
        updateAntiSleepLocks()
        btnScanAll.text = "■ Остановить"
        pbScan.progress = 0

        val sni = settings.fakeSni
        val enhance = settings.appendDropSackAndUdp

        uiScope.launch {
            val sorted = withContext(Dispatchers.IO) {
                TvYoutubeVideoProber.scanAllStrategies(
                    context = this@MainActivity,
                    strategies = strats,
                    sni = sni,
                    enhanceByeByeDpi = enhance,
                    cancelFlag = cancelFlag,
                    onProgress = { done, total, msg, partial ->
                        runOnUiThread {
                            pbScan.progress = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
                            tvScanStatus.text = msg
                            if (partial.isNotEmpty() && (done % 4 == 0 || done == total)) {
                                results = TvStrategyCatalog.sortResults(partial)
                                lvStrategies.adapter = StrategyAdapter()
                            }
                        }
                    }
                )
            }
            scanRunning = false
            updateAntiSleepLocks()
            pbScan.progress = 100
            results = sorted
            TvLiteSettings.saveResults(this@MainActivity, sorted)
            val best = sorted.firstOrNull { it.passedCount > 0 }
            if (best != null) {
                updateSettings(settings.copy(dpiCommand = best.command), restartIfRunning = true)
                tvScanStatus.text = "✓ Готово! Лучшая применена (${best.passedCount}/${best.totalCount}, ${best.avgPingMs} мс). Теперь нажмите «🎬 Тест видео»."
            } else {
                renderAll()
                tvScanStatus.text = "Завершено. Попробуйте загрузить свежие стратегии с GitHub (кнопка «📥 GitHub / Файл»)."
            }
        }
    }

    private fun onTestCurrentVideoClicked() {
        if (scanRunning) {
            cancelFlag.set(true)
            tvScanStatus.text = "Останавливаю тест видео…"
            return
        }
        scanRunning = true
        cancelFlag.set(false)
        updateAntiSleepLocks()
        btnTestCurrentYtVideo.text = "■ Стоп"
        pbScan.progress = 20

        val cmd = settings.dpiCommand
        val sni = settings.fakeSni
        val enhance = settings.appendDropSackAndUdp

        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                TvYoutubeVideoProber.testSingleStrategyFull(
                    context = this@MainActivity,
                    index = 1,
                    command = cmd,
                    sni = sni,
                    enhanceByeByeDpi = enhance,
                    cancelFlag = cancelFlag,
                    onStatus = { st -> runOnUiThread { tvScanStatus.text = st } }
                )
            }
            scanRunning = false
            updateAntiSleepLocks()
            btnTestCurrentYtVideo.text = "🎬 Тест видео (тек.)"
            pbScan.progress = 100

            val updated = results.toMutableList()
            val pos = updated.indexOfFirst { it.command == cmd }
            if (pos >= 0) updated[pos] = res.copy(index = updated[pos].index) else updated.add(0, res)
            results = TvStrategyCatalog.sortResults(updated)
            TvLiteSettings.saveResults(this@MainActivity, results)
            renderAll()

            val verdict = if (res.ytVideoStatus == 1) {
                "✓ ВИДЕО YOUTUBE ГРУЗИТСЯ! ${res.ytVideoDetail}"
            } else {
                "✖ Видео не прошло: ${res.ytVideoDetail} (сайты ${res.passedCount}/${res.totalCount})"
            }
            tvScanStatus.text = verdict
            Toast.makeText(this@MainActivity, verdict, Toast.LENGTH_LONG).show()
        }
    }

    private fun onBatchVideoClicked() {
        if (scanRunning) {
            cancelFlag.set(true)
            tvScanStatus.text = "Останавливаю проверку видео…"
            return
        }
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Проверить видео YouTube по списку?")
            .setMessage("Будет проверена реальная загрузка видео 256 КБ для топ-35 стратегий. Первая рабочая применится автоматически.\n\nЗапустить?")
            .setPositiveButton("Запустить") { _, _ -> startBatchVideoConfirmed() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startBatchVideoConfirmed() {
        scanRunning = true
        cancelFlag.set(false)
        updateAntiSleepLocks()
        btnBatchYtVideo.text = "■ Стоп видео"
        pbScan.progress = 0

        val snap = results.toList()
        val sni = settings.fakeSni
        val enhance = settings.appendDropSackAndUdp

        uiScope.launch {
            val sorted = withContext(Dispatchers.IO) {
                TvYoutubeVideoProber.verifyListForYoutubeVideo(
                    context = this@MainActivity,
                    list = snap,
                    sni = sni,
                    enhanceByeByeDpi = enhance,
                    cancelFlag = cancelFlag,
                    maxToCheck = 35,
                    onProgress = { done, total, updated, status ->
                        runOnUiThread {
                            pbScan.progress = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
                            tvScanStatus.text = status
                            results = updated
                            lvStrategies.adapter = StrategyAdapter()
                        }
                    }
                )
            }
            scanRunning = false
            updateAntiSleepLocks()
            btnBatchYtVideo.text = "🎬 Видео YouTube (список)"
            pbScan.progress = 100
            results = sorted
            TvLiteSettings.saveResults(this@MainActivity, sorted)

            val bestVideo = sorted.firstOrNull { it.ytVideoStatus == 1 }
            if (bestVideo != null) {
                updateSettings(settings.copy(dpiCommand = bestVideo.command), restartIfRunning = true)
                tvScanStatus.text = "✓ Применена рабочая YouTube-стратегия: ${bestVideo.ytVideoDetail}"
                Toast.makeText(this@MainActivity, "✓ Видео YouTube подтверждено (${bestVideo.ytVideoSpeedKbps} КБ/с)!", Toast.LENGTH_LONG).show()
            } else {
                renderAll()
                tvScanStatus.text = "✖ Ни одна из 35 стратегий не прошла тест 256 КБ. Скачайте свежие с GitHub."
            }
        }
    }

    // ==================== ЗАГРУЗКА СТРАТЕГИЙ С GITHUB И ИЗ ФАЙЛА ====================

    private fun showGithubAndFileImportMenu() {
        if (scanRunning) return
        val items = arrayOf(
            "🌐 GitHub: Все источники сразу (YouTube приоритет)",
            "🌐 GitHub: romanvht/ByeByeDPI (официальный)",
            "🌐 GitHub: EwenLoy/ByeByeDPI-x-tg (свежие РФ)",
            "🌐 GitHub: zhoel-sherk/blockcheckS (ТСПУ)",
            "🔗 Своя ссылка GitHub / raw URL",
            "📂 Выбрать файл (.txt / .list) с ТВ/флешки",
            "♻ Сбросить на встроенные (60)"
        )
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Загрузка свежих стратегий (приоритет YouTube)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> downloadGithubStrategies(TvStrategyCatalog.GITHUB_SOURCES, null)
                    1 -> downloadGithubStrategies(listOf(TvStrategyCatalog.GITHUB_SOURCES[0]), null)
                    2 -> downloadGithubStrategies(listOf(TvStrategyCatalog.GITHUB_SOURCES[1]), null)
                    3 -> downloadGithubStrategies(listOf(TvStrategyCatalog.GITHUB_SOURCES[2]), null)
                    4 -> showCustomUrlImportDialog()
                    5 -> {
                        awaitingExternalResult = true
                        try {
                            fileImportLauncher.launch(arrayOf("text/*", "*/*"))
                        } catch (_: Exception) {
                            awaitingExternalResult = false
                            Toast.makeText(this, "На ТВ нет системного выбора файлов — используйте GitHub выше", Toast.LENGTH_LONG).show()
                        }
                    }
                    6 -> {
                        TvLiteSettings.clearImportedStrategies(this)
                        rebuildListAfterImport("Сброшено на встроенные 60 стратегий")
                    }
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showCustomUrlImportDialog() {
        val et = EditText(this).apply {
            hint = "https://github.com/.../blob/.../strategies.list"
            setSingleLine(true)
        }
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Ссылка GitHub / raw")
            .setView(et)
            .setPositiveButton("Скачать") { _, _ ->
                val u = et.text.toString().trim()
                if (u.startsWith("http")) downloadGithubStrategies(emptyList(), u)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun downloadGithubStrategies(sources: List<TvStrategyCatalog.GithubStrategySource>, customUrl: String?) {
        pbScan.progress = 35
        tvScanStatus.text = "🌐 Загружаю свежие стратегии с GitHub…"
        uiScope.launch {
            val out = withContext(Dispatchers.IO) {
                TvYoutubeVideoProber.downloadStrategiesFromGithub(this@MainActivity, sources, customUrl)
            }
            pbScan.progress = 100
            if (!out.ok) {
                tvScanStatus.text = "✖ ${out.error}"
                Toast.makeText(this@MainActivity, out.error, Toast.LENGTH_LONG).show()
                return@launch
            }
            TvLiteSettings.saveImportedStrategies(this@MainActivity, out.strategies, replaceBuiltin = false, label = out.label)
            rebuildListAfterImport("✓ Загружено ${out.strategies.size} стратегий (${out.label}) с приоритетом YouTube")
        }
    }

    private fun importStrategiesFromFile(uri: Uri) {
        uiScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    TvStrategyCatalog.prioritizeForYoutube(TvStrategyCatalog.parseStrategiesText(raw))
                } catch (_: Exception) {
                    emptyList()
                }
            }
            if (parsed.isEmpty()) {
                Toast.makeText(this@MainActivity, "В файле не найдено валидных команд ByeDPI", Toast.LENGTH_LONG).show()
                return@launch
            }
            TvLiteSettings.saveImportedStrategies(this@MainActivity, parsed, replaceBuiltin = false, label = "Файл (${parsed.size})")
            rebuildListAfterImport("✓ Из файла добавлено ${parsed.size} стратегий (приоритет YouTube)")
        }
    }

    private fun rebuildListAfterImport(msg: String) {
        val all = TvStrategyCatalog.loadAllStrategies(this, settings.fakeSni)
        val byCmd = results.associateBy { it.command }
        results = all.mapIndexed { idx, cmd ->
            byCmd[cmd]?.copy(index = idx + 1) ?: TvStrategyResult(idx + 1, cmd)
        }
        TvLiteSettings.saveResults(this, results)
        tvScanStatus.text = msg
        renderAll()
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    // ==================== ПРАВА, АНТИКИЛЛ, ПРИЛОЖЕНИЯ И ОБНОВЛЕНИЯ ====================

    private fun runDiagnosticsDialog() {
        if (scanRunning) return
        tvScanStatus.text = "🩺 Запускаю диагностику сети и движка ByeDPI (4 сек)…"
        pbScan.progress = 40
        val sni = settings.fakeSni
        uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                TvYoutubeVideoProber.runTvNetworkDiagnostics(this@MainActivity, sni)
            }
            pbScan.progress = 100
            tvScanStatus.text = "🩺 Диагностика завершена"
            AlertDialog.Builder(this@MainActivity, R.style.TvDarkDialog)
                .setTitle("🩺 Диагностика ТВ")
                .setMessage(report)
                .setPositiveButton("Понятно", null)
                .show()
        }
    }

    private fun showAntiKillAndTvGuideDialog() {
        val battOk = if (TvLiteAntiKill.isBatteryUnrestricted(this)) "✓ Без ограничений" else "✖ ОГРАНИЧЕНО (включите!)"
        val ovOk = if (TvLiteAntiKill.hasOverlayPermission(this)) "✓ Разрешено" else "✖ НЕ РАЗРЕШЕНО (нужно для YaOS!)"
        val dnsHost = TvLiteAntiKill.getPrivateDnsHost(this)
        val dnsOk = if (dnsHost.isNullOrBlank()) "✓ Выключен (отлично)" else "⚠ ВКЛЮЧЁН ($dnsHost) — мешает!"

        val items = arrayOf(
            "1. Батарея / Фон: $battOk",
            "2. Поверх других окон (Антикилл YaOS): $ovOk",
            "3. Частный DNS (Private DNS): $dnsOk",
            "4. Настройки VPN (включить Постоянный VPN)",
            "5. Чек-лист «Для разработчиков» и SmartTube на ТВ"
        )
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("🛡 Права ТВ и защита от выгрузки")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openBatterySettings()
                    1 -> openOverlayPermissionSettings()
                    2 -> openWirelessSettings()
                    3 -> openVpnSettings()
                    4 -> showDeveloperAndSmartTubeChecklist()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showDeveloperAndSmartTubeChecklist() {
        val msg = """
            1. В «Настройки -> Для разработчиков» на ТВ:
            • «Лимит фоновых процессов» = Стандартное ограничение (НЕ ставьте «Без фоновых»!)
            • «Вытеснять фоновые приложения» / «Не сохранять действия» = ВЫКЛ.
            
            2. В «Настройки -> Сеть -> Частный DNS»:
            • Переведите в ВЫКЛ (иначе ТВ обходит VPN DNS).
            
            3. В SmartTube (если YouTube всё равно тормозит):
            • Настройки -> Видео -> Отключить IPv6.
            • Настройки -> Общие -> Интернет -> Отключить Cronet/QUIC (оставить OkHttp/TCP).
            • Либо переключите TV Lite в режим «SOCKS5 без VPN» и пропишите в SmartTube прокси: SOCKS5 127.0.0.1:1080!
        """.trimIndent()
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Чек-лист для Яндекс ТВ / Android TV")
            .setMessage(msg)
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun openBatterySettings() {
        awaitingExternalResult = true
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {
                Toast.makeText(this, "Откройте Настройки -> Приложения -> ByeDPI TV Lite -> Батарея", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openOverlayPermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        awaitingExternalResult = true
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            Toast.makeText(this, "На этом ТВ выдайте право через ADB: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow", Toast.LENGTH_LONG).show()
        }
    }

    private fun openWirelessSettings() {
        awaitingExternalResult = true
        try { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun openVpnSettings() {
        awaitingExternalResult = true
        try { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun showAppPickerDialog() {
        val pm = packageManager
        val installed = pm.getInstalledApplications(0)
            .filter { it.packageName != packageName }
            .sortedBy { pm.getApplicationLabel(it).toString().lowercase() }
        val labels = installed.map { "${pm.getApplicationLabel(it)} (${it.packageName})" }.toTypedArray()
        val pkgs = installed.map { it.packageName }
        val checked = BooleanArray(pkgs.size) { settings.selectedApps.contains(pkgs[it]) }
        val chosen = HashSet(settings.selectedApps)

        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Выбор приложений (${settings.routingMode.label})")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) chosen.add(pkgs[which]) else chosen.remove(pkgs[which])
            }
            .setPositiveButton("Сохранить") { _, _ ->
                updateSettings(settings.copy(selectedApps = chosen), restartIfRunning = true)
            }
            .setNeutralButton("Очистить") { _, _ ->
                updateSettings(settings.copy(selectedApps = emptySet()), restartIfRunning = true)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showEditStrategyDialog() {
        val et = EditText(this).apply {
            setText(settings.dpiCommand)
            setSingleLine(false)
        }
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Команда ByeDPI (ciadpi)")
            .setView(et)
            .setPositiveButton("Применить") { _, _ ->
                val cmd = et.text.toString().trim().ifEmpty { TvStrategyCatalog.DEFAULT_STRATEGY }
                updateSettings(settings.copy(dpiCommand = cmd), restartIfRunning = true)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showUpdateMenuDialog() {
        val repoLabel = settings.githubRepo.ifBlank { "не задан" }
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("Обновления TV Lite · v${BuildConfig.VERSION_NAME}")
            .setItems(arrayOf("🔄 Проверить и установить сейчас", "⚙ Указать GitHub-репозиторий ($repoLabel)")) { _, which ->
                if (which == 0) {
                    if (settings.githubRepo.isBlank()) showEditRepoDialog(checkAfter = true)
                    else runUpdateCheck()
                } else {
                    showEditRepoDialog(checkAfter = false)
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showEditRepoDialog(checkAfter: Boolean) {
        val et = EditText(this).apply {
            setText(settings.githubRepo)
            hint = "ivanporud-cpu/tv-lite-repo"
            setSingleLine(true)
        }
        AlertDialog.Builder(this, R.style.TvDarkDialog)
            .setTitle("GitHub-репозиторий для обновлений")
            .setView(et)
            .setPositiveButton("Сохранить") { _, _ ->
                val norm = TvGithubUpdater.normalizeRepo(et.text.toString())
                updateSettings(settings.copy(githubRepo = norm), restartIfRunning = false)
                if (norm.isNotEmpty() && checkAfter) runUpdateCheck()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun runUpdateCheck() {
        tvScanStatus.text = "🔄 Проверяю обновления на GitHub…"
        val repo = settings.githubRepo
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                TvGithubUpdater.checkLatest(repo, BuildConfig.VERSION_NAME)
            }
            if (!res.ok) {
                tvScanStatus.text = "✖ Обновление: ${res.error}"
                Toast.makeText(this@MainActivity, res.error, Toast.LENGTH_LONG).show()
                return@launch
            }
            val rel = res.release
            if (res.hasUpdate && rel != null && rel.apkUrl.isNotBlank()) {
                tvScanStatus.text = "Скачиваю обновление ${rel.tagName}…"
                val (apk, err) = withContext(Dispatchers.IO) {
                    TvGithubUpdater.downloadApk(this@MainActivity, rel.apkUrl) { pct ->
                        runOnUiThread { pbScan.progress = pct; tvScanStatus.text = "Скачивание ${rel.tagName}: $pct%" }
                    }
                }
                if (apk == null) {
                    tvScanStatus.text = "✖ Ошибка скачивания: $err"
                    return@launch
                }
                awaitingExternalResult = true
                val launchErr = TvGithubUpdater.launchInstall(this@MainActivity, apk)
                if (launchErr == "NEEDS_PERMISSION" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pendingApk = apk
                    unknownSourcesLauncher.launch(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                    )
                } else if (launchErr != null) {
                    Toast.makeText(this@MainActivity, launchErr, Toast.LENGTH_LONG).show()
                }
            } else {
                val msg = "✓ Установлена актуальная версия v${BuildConfig.VERSION_NAME}"
                tvScanStatus.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ==================== АНТИСОН НА ВРЕМЯ ПОДБОРА ====================

    private fun updateAntiSleepLocks() {
        if (scanRunning) {
            mainHandler.removeCallbacks(autoCloseRunnable)
            try { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
            try {
                if (wakeLock == null) {
                    val pm = getSystemService(PowerManager::class.java)
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TvLite:ScanWake")?.apply { setReferenceCounted(false) }
                }
                if (wakeLock?.isHeld != true) wakeLock?.acquire(15L * 60L * 1000L)
            } catch (_: Exception) {}
            try {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(WifiManager::class.java)
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    wifiLock = wm?.createWifiLock(mode, "TvLite:ScanWifi")?.apply { setReferenceCounted(false) }
                }
                if (wifiLock?.isHeld != true) wifiLock?.acquire()
            } catch (_: Exception) {}
        } else {
            try { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
            releaseAntiSleepLocks()
        }
    }

    private fun releaseAntiSleepLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    // ==================== АДАПТЕР СПИСКА СТРАТЕГИЙ ====================

    private inner class StrategyAdapter : BaseAdapter() {
        override fun getCount(): Int = results.size
        override fun getItem(position: Int): Any = results[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity).inflate(R.layout.item_strategy_tv, parent, false)
            val item = results[position]
            val tvRank = view.findViewById<TextView>(R.id.tvItemRank)
            val tvBadge = view.findViewById<TextView>(R.id.tvItemBadge)
            val tvCmd = view.findViewById<TextView>(R.id.tvItemCmd)

            val isActive = item.command == settings.dpiCommand
            tvRank.text = if (isActive) "★ ${position + 1}." else "${position + 1}."
            tvRank.setTextColor(Color.parseColor(if (isActive) "#34D399" else "#38BDF8"))

            when {
                item.ytVideoStatus == 1 -> {
                    tvBadge.text = "🎬 ВИДЕО OK · ${item.ytVideoSpeedKbps} КБ/с · сайты ${item.passedCount}/${item.totalCount}"
                    tvBadge.setTextColor(Color.parseColor("#34D399"))
                }
                item.ytVideoStatus == -1 -> {
                    tvBadge.text = "✖ ${item.ytVideoDetail.ifBlank { "видео не грузится" }}"
                    tvBadge.setTextColor(Color.parseColor("#F87171"))
                }
                item.totalCount > 0 && item.passedCount > 0 -> {
                    tvBadge.text = "✓ ${item.passedCount}/${item.totalCount} · ${item.avgPingMs} мс"
                    tvBadge.setTextColor(Color.parseColor("#38BDF8"))
                }
                item.totalCount > 0 -> {
                    val reason = if (item.ytVideoDetail.isNotBlank()) " · ${item.ytVideoDetail}" else ""
                    tvBadge.text = "✖ 0/${item.totalCount}$reason"
                    tvBadge.setTextColor(Color.parseColor("#F87171"))
                }
                else -> {
                    tvBadge.text = if (isActive) "АКТИВНА · нажмите «🎬 Тест видео»" else "не проверена"
                    tvBadge.setTextColor(Color.parseColor("#94A3B8"))
                }
            }

            tvCmd.text = item.command
            return view
        }
    }
}
