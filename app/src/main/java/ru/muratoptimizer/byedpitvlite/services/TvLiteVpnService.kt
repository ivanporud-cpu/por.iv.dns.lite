package ru.muratoptimizer.byedpitvlite.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import ru.muratoptimizer.byedpitvlite.MainActivity
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings
import ru.muratoptimizer.byedpitvlite.data.TvRoutingMode
import ru.muratoptimizer.byedpitvlite.data.TvStrategyCatalog

@SuppressLint("VpnServicePolicy")
class TvLiteVpnService : VpnService() {

    companion object {
        private const val TAG = "TvLiteVpnService"
        private const val NOTIF_ID = 101
    }

    private val session by lazy { TvNativeSession(this, ::createTunnel) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == TvLiteAntiKill.ACTION_STOP) {
            session.stopAndTerminate()
            return START_NOT_STICKY
        }

        val cfg = TvLiteSettings.load(this)
        val notif = TvLiteAntiKill.buildForegroundNotification(
            this,
            "${cfg.routingMode.label} · ${cfg.dpiCommand.take(36)}"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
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
            hardBlockQuicUdp = cfg.useHardQuicBlock
        )
        return START_STICKY
    }

    override fun onRevoke() {
        session.stopAndTerminate()
        super.onRevoke()
    }

    override fun onDestroy() {
        session.stopAndTerminate()
        super.onDestroy()
    }

    private fun createTunnel(): ParcelFileDescriptor {
        val cfg = TvLiteSettings.load(this)
        val builder = Builder()
            .setSession("ByeDPI TV Lite")
            .setMtu(8500)
            .setConfigureIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .addAddress("10.10.10.10", 32)
            .addRoute("0.0.0.0", 0)

        // Захват IPv6 в туннель — убирает прямую утечку YouTube мимо VPN по IPv6!
        if (cfg.captureIpv6) {
            try {
                builder.addAddress("fd00::1", 128)
                builder.addRoute("::", 0)
            } catch (e: Exception) {
                Log.w(TAG, "IPv6 route skipped: ${e.message}")
            }
        }

        // Если системный Private DNS не настроен — задаём быстрый чистый DNS + резервный
        val privateDns = TvLiteAntiKill.getPrivateDnsHost(this)
        if (privateDns.isNullOrBlank()) {
            try { builder.addDnsServer(cfg.dnsPrimary) } catch (_: Exception) {}
            val backupDns = if (cfg.dnsPrimary == "1.1.1.1") "8.8.8.8" else "1.1.1.1"
            try { builder.addDnsServer(backupDns) } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        applyAppRouting(builder, cfg)

        return builder.establish() ?: throw IllegalStateException("VpnService.Builder.establish() returned null")
    }

    private fun applyAppRouting(builder: Builder, cfg: ru.muratoptimizer.byedpitvlite.data.TvSettingsSnapshot) {
        when (cfg.routingMode) {
            TvRoutingMode.VPN_YOUTUBE_ONLY -> {
                val targets = LinkedHashSet<String>()
                targets.addAll(TvLiteSettings.DEFAULT_YOUTUBE_APPS)
                targets.addAll(cfg.selectedApps)
                var added = 0
                for (pkg in targets) {
                    if (pkg == packageName) continue
                    try {
                        builder.addAllowedApplication(pkg)
                        added++
                    } catch (_: Exception) {
                    }
                }
                if (added > 0) {
                    Log.i(TAG, "Whitelist YouTube/SmartTube active: $added apps")
                    return
                }
                Log.w(TAG, "No target video apps found for whitelist — falling back to YaOS Safe blacklist")
                excludeYaosAndSelf(builder, cfg.selectedApps)
            }

            TvRoutingMode.VPN_YAOS_SAFE -> {
                excludeYaosAndSelf(builder, cfg.selectedApps)
            }

            else -> {
                try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
            }
        }
    }

    private fun excludeYaosAndSelf(builder: Builder, extraExcludes: Set<String>) {
        try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
        for (pkg in TvLiteSettings.YAOS_SYSTEM_EXCLUDES) {
            try { builder.addDisallowedApplication(pkg) } catch (_: Exception) {}
        }
        // Если пользователь выбрал доп. исключения — исключаем и их
        for (pkg in extraExcludes) {
            if (pkg != packageName && !TvLiteSettings.DEFAULT_YOUTUBE_APPS.contains(pkg)) {
                try { builder.addDisallowedApplication(pkg) } catch (_: Exception) {}
            }
        }
    }
}
