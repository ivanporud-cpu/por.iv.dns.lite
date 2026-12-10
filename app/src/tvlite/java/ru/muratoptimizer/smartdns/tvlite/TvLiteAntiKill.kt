package ru.muratoptimizer.smartdns.tvlite

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import ru.muratoptimizer.smartdns.DiagLogger
import kotlin.concurrent.thread

object TvLiteAntiKill {
    private const val KEEP_ALIVE_JOB_ID = 7041
    private const val ALARM_REQ_CODE = 7042

    fun startActiveMode(context: Context, cfg: TvLiteConfig = TvLiteSettings.load(context)) {
        if (cfg.connectionMode.isSocksOnly) {
            TvLiteProxyService.startService(context)
        } else {
            val vpnPermMissing = try { VpnService.prepare(context) != null } catch (_: Exception) { true }
            if (vpnPermMissing) {
                // Если нет прав VPN в фоне — автоматически поднимаем хотя бы SOCKS5-прокси!
                DiagLogger.w("ANTIKILL", "В фоне нет разрешения VPN — запускаю SOCKS5 :1080")
                TvLiteProxyService.startService(context)
            } else {
                TvLiteVpnService.startService(context)
            }
        }
    }

    fun stopAll(context: Context) {
        TvLiteSettings.setDesiredRunning(context, false)
        cancelKeepAlive(context)
        TvLiteVpnService.stopService(context)
        TvLiteProxyService.stopService(context)
    }

    fun scheduleKeepAlive(context: Context) {
        try {
            val js = context.getSystemService(JobScheduler::class.java)
            val comp = ComponentName(context, TvLiteKeepAliveJobService::class.java)
            val info = JobInfo.Builder(KEEP_ALIVE_JOB_ID, comp)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(15 * 60 * 1000L)
                .build()
            js?.schedule(info)
        } catch (_: Exception) {}

        scheduleImmediateRevive(context, delayMs = 60_000L)
    }

    fun scheduleImmediateRevive(context: Context, delayMs: Long) {
        try {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                ALARM_REQ_CODE,
                Intent(context, TvLiteKeepAliveReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, 60_000L, pi)
        } catch (_: Exception) {}
    }

    fun cancelKeepAlive(context: Context) {
        try {
            val js = context.getSystemService(JobScheduler::class.java)
            js?.cancel(KEEP_ALIVE_JOB_ID)
        } catch (_: Exception) {}
        try {
            val am = context.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                ALARM_REQ_CODE,
                Intent(context, TvLiteKeepAliveReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am?.cancel(pi)
        } catch (_: Exception) {}
    }

    fun isBatteryIgnored(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } catch (_: Exception) {
            true
        }
    }

    fun isOverlayGranted(context: Context): Boolean {
        return try {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
        } catch (_: Exception) {
            true
        }
    }

    fun isVpnGranted(context: Context): Boolean {
        return try {
            VpnService.prepare(context) == null
        } catch (_: Exception) {
            false
        }
    }

    fun buildBatteryIntent(context: Context): Intent {
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun buildOverlayIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun buildAppDetailsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }
}

class TvLiteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        val ok = act == Intent.ACTION_BOOT_COMPLETED ||
            act == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            act == "android.intent.action.QUICKBOOT_POWERON" ||
            act == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            act == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!ok) return

        val appCtx = context.applicationContext
        val cfg = try { TvLiteSettings.load(appCtx) } catch (_: Exception) { return }
        if (!cfg.autoStartOnBoot && !cfg.desiredRunning) return

        val pending = goAsync()
        thread(name = "TvLiteBoot", isDaemon = true) {
            try {
                Thread.sleep(4000L)
                DiagLogger.i("BOOT", "Автостарт ByeDPI TV Lite ($act)")
                TvLiteAntiKill.startActiveMode(appCtx, cfg)
            } finally {
                try { pending.finish() } catch (_: Exception) {}
            }
        }
    }
}

class TvLiteKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val cfg = try { TvLiteSettings.load(appCtx) } catch (_: Exception) { return }
        if (!cfg.antiKillEnabled || !cfg.desiredRunning) return
        if (!TvLiteBus.isRunning()) {
            DiagLogger.w("ANTIKILL", "KeepAlive Alarm: сервис был выгружен ТВ — поднимаю обратно!")
            TvLiteAntiKill.startActiveMode(appCtx, cfg)
        }
    }
}

class TvLiteKeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        val cfg = try { TvLiteSettings.load(appCtx) } catch (_: Exception) { return false }
        if (cfg.antiKillEnabled && cfg.desiredRunning && !TvLiteBus.isRunning()) {
            DiagLogger.w("ANTIKILL", "KeepAlive Job: восстанавливаю сервис после выгрузки ТВ")
            TvLiteAntiKill.startActiveMode(appCtx, cfg)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
