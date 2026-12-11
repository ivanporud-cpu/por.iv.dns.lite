package ru.muratoptimizer.byedpitvlite.services

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings
import ru.muratoptimizer.byedpitvlite.data.TvStrategyCatalog

/**
 * Режим SOCKS5 без VPN (127.0.0.1:1080) в изолированном процессе :native_proxy.
 * Идеально для SmartTube (Настройки -> Общие -> Интернет/Прокси -> SOCKS5 127.0.0.1:1080)
 * без системного VPN вообще.
 */
class TvLiteProxyService : Service() {

    companion object {
        private const val NOTIF_ID = 102
    }

    private val session by lazy { TvNativeSession(this, createTunnel = null) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == TvLiteAntiKill.ACTION_STOP) {
            session.stopAndTerminate()
            return START_NOT_STICKY
        }

        val cfg = TvLiteSettings.load(this)
        val notif = TvLiteAntiKill.buildForegroundNotification(
            this,
            "SOCKS5 127.0.0.1:1080 (без VPN) · ${cfg.dpiCommand.take(32)}"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (cfg.overlayAnchorEnabled) {
            TvLiteAntiKill.attachKeepAliveOverlay(this)
        }

        val argv = TvStrategyCatalog.buildArgv(
            command = cfg.dpiCommand,
            host = TvStrategyCatalog.PROXY_HOST,
            port = TvStrategyCatalog.PROXY_PORT,
            sni = cfg.fakeSni,
            enhanceByeByeDpi = cfg.appendDropSackAndUdp
        )
        session.start(
            argv = argv,
            host = TvStrategyCatalog.PROXY_HOST,
            port = TvStrategyCatalog.PROXY_PORT,
            hardBlockQuicUdp = false
        )
        return START_STICKY
    }

    override fun onDestroy() {
        session.stopAndTerminate()
        super.onDestroy()
    }
}
