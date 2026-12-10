package ru.muratoptimizer.smartdns.tvlite

import android.content.Context
import android.net.VpnService
import ru.muratoptimizer.smartdns.DiagLogger
import ru.muratoptimizer.smartdns.dpi.DpiProtocol
import java.util.concurrent.atomic.AtomicBoolean

data class AutoSolveSummary(
    val success: Boolean,
    val selectedMode: TvConnectionMode,
    val selectedDns: TvDnsPreset,
    val selectedSni: String,
    val selectedCommand: String,
    val videoSpeedKbps: Int,
    val checkedStrategies: List<LiteStrategyResult>,
    val message: String
)

object TvLiteAutoSolver {

    /**
     * Перебор стратегий из отсортированного списка (проверка реальной загрузки 256 КБ видео YouTube).
     */
    fun scanStrategiesForVideo(
        context: Context,
        initialList: List<LiteStrategyResult>,
        sni: String,
        cancelFlag: AtomicBoolean,
        stopOnFirstGoodCount: Int = 0, // 0 = проверить до maxToCheck, >0 = остановиться после N рабочих
        maxToCheck: Int = 35,
        onProgress: (done: Int, total: Int, updated: List<LiteStrategyResult>, status: String) -> Unit
    ): List<LiteStrategyResult> {
        val list = initialList.toMutableList()
        if (list.isEmpty()) return list

        val count = minOf(maxToCheck, list.size)
        var okFound = 0

        for (i in 0 until count) {
            if (cancelFlag.get()) break
            val item = list[i]
            val rank = i + 1
            onProgress(i, count, list.toList(), "🎬 Проверка стратегии №$rank/$count (${if (item.yaosKernelSafe) "YaOS" else "расшир."})…")

            val res = TvLiteVideoProber.probeStrategyIsolated(context, item.command, sni, cancelFlag)
            if (cancelFlag.get()) break

            val st = if (res.ok) 1 else -1
            if (res.ok) okFound++

            list[i] = item.copy(
                videoStatus = st,
                speedKbps = if (res.ok) res.speedKbps else 0,
                ttfbMs = if (res.ok) res.ttfbMs else 9999,
                bytesRead = res.bytesRead,
                detail = res.detail
            )

            val mark = if (res.ok) "✓ ${res.speedKbps} КБ/с" else "✖ ${res.detail}"
            DiagLogger.i("SOLVER", "Стратегия №$rank: $mark | ${item.command.take(36)}")
            onProgress(i + 1, count, list.toList(), "🎬 №$rank/$count: $mark (рабочих видео: $okFound)")

            if (stopOnFirstGoodCount > 0 && okFound >= stopOnFirstGoodCount) {
                break
            }
        }

        return TvLiteStrategies.sortResults(list)
    }

    /**
     * Полный умный авто-перебор для Яндекс ТВ:
     * 1) Ищет рабочие DPI-стратегии, реально загружающие 256 КБ видео YouTube (сначала YaOS-безопасные,
     *    потом расширенные; при нулевом результате автоматически меняет фейковый SNI: google.com -> ya.ru -> vk.com).
     * 2) Если видео не грузится — САМ последовательно пробует ВСЕ 7 вариантов подключения
     *    (MTU 1500/8500/1280, IPv6 blackhole, Split-Tunnel YouTube, прямой DNS, без QUIC-блока,
     *     и в крайнем случае — чистый SOCKS5 127.0.0.1:1080 без VPN!) до подтверждённой загрузки видео!
     */
    fun runFullAutoSolve(
        context: Context,
        currentConfig: TvLiteConfig,
        currentStrategies: List<LiteStrategyResult>,
        cancelFlag: AtomicBoolean,
        onProgress: (pct: Int, status: String, updatedList: List<LiteStrategyResult>) -> Unit
    ): AutoSolveSummary {
        var workingSni = currentConfig.dpiSni
        var strategies = if (currentStrategies.isNotEmpty()) {
            currentStrategies
        } else {
            TvLiteStrategies.buildInitialList(context, workingSni)
        }

        // --- ФАЗА 1: Находим минимум 3 рабочие стратегии с реальной загрузкой 256 КБ видео ---
        onProgress(5, "Этап 1/2: Ищу DPI-стратегии с реальной загрузкой видео YouTube…", strategies)

        val alreadyOk = strategies.count { it.videoStatus == 1 }
        if (alreadyOk == 0) {
            strategies = scanStrategiesForVideo(
                context = context,
                initialList = strategies,
                sni = workingSni,
                cancelFlag = cancelFlag,
                stopOnFirstGoodCount = 3,
                maxToCheck = 40
            ) { done, total, curList, msg ->
                val pct = 5 + ((done * 45) / maxOf(1, total))
                onProgress(pct.coerceIn(5, 50), "Этап 1/2 · $msg", curList)
            }
        }

        // Если с текущим SNI видео не загрузилось — пробуем альтернативные SNI (ya.ru, vk.com, rutube.ru)
        if (!cancelFlag.get() && strategies.none { it.videoStatus == 1 }) {
            for (altSni in TvLiteStrategies.CANDIDATE_SNIS) {
                if (cancelFlag.get() || altSni.equals(workingSni, ignoreCase = true)) continue
                onProgress(52, "С SNI=$workingSni видео нет — пробую SNI=$altSni…", strategies)
                val altList = TvLiteStrategies.buildInitialList(context, altSni)
                    .filter { it.command.contains(altSni) }
                    .take(10)
                val checkedAlt = scanStrategiesForVideo(
                    context = context,
                    initialList = altList,
                    sni = altSni,
                    cancelFlag = cancelFlag,
                    stopOnFirstGoodCount = 2,
                    maxToCheck = 10
                ) { done, total, _, msg ->
                    onProgress(52 + (done * 10 / maxOf(1, total)), "SNI=$altSni · $msg", strategies)
                }
                if (checkedAlt.any { it.videoStatus == 1 }) {
                    workingSni = altSni
                    strategies = TvLiteStrategies.sortResults(
                        checkedAlt + TvLiteStrategies.buildInitialList(context, altSni)
                            .filterNot { c -> checkedAlt.any { it.command == c.command } }
                    )
                    break
                }
            }
        }

        TvLiteSettings.saveStrategies(context, strategies)
        if (cancelFlag.get()) {
            return AutoSolveSummary(
                false, currentConfig.connectionMode, currentConfig.dnsPreset, workingSni,
                currentConfig.dpiCommand, 0, strategies, "Авто-подбор остановлен"
            )
        }

        val topStrategies = strategies.filter { it.videoStatus == 1 }.take(3).ifEmpty {
            listOf(strategies.first())
        }

        // --- ФАЗА 2: Авто-перебор ВСЕХ 7 вариантов подключения до подтверждённой работы ---
        val hasVpnPerm = try { VpnService.prepare(context) == null } catch (_: Exception) { false }
        val modesToTry = if (hasVpnPerm) {
            listOf(
                TvConnectionMode.VPN_YAOS_SAFE,
                TvConnectionMode.VPN_FULL_IPV6_BLACKHOLE,
                TvConnectionMode.VPN_ONLY_YT_SPLIT,
                TvConnectionMode.VPN_DIRECT_DNS,
                TvConnectionMode.VPN_ALLOW_QUIC,
                TvConnectionMode.VPN_MIN_MTU1280,
                TvConnectionMode.SOCKS5_ONLY_NO_VPN
            )
        } else {
            // Если на Яндекс ТВ нет/вырезан VpnService — сразу проверяем режим SOCKS5 без VPN!
            listOf(TvConnectionMode.SOCKS5_ONLY_NO_VPN)
        }

        val dnsOptions = listOf(currentConfig.dnsPreset, TvDnsPreset.CLOUDFLARE_GOOGLE, TvDnsPreset.YANDEX_GOOGLE).distinct()
        val totalSteps = modesToTry.size

        for ((mIdx, mode) in modesToTry.withIndex()) {
            if (cancelFlag.get()) break
            val basePct = 60 + ((mIdx * 38) / maxOf(1, totalSteps))

            // Для каждого режима проверяем до 2 лучших стратегий
            for (cand in topStrategies.take(2)) {
                if (cancelFlag.get()) break
                val dnsToUse = dnsOptions[mIdx % dnsOptions.size]

                onProgress(
                    basePct,
                    "Этап 2/2 (${mIdx + 1}/$totalSteps): Пробую [${mode.shortTitle}]…",
                    strategies
                )

                val testCfg = currentConfig.copy(
                    connectionMode = mode,
                    dnsPreset = dnsToUse,
                    dpiCommand = cand.command,
                    dpiSni = workingSni,
                    desiredRunning = true
                )
                TvLiteSettings.save(context, testCfg)

                // Запускаем выбранный режим подключения
                if (mode.isSocksOnly) {
                    TvLiteVpnService.stopServiceOnly(context)
                    TvLiteProxyService.startService(context)
                } else {
                    TvLiteProxyService.stopServiceOnly(context)
                    TvLiteVpnService.startService(context)
                }

                // Ждём до 4.5 сек поднятия процесса :native и порта 1080
                var ready = false
                val waitDeadline = System.currentTimeMillis() + 4_500L
                while (System.currentTimeMillis() < waitDeadline && !cancelFlag.get()) {
                    try { Thread.sleep(350L) } catch (_: InterruptedException) { break }
                    val st = TvLiteBus.snapshot()
                    if (!st.running && st.lastError.isNotBlank()) break
                    if (st.running && TvLiteVideoProber.isTcpPortOpen(DpiProtocol.VPN_PROXY_HOST, DpiProtocol.VPN_PROXY_PORT, 500)) {
                        ready = true
                        break
                    }
                }

                if (!ready) {
                    DiagLogger.w("SOLVER", "Режим ${mode.code} не поднялся — перехожу к следующему")
                    continue
                }

                // Если режим использует MiniDNS :1053 — проверяем что DNS реально отвечает и режет AAAA
                if (mode.useMiniDns) {
                    val (dnsOk, dnsMsg) = TvLiteVideoProber.verifyMiniDnsPort(
                        port = DpiProtocol.LOCAL_SMARTDNS_PORT,
                        expectBlockAaaa = mode.blockAaaaDns
                    )
                    if (!dnsOk) {
                        DiagLogger.w("SOLVER", "Режим ${mode.code}: сбой MiniDNS ($dnsMsg) — пробую следующий")
                        continue
                    }
                }

                // Реальная проверка скачивания 256 КБ видео YouTube через боевой процесс :native!
                onProgress(
                    (basePct + 4).coerceAtMost(98),
                    "Этап 2/2: Качаю тест видео 256КБ в [${mode.shortTitle}]…",
                    strategies
                )
                val vidRes = TvLiteVideoProber.probeActiveSocks5(
                    host = DpiProtocol.VPN_PROXY_HOST,
                    port = DpiProtocol.VPN_PROXY_PORT,
                    cancelFlag = cancelFlag
                )

                if (vidRes.ok) {
                    val finalCfg = testCfg.copy(
                        lastVideoSpeedKbps = vidRes.speedKbps,
                        lastVideoDetail = vidRes.detail
                    )
                    TvLiteSettings.save(context, finalCfg)
                    val extraHint = if (mode.isSocksOnly) {
                        " В SmartTube укажите SOCKS5 127.0.0.1:1080 + OkHttp!"
                    } else ""
                    val okMsg = "✓ НАЙДЕНО! [${mode.shortTitle}] · ${vidRes.detail}.$extraHint"
                    DiagLogger.i("SOLVER", okMsg)
                    onProgress(100, okMsg, strategies)
                    return AutoSolveSummary(
                        success = true,
                        selectedMode = mode,
                        selectedDns = dnsToUse,
                        selectedSni = workingSni,
                        selectedCommand = cand.command,
                        videoSpeedKbps = vidRes.speedKbps,
                        checkedStrategies = strategies,
                        message = okMsg
                    )
                } else {
                    DiagLogger.w("SOLVER", "Режим ${mode.code} не пропустил видео (${vidRes.detail}) — пробую дальше")
                }
            }
        }

        val failMsg = "✖ Видео не удалось загрузить ни в одном режиме. Проверьте интернет/SNI или SmartTube -> OkHttp."
        onProgress(100, failMsg, strategies)
        return AutoSolveSummary(
            success = false,
            selectedMode = currentConfig.connectionMode,
            selectedDns = currentConfig.dnsPreset,
            selectedSni = workingSni,
            selectedCommand = currentConfig.dpiCommand,
            videoSpeedKbps = 0,
            checkedStrategies = strategies,
            message = failMsg
        )
    }
}
