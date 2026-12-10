package ru.muratoptimizer.smartdns.tvlite

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * 7 вариантов подключения и обхода ограничений специально для Яндекс ТВ (YaOS) и слабых Android TV.
 */
enum class TvConnectionMode(
    val code: String,
    val shortTitle: String,
    val description: String,
    val isSocksOnly: Boolean,
    val mtu: Int,
    val blockQuic: Boolean,
    val useMiniDns: Boolean,
    val blockAaaaDns: Boolean,
    val addIpv6BlackholeRoute: Boolean,
    val onlyYoutubeApps: Boolean
) {
    VPN_YAOS_SAFE(
        code = "vpn_yaos_safe",
        shortTitle = "1. VPN YaOS (MTU 1500 + Блок IPv6/QUIC)",
        description = "Оптимальный для Яндекс ТВ: TUN MTU 1500, MiniDNS с блоком AAAA (IPv6) и блоком QUIC UDP:443",
        isSocksOnly = false,
        mtu = 1500,
        blockQuic = true,
        useMiniDns = true,
        blockAaaaDns = true,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = false
    ),
    VPN_FULL_IPV6_BLACKHOLE(
        code = "vpn_full_v6_hole",
        shortTitle = "2. VPN Полный (MTU 8500 + Чёрная дыра ::/0)",
        description = "Макс. скорость + жёсткий перехват IPv6 (::/0) и блок QUIC/AAAA",
        isSocksOnly = false,
        mtu = 8500,
        blockQuic = true,
        useMiniDns = true,
        blockAaaaDns = true,
        addIpv6BlackholeRoute = true,
        onlyYoutubeApps = false
    ),
    VPN_ONLY_YT_SPLIT(
        code = "vpn_only_yt_split",
        shortTitle = "3. VPN Только YouTube/SmartTube (Split)",
        description = "В VPN идут только YouTube/SmartTube; Алиса, Кинопоиск и система Яндекса идут напрямую",
        isSocksOnly = false,
        mtu = 1500,
        blockQuic = true,
        useMiniDns = true,
        blockAaaaDns = true,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = true
    ),
    VPN_DIRECT_DNS(
        code = "vpn_direct_dns",
        shortTitle = "4. VPN Прямой DNS (без :1053 + Блок QUIC)",
        description = "Без локального DNS-сервера :1053 (если порт конфликтует), DNS напрямую + блок QUIC",
        isSocksOnly = false,
        mtu = 1500,
        blockQuic = true,
        useMiniDns = false,
        blockAaaaDns = false,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = false
    ),
    VPN_ALLOW_QUIC(
        code = "vpn_allow_quic",
        shortTitle = "5. VPN без блока QUIC (MTU 1500 + Блок AAAA)",
        description = "Пропускает UDP:443 (если блок QUIC мешает запуску плеера), но режет IPv6 AAAA",
        isSocksOnly = false,
        mtu = 1500,
        blockQuic = false,
        useMiniDns = true,
        blockAaaaDns = true,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = false
    ),
    VPN_MIN_MTU1280(
        code = "vpn_min_mtu1280",
        shortTitle = "6. VPN Минимальный (MTU 1280, без фильтров)",
        description = "Крайний совместимый VPN-режим для капризных роутеров/PPPoE (MTU 1280)",
        isSocksOnly = false,
        mtu = 1280,
        blockQuic = false,
        useMiniDns = true,
        blockAaaaDns = false,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = false
    ),
    SOCKS5_ONLY_NO_VPN(
        code = "socks5_only_no_vpn",
        shortTitle = "7. Только SOCKS5 127.0.0.1:1080 (БЕЗ VPN!)",
        description = "В обход урезанного VPN Яндекс ТВ (минимум ОЗУ!). Пропишите 127.0.0.1:1080 в SmartTube + OkHttp",
        isSocksOnly = true,
        mtu = 0,
        blockQuic = false,
        useMiniDns = false,
        blockAaaaDns = false,
        addIpv6BlackholeRoute = false,
        onlyYoutubeApps = false
    );

    companion object {
        fun fromCode(raw: String?): TvConnectionMode {
            val s = (raw ?: "").trim().lowercase()
            return values().firstOrNull { it.code == s } ?: VPN_YAOS_SAFE
        }
    }
}

enum class TvDnsPreset(
    val code: String,
    val title: String,
    val primaryIp: String,
    val secondaryIp: String
) {
    YANDEX_GOOGLE("ya_google", "77.88.8.8 + 8.8.8.8 (РФ + Google)", "77.88.8.8", "8.8.8.8"),
    CLOUDFLARE_GOOGLE("cf_google", "1.1.1.1 + 8.8.8.8 (CF + Google)", "1.1.1.1", "8.8.8.8"),
    QUAD9_CF("quad9_cf", "9.9.9.9 + 1.1.1.1 (Quad9 + CF)", "9.9.9.9", "1.1.1.1"),
    GOOGLE_ONLY("google", "8.8.8.8 + 8.8.4.4 (Google DNS)", "8.8.8.8", "8.8.4.4");

    companion object {
        fun fromCode(raw: String?): TvDnsPreset {
            val s = (raw ?: "").trim().lowercase()
            return values().firstOrNull { it.code == s } ?: YANDEX_GOOGLE
        }
    }
}

data class LiteStrategyResult(
    val presetIndex: Int,
    val command: String,
    val yaosKernelSafe: Boolean,
    val videoStatus: Int = 0, // 0 = не проверено, 1 = видео грузится OK, -1 = видео не грузится
    val speedKbps: Int = 0,
    val ttfbMs: Int = 9999,
    val bytesRead: Int = 0,
    val detail: String = ""
) {
    fun spinnerLabel(rankNumber: Int): String {
        val icon = when (videoStatus) {
            1 -> "🎬"
            -1 -> "✖"
            else -> if (yaosKernelSafe) "★" else "•"
        }
        val metric = when (videoStatus) {
            1 -> "${speedKbps}КБ/с · ${ttfbMs}мс"
            -1 -> "нет видео"
            else -> if (yaosKernelSafe) "YaOS-совм." else "расшир."
        }
        val shortCmd = if (command.length > 34) command.take(33) + "…" else command
        return "$rankNumber. $icon $metric · $shortCmd"
    }
}

data class TvLiteRuntimeState(
    val running: Boolean = false,
    val mode: TvConnectionMode = TvConnectionMode.VPN_YAOS_SAFE,
    val activeCommand: String = "",
    val statusLine: String = "Остановлен",
    val lastError: String = "",
    val nativeRestarts: Int = 0,
    val startedAtMs: Long = 0L
)

object TvLiteBus {
    private val state = AtomicReference(TvLiteRuntimeState())
    private val listeners = CopyOnWriteArrayList<(TvLiteRuntimeState) -> Unit>()

    fun snapshot(): TvLiteRuntimeState = state.get()
    fun isRunning(): Boolean = state.get().running

    fun update(transform: (TvLiteRuntimeState) -> TvLiteRuntimeState) {
        val next = transform(state.get())
        state.set(next)
        for (l in listeners) {
            try { l(next) } catch (_: Exception) {}
        }
    }

    fun addListener(l: (TvLiteRuntimeState) -> Unit) {
        listeners.addIfAbsent(l)
        try { l(state.get()) } catch (_: Exception) {}
    }

    fun removeListener(l: (TvLiteRuntimeState) -> Unit) {
        listeners.remove(l)
    }
}
