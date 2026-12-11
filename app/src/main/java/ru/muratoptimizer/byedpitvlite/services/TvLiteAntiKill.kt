package ru.muratoptimizer.byedpitvlite.services

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ru.muratoptimizer.byedpitvlite.MainActivity
import ru.muratoptimizer.byedpitvlite.R
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings
import ru.muratoptimizer.byedpitvlite.data.TvRoutingMode

object TvLiteAntiKill {
    const val ACTION_START = "ru.muratoptimizer.byedpitvlite.START"
    const val ACTION_STOP = "ru.muratoptimizer.byedpitvlite.STOP"
    const val CHANNEL_ID = "byedpi_tv_lite_vpn"
    private const val WATCHDOG_JOB_ID = 7701

    private var anchorView: View? = null

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ByeDPI TV Lite",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm?.createNotificationChannel(ch)
        }
    }

    fun buildForegroundNotification(context: Context, subtitle: String): Notification {
        ensureNotificationChannel(context)
        val openPi = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_tv)
            .setContentTitle("ByeDPI TV Lite активен")
            .setContentText(subtitle)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .build()
    }

    fun hasOverlayPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun getPrivateDnsHost(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val net = cm.activeNetwork ?: return null
            val lp = cm.getLinkProperties(net) ?: return null
            lp.privateDnsServerName?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Невидимый 1x1 оверлей-якорь (SYSTEM_ALERT_WINDOW) удерживает процесс в приоритете PERCEPTIBLE,
     * чтобы агрессивный LMKD на Яндекс ТВ (YaOS) и Android TV не выгружал ByeDPI во время просмотра YouTube.
     */
    @SuppressLint("RtlHardcoded")
    fun attachKeepAliveOverlay(context: Context) {
        if (anchorView != null || !hasOverlayPermission(context)) return
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val v = View(context).apply { alpha = 0f }
            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val lp = WindowManager.LayoutParams(
                1,
                1,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = 0
                y = 0
            }
            wm.addView(v, lp)
            anchorView = v
        } catch (_: Exception) {
            anchorView = null
        }
    }

    fun detachKeepAliveOverlay(context: Context) {
        val v = anchorView ?: return
        anchorView = null
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(v)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    fun getRunningServiceMode(context: Context): TvRoutingMode? {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val myUid = Process.myUid()
            for (svc in am.getRunningServices(Int.MAX_VALUE)) {
                if (svc.uid != myUid || svc.pid <= 0 || !svc.started) continue
                when (svc.service.className) {
                    TvLiteVpnService::class.java.name -> return TvLiteSettings.load(context).routingMode.let {
                        if (it == TvRoutingMode.SOCKS5_ONLY) TvRoutingMode.VPN_YAOS_SAFE else it
                    }
                    TvLiteProxyService::class.java.name -> return TvRoutingMode.SOCKS5_ONLY
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun startConfiguredService(context: Context) {
        val cfg = TvLiteSettings.load(context)
        TvLiteSettings.setWantRunning(context, true)
        scheduleWatchdog(context)
        if (cfg.routingMode == TvRoutingMode.SOCKS5_ONLY) {
            stopServiceClass(context, TvLiteVpnService::class.java)
            ContextCompat.startForegroundService(
                context,
                Intent(context, TvLiteProxyService::class.java).setAction(ACTION_START)
            )
        } else {
            stopServiceClass(context, TvLiteProxyService::class.java)
            if (VpnService.prepare(context) == null) {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TvLiteVpnService::class.java).setAction(ACTION_START)
                )
            }
        }
    }

    fun stopAllServices(context: Context) {
        TvLiteSettings.setWantRunning(context, false)
        cancelWatchdog(context)
        stopServiceClass(context, TvLiteVpnService::class.java)
        stopServiceClass(context, TvLiteProxyService::class.java)
    }

    private fun stopServiceClass(context: Context, cls: Class<*>) {
        try {
            context.startService(Intent(context, cls).setAction(ACTION_STOP))
        } catch (_: Exception) {
            try { context.stopService(Intent(context, cls)) } catch (_: Exception) {}
        }
    }

    fun scheduleWatchdog(context: Context) {
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val comp = ComponentName(context, TvLiteWatchdogJobService::class.java)
            val info = JobInfo.Builder(WATCHDOG_JOB_ID, comp)
                .setPeriodic(15L * 60L * 1000L)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            js.schedule(info)
        } catch (_: Exception) {
        }
    }

    fun cancelWatchdog(context: Context) {
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            js?.cancel(WATCHDOG_JOB_ID)
        } catch (_: Exception) {
        }
    }
}
