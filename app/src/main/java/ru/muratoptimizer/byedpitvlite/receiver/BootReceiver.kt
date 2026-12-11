package ru.muratoptimizer.byedpitvlite.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings
import ru.muratoptimizer.byedpitvlite.services.TvLiteAntiKill

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (act == Intent.ACTION_BOOT_COMPLETED ||
            act == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            act == "android.intent.action.QUICKBOOT_POWERON" ||
            act == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            act == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val cfg = TvLiteSettings.load(context)
            if (cfg.autoStartOnBoot && cfg.wantRunning) {
                TvLiteAntiKill.startConfiguredService(context)
            }
        }
    }
}
