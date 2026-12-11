package ru.muratoptimizer.byedpitvlite.services

import android.app.job.JobParameters
import android.app.job.JobService
import ru.muratoptimizer.byedpitvlite.data.TvLiteSettings

/**
 * Антикилл-сторож: раз в 15 минут проверяет, не выгрузила ли YaOS / Android TV службу обхода.
 * Если пользователь включал обход (wantRunning == true), автоматически поднимает его обратно.
 */
class TvLiteWatchdogJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val cfg = TvLiteSettings.load(this)
        if (cfg.wantRunning && TvLiteAntiKill.getRunningServiceMode(this) == null) {
            TvLiteAntiKill.startConfiguredService(this)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
