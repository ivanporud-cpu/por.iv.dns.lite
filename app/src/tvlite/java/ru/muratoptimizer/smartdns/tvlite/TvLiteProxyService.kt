package ru.muratoptimizer.smartdns.tvlite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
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

/**
 * Режим №7 (Только SOCKS5 127.0.0.1:1080 БЕЗ системного VPN).
 * Идеально для телевизоров Яндекс ТВ (YaOS), где урезан VpnService или катастрофически мало ОЗУ:
 * не поднимает TUN и hev-socks5-tunnel, а запускает только нативный ciadpi SOCKS5 под защитой от выгрузки.
 */
class TvLiteProxyService : Service() {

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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TvLiteSettings.setDesiredRunning(this, false)
                TvLiteAntiKill.cancelKeepAlive(this)
                stopProxy(stopSelf = true)
                return START_NOT_STICKY
            }
            else -> {
                TvLiteVpnService.stopServiceOnly(this)
                val cfg = TvLiteSettings.load(this)
                currentConfig = cfg
                TvLiteSettings.setDesiredRunning(this, true)
                stopProxy(stopSelf = false)
                startProxy(cfg)
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val cfg = TvLiteSettings.load(this)
        if (cfg.antiKillEnabled && cfg.desiredRunning) {
            DiagLogger.w("ANTIKILL", "onTaskRemoved (SOCKS5) — ставлю мгновенный авто-перезапуск")
            TvLiteAntiKill.scheduleImmediateRevive(this, delayMs = 1500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopProxy(stopSelf = false)
        super.onDestroy()
    }

    private fun startProxy(cfg: TvLiteConfig) {
        val gen = genCounter.incrementAndGet()
        startForegroundSafe(cfg)
        acquireAntiKillLocks(cfg)
        if (cfg.antiKillEnabled) {
            TvLiteAntiKill.scheduleKeepAlive(this)
        }

        running.set(true)
        TvLiteBus.update {
            it.copy(
                running = true,
                mode = TvConnectionMode.SOCKS5_ONLY_NO_VPN,
                activeCommand = cfg.dpiCommand,
                statusLine = "Запуск SOCKS5 127.0.0.1:1080 (без VPN)…",
                lastError = "",
                startedAtMs = System.currentTimeMillis()
            )
        }

        launchNativeSocksOnly(cfg, gen)
        startWatchdog(gen)
    }

    private fun launchNativeSocksOnly(cfg: TvLiteConfig, gen: Int) {
        val argv = TvLiteStrategies.buildByeDpiArgv(
            command = cfg.dpiCommand,
            host = DpiProtocol.VPN_PROXY_HOST,
            port = DpiProtocol.VPN_PROXY_PORT,
            sni = cfg.dpiSni
        )
        val client = DpiNativeClient(this, DpiNativeService::class.java, ":native")
        client.onUnexpectedExit = { err ->
            if (running.get() && genCounter.get() == gen) {
                DiagLogger.w("ANTIKILL", "SOCKS5 :native выгружен ТВ ($err) — перезапускаю!")
                respawnNative(gen)
            }
        }
        dpiClient = client

        thread(name = "LiteSocksStarter", isDaemon = true) {
            val (ok, err) = client.startBlocking(
                args = argv,
                host = DpiProtocol.VPN_PROXY_HOST,
                port = DpiProtocol.VPN_PROXY_PORT,
                dnsRedirectPort = 0,
                blockQuic = false,
                tgRelayPort = 0,
                tunFd = null,
                timeoutMs = 8_000L
            )
            if (genCounter.get() != gen || !running.get()) return@thread
            if (!ok) {
                DiagLogger.e("SOCKS5", "Ошибка старта SOCKS5: $err")
                TvLiteBus.update {
                    it.copy(running = false, statusLine = "Сбой SOCKS5", lastError = err)
                }
                stopProxy(stopSelf = true)
                return@thread
            }

            DiagLogger.i("SOCKS5", "✓ SOCKS5 127.0.0.1:1080 активен (БЕЗ VPN) cmd=${cfg.dpiCommand}")
            TvLiteBus.update {
                it.copy(
                    running = true,
                    mode = TvConnectionMode.SOCKS5_ONLY_NO_VPN,
                    activeCommand = cfg.dpiCommand,
                    statusLine = "● SOCKS5 127.0.0.1:1080 активен (пропишите в SmartTube + OkHttp)",
                    lastError = "",
                    nativeRestarts = restartCounter.get()
                )
            }
            updateNotification(cfg)
        }
    }

    private fun startWatchdog(gen: Int) {
        try { watchdog?.shutdownNow() } catch (_: Exception) {}
        val sched = Executors.newSingleThreadScheduledExecutor()
        watchdog = sched
        sched.scheduleWithFixedDelay({
            if (!running.get() || genCounter.get() != gen) return@scheduleWithFixedDelay
            if (!currentConfig.antiKillEnabled) return@scheduleWithFixedDelay
            if (!TvLiteVideoProber.isTcpPortOpen(DpiProtocol.VPN_PROXY_HOST, DpiProtocol.VPN_PROXY_PORT, 700)) {
                DiagLogger.w("ANTIKILL", "SOCKS5 :1080 не отвечает — авто-возрождение")
                respawnNative(gen)
            }
        }, 6L, 5L, TimeUnit.SECONDS)
    }

    private fun respawnNative(gen: Int) {
        if (!running.get() || genCounter.get() != gen) return
        if (!respawning.compareAndSet(false, true)) return
        thread(name = "LiteSocksRespawn", isDaemon = true) {
            try {
                val old = dpiClient
                dpiClient = null
                try { old?.stopBlocking() } catch (_: Exception) {}
                try { Thread.sleep(300L) } catch (_: InterruptedException) {}
                if (running.get() && genCounter.get() == gen) {
                    val cnt = restartCounter.incrementAndGet()
                    TvLiteBus.update { it.copy(statusLine = "⟳ Восстановление SOCKS5 (#$cnt)…", nativeRestarts = cnt) }
                    launchNativeSocksOnly(currentConfig, gen)
                }
            } finally {
                respawning.set(false)
            }
        }
    }

    private fun stopProxy(stopSelf: Boolean) {
        genCounter.incrementAndGet()
        running.set(false)
        try { watchdog?.shutdownNow() } catch (_: Exception) {}
        watchdog = null

        val c = dpiClient
        dpiClient = null
        try { c?.stopBlocking() } catch (_: Exception) {}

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
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ByeDpiTvLite:SocksKeepAlive")?.apply {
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
            wifiLock = wm?.createWifiLock(lockType, "ByeDpiTvLite:SocksWifi")?.apply {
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
                nm?.createNotificationChannel(
                    NotificationChannel(CH_ID, "ByeDPI TV Lite SOCKS5", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, TvLiteActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2, Intent(this, TvLiteProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_launcher_lite)
            .setContentTitle("ByeDPI TV Lite · SOCKS5 :1080")
            .setContentText("Без VPN · 127.0.0.1:1080 · ${cfg.dpiCommand.take(28)}")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Остановить", stopPi)
            .build()
    }

    companion object {
        private const val CH_ID = "byedpi_tv_lite_socks_ch"
        private const val NOTIF_ID = 702
        const val ACTION_START = "ru.muratoptimizer.smartdns.tvlite.SOCKS_START"
        const val ACTION_STOP = "ru.muratoptimizer.smartdns.tvlite.SOCKS_STOP"

        fun startService(context: Context) {
            val i = Intent(context, TvLiteProxyService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, i)
            } else {
                context.startService(i)
            }
        }

        fun stopService(context: Context) {
            try {
                context.startService(Intent(context, TvLiteProxyService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {}
        }

        fun stopServiceOnly(context: Context) {
            try {
                context.stopService(Intent(context, TvLiteProxyService::class.java))
            } catch (_: Exception) {}
        }
    }
}
