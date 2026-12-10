package ru.muratoptimizer.smartdns.tvlite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ru.muratoptimizer.smartdns.DiagLogger
import ru.muratoptimizer.smartdns.R
import ru.muratoptimizer.smartdns.dpi.DpiNativeClient
import ru.muratoptimizer.smartdns.dpi.DpiNativeService
import ru.muratoptimizer.smartdns.dpi.DpiProtocol
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TvLiteVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var miniDns: TvLiteMiniDns? = null
    private var dpiClient: DpiNativeClient? = null
    private var watchdog: ScheduledExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val running = AtomicBoolean(false)
    private val genCounter = AtomicInteger(0)
    private val restartCounter = AtomicInteger(0)
    private val respawning = AtomicBoolean(false)

    @Volatile
    private var currentConfig: TvLiteConfig = TvLiteConfig()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TvLiteSettings.setDesiredRunning(this, false)
                TvLiteAntiKill.cancelKeepAlive(this)
                stopEngine(stopSelf = true)
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                val cfg = TvLiteSettings.load(this)
                currentConfig = cfg
                if (cfg.connectionMode.isSocksOnly) {
                    stopEngine(stopSelf = true)
                    TvLiteProxyService.startService(this)
                    return START_NOT_STICKY
                }
                if (running.get()) {
                    stopEngine(stopSelf = false)
                    startEngine(cfg)
                }
                return START_STICKY
            }
            else -> {
                val cfg = TvLiteSettings.load(this)
                currentConfig = cfg
                if (cfg.connectionMode.isSocksOnly) {
                    stopEngine(stopSelf = true)
                    TvLiteProxyService.startService(this)
                    return START_NOT_STICKY
                }
                TvLiteProxyService.stopServiceOnly(this)
                TvLiteSettings.setDesiredRunning(this, true)
                stopEngine(stopSelf = false)
                startEngine(cfg)
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val cfg = TvLiteSettings.load(this)
        if (cfg.antiKillEnabled && cfg.desiredRunning) {
            DiagLogger.w("ANTIKILL", "onTaskRemoved — ставлю мгновенный авто-перезапуск VPN")
            TvLiteAntiKill.scheduleImmediateRevive(this, delayMs = 1500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        DiagLogger.w("VPN", "Система отозвала VPN (onRevoke)")
        stopEngine(stopSelf = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopEngine(stopSelf = false)
        super.onDestroy()
    }

    private fun startEngine(cfg: TvLiteConfig) {
        val gen = genCounter.incrementAndGet()
        startForegroundSafe(cfg)
        acquireAntiKillLocks(cfg)
        if (cfg.antiKillEnabled) {
            TvLiteAntiKill.scheduleKeepAlive(this)
        }

        val mode = cfg.connectionMode
        val builder = Builder()
            .setSession("ByeDPI TV Lite")
            .setMtu(mode.mtu.coerceIn(1280, 9000))
            .addAddress(VIRTUAL_IP, 32)
            .addRoute("0.0.0.0", 0)

        if (mode.useMiniDns) {
            builder.addDnsServer(VIRTUAL_DNS_1)
            builder.addDnsServer(VIRTUAL_DNS_2)
        } else {
            builder.addDnsServer(cfg.dnsPreset.primaryIp)
            builder.addDnsServer(cfg.dnsPreset.secondaryIp)
        }

        if (mode.addIpv6BlackholeRoute) {
            try {
                builder.addAddress("fd00:2:fd00::1", 128)
                builder.addRoute("::", 0)
            } catch (e: Exception) {
                DiagLogger.w("VPN", "IPv6 ::/0 не поддержан ядром ТВ: ${e.message}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try { builder.setMetered(false) } catch (_: Exception) {}
        }

        applyRoutingPackages(builder, mode)

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            DiagLogger.e("VPN", "builder.establish() ошибка (${mode.code}): ${e.message}")
            null
        }
        if (pfd == null) {
            TvLiteBus.update {
                it.copy(
                    running = false,
                    mode = mode,
                    statusLine = "Ошибка VPN (${mode.shortTitle})",
                    lastError = "Прошивка ТВ не дала поднять TUN (${mode.code})"
                )
            }
            stopEngine(stopSelf = true)
            return
        }

        var dnsRedirectPort = 0
        if (mode.useMiniDns) {
            val dns = TvLiteMiniDns(
                port = DpiProtocol.LOCAL_SMARTDNS_PORT,
                primaryDns = cfg.dnsPreset.primaryIp,
                secondaryDns = cfg.dnsPreset.secondaryIp,
                blockAaaa = mode.blockAaaaDns,
                protectDatagram = { dg -> protect(dg) }
            )
            if (dns.start()) {
                miniDns = dns
                dnsRedirectPort = DpiProtocol.LOCAL_SMARTDNS_PORT
            } else {
                DiagLogger.w("VPN", "MiniDNS :1053 не стартовал — продолжаю с прямым DNS")
            }
        }

        tunInterface = pfd
        running.set(true)

        TvLiteBus.update {
            it.copy(
                running = true,
                mode = mode,
                activeCommand = cfg.dpiCommand,
                statusLine = "Запуск ByeDPI (${mode.shortTitle})…",
                lastError = "",
                startedAtMs = System.currentTimeMillis()
            )
        }

        launchNativeProcess(cfg, pfd, dnsRedirectPort, gen)
        startNativeWatchdog(gen, dnsRedirectPort)
    }

    private fun applyRoutingPackages(builder: Builder, mode: TvConnectionMode) {
        if (mode.onlyYoutubeApps) {
            var added = 0
            for (pkg in TvLiteStrategies.KNOWN_YT_PACKAGES) {
                if (pkg == packageName) continue
                try {
                    packageManager.getPackageInfo(pkg, 0)
                    builder.addAllowedApplication(pkg)
                    added++
                } catch (_: Exception) {
                }
            }
            if (added > 0) {
                DiagLogger.i("VPN", "Split-Tunnel: в VPN добавлено $added YouTube/SmartTube прил.")
                return
            }
            DiagLogger.w("VPN", "YouTube/SmartTube не найдены для Split — пускаю весь трафик")
        }
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }
    }

    private fun launchNativeProcess(
        cfg: TvLiteConfig,
        pfd: ParcelFileDescriptor,
        dnsRedirectPort: Int,
        gen: Int
    ) {
        val argv = TvLiteStrategies.buildByeDpiArgv(
            command = cfg.dpiCommand,
            host = DpiProtocol.VPN_PROXY_HOST,
            port = DpiProtocol.VPN_PROXY_PORT,
            sni = cfg.dpiSni
        )
        val client = DpiNativeClient(this, DpiNativeService::class.java, ":native")
        client.onUnexpectedExit = { err ->
            if (running.get() && genCounter.get() == gen) {
                DiagLogger.w("ANTIKILL", "Процесс :native выгружен ТВ ($err) — перезапускаю!")
                respawnNativeIfAlive(gen, dnsRedirectPort)
            }
        }
        dpiClient = client

        thread(name = "LiteVpnStarter", isDaemon = true) {
            val dupFd = try {
                ParcelFileDescriptor.dup(pfd.fileDescriptor)
            } catch (e: Exception) {
                DiagLogger.e("VPN", "dup fd error: ${e.message}")
                null
            }
            if (dupFd == null) {
                if (running.get() && genCounter.get() == gen) {
                    TvLiteBus.update { it.copy(running = false, lastError = "Ошибка dup TUN fd") }
                    stopEngine(stopSelf = true)
                }
                return@thread
            }

            val (ok, err) = client.startBlocking(
                args = argv,
                host = DpiProtocol.VPN_PROXY_HOST,
                port = DpiProtocol.VPN_PROXY_PORT,
                dnsRedirectPort = dnsRedirectPort,
                blockQuic = cfg.connectionMode.blockQuic,
                tgRelayPort = 0,
                tunFd = dupFd,
                mtu = cfg.connectionMode.mtu,
                timeoutMs = 9_000L
            )
            try { dupFd.close() } catch (_: Exception) {}

            if (genCounter.get() != gen || !running.get()) return@thread
            if (!ok) {
                DiagLogger.e("VPN", "Ошибка старта ByeDPI: $err")
                TvLiteBus.update {
                    it.copy(
                        running = false,
                        statusLine = "Сбой ByeDPI",
                        lastError = err
                    )
                }
                stopEngine(stopSelf = true)
                return@thread
            }

            DiagLogger.i("VPN", "✓ Активен [${cfg.connectionMode.shortTitle}] cmd=${cfg.dpiCommand}")
            TvLiteBus.update {
                it.copy(
                    running = true,
                    mode = cfg.connectionMode,
                    activeCommand = cfg.dpiCommand,
                    statusLine = "● Работает · ${cfg.connectionMode.shortTitle}",
                    lastError = "",
                    nativeRestarts = restartCounter.get()
                )
            }
            updateNotification(cfg)
        }
    }

    private fun startNativeWatchdog(gen: Int, dnsRedirectPort: Int) {
        try { watchdog?.shutdownNow() } catch (_: Exception) {}
        val sched = Executors.newSingleThreadScheduledExecutor()
        watchdog = sched
        sched.scheduleWithFixedDelay({
            if (!running.get() || genCounter.get() != gen) return@scheduleWithFixedDelay
            if (!currentConfig.antiKillEnabled) return@scheduleWithFixedDelay
            if (!TvLiteVideoProber.isTcpPortOpen(DpiProtocol.VPN_PROXY_HOST, DpiProtocol.VPN_PROXY_PORT, 700)) {
                DiagLogger.w("ANTIKILL", "Порт 1080 не отвечает — авто-возрождение :native")
                respawnNativeIfAlive(gen, dnsRedirectPort)
            }
        }, 6L, 5L, TimeUnit.SECONDS)
    }

    private fun respawnNativeIfAlive(gen: Int, dnsRedirectPort: Int) {
        if (!running.get() || genCounter.get() != gen) return
        if (!respawning.compareAndSet(false, true)) return
        thread(name = "LiteNativeRespawn", isDaemon = true) {
            try {
                val pfd = tunInterface ?: return@thread
                val old = dpiClient
                dpiClient = null
                try { old?.stopBlocking() } catch (_: Exception) {}
                try { Thread.sleep(350L) } catch (_: InterruptedException) {}
                if (running.get() && genCounter.get() == gen) {
                    val cnt = restartCounter.incrementAndGet()
                    TvLiteBus.update {
                        it.copy(
                            statusLine = "⟳ Восстановление :native (#$cnt)…",
                            nativeRestarts = cnt
                        )
                    }
                    launchNativeProcess(currentConfig, pfd, dnsRedirectPort, gen)
                }
            } finally {
                respawning.set(false)
            }
        }
    }

    private fun stopEngine(stopSelf: Boolean) {
        genCounter.incrementAndGet()
        running.set(false)
        try { watchdog?.shutdownNow() } catch (_: Exception) {}
        watchdog = null

        val c = dpiClient
        dpiClient = null
        try { c?.stopBlocking() } catch (_: Exception) {}

        try { miniDns?.stop() } catch (_: Exception) {}
        miniDns = null

        try { tunInterface?.close() } catch (_: Exception) {}
        tunInterface = null

        releaseAntiKillLocks()

        if (stopSelf) {
            TvLiteBus.update { it.copy(running = false, statusLine = "Остановлен") }
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            stopSelf()
        }
    }

    private fun acquireAntiKillLocks(cfg: TvLiteConfig) {
        releaseAntiKillLocks()
        if (!cfg.antiKillEnabled) return
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ByeDpiTvLite:KeepAlive")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(lockType, "ByeDpiTvLite:WifiKeepAlive")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseAntiKillLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun startForegroundSafe(cfg: TvLiteConfig) {
        val notif = buildNotification(cfg)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(cfg: TvLiteConfig) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(cfg))
        } catch (_: Exception) {}
    }

    private fun buildNotification(cfg: TvLiteConfig): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CH_ID) == null) {
                val ch = NotificationChannel(CH_ID, "ByeDPI TV Lite", NotificationManager.IMPORTANCE_LOW)
                nm?.createNotificationChannel(ch)
            }
        }
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, TvLiteActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, TvLiteVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_launcher_lite)
            .setContentTitle("ByeDPI TV Lite · Активен")
            .setContentText("${cfg.connectionMode.shortTitle} · ${cfg.dpiCommand.take(30)}")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Остановить", stopPi)
            .build()
    }

    companion object {
        private const val CH_ID = "byedpi_tv_lite_ch"
        private const val NOTIF_ID = 701
        private const val VIRTUAL_IP = "10.215.0.1"
        private const val VIRTUAL_DNS_1 = "10.215.0.2"
        private const val VIRTUAL_DNS_2 = "10.215.0.3"

        const val ACTION_START = "ru.muratoptimizer.smartdns.tvlite.VPN_START"
        const val ACTION_STOP = "ru.muratoptimizer.smartdns.tvlite.VPN_STOP"
        const val ACTION_RELOAD = "ru.muratoptimizer.smartdns.tvlite.VPN_RELOAD"

        fun startService(context: Context) {
            val i = Intent(context, TvLiteVpnService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, i)
            } else {
                context.startService(i)
            }
        }

        fun stopService(context: Context) {
            try {
                context.startService(Intent(context, TvLiteVpnService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {}
        }

        fun stopServiceOnly(context: Context) {
            try {
                context.stopService(Intent(context, TvLiteVpnService::class.java))
            } catch (_: Exception) {}
        }

        fun reloadService(context: Context) {
            if (!TvLiteBus.isRunning()) return
            try {
                context.startService(Intent(context, TvLiteVpnService::class.java).setAction(ACTION_RELOAD))
            } catch (_: Exception) {}
        }
    }
}
