package ru.muratoptimizer.byedpitvlite.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import ru.muratoptimizer.byedpitvlite.BuildConfig

enum class TvRoutingMode(val code: String, val label: String) {
    VPN_YAOS_SAFE("vpn_yaos_safe", "VPN · Без Яндекса (YaOS Safe)"),
    VPN_YOUTUBE_ONLY("vpn_yt_only", "VPN · Только YouTube / SmartTube"),
    VPN_ALL_APPS("vpn_all", "VPN · Весь трафик ТВ"),
    SOCKS5_ONLY("socks5_only", "SOCKS5 без VPN (127.0.0.1:1080)");

    fun next(): TvRoutingMode {
        val vals = values()
        return vals[(ordinal + 1) % vals.size]
    }

    companion object {
        fun fromCode(code: String?): TvRoutingMode {
            return values().firstOrNull { it.code == code } ?: VPN_YAOS_SAFE
        }
    }
}

data class TvStrategyResult(
    val index: Int,
    val command: String,
    val passedCount: Int = 0,
    val totalCount: Int = 0,
    val avgPingMs: Int = 9999,
    val ytVideoStatus: Int = 0, // 0 = не проверено, 1 = видео OK, -1 = обрыв/ошибка
    val ytVideoSpeedKbps: Int = 0,
    val ytVideoDetail: String = ""
)

data class TvSettingsSnapshot(
    val routingMode: TvRoutingMode = TvRoutingMode.VPN_YAOS_SAFE,
    val dpiCommand: String = TvStrategyCatalog.DEFAULT_STRATEGY,
    val fakeSni: String = "google.com",
    val dnsPrimary: String = "1.1.1.1",
    val captureIpv6: Boolean = true,
    val overlayAnchorEnabled: Boolean = true,
    val autoCloseGuiOnMinimize: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val appendDropSackAndUdp: Boolean = true,
    val useHardQuicBlock: Boolean = false,
    val selectedApps: Set<String> = emptySet(),
    val githubRepo: String = "",
    val wantRunning: Boolean = false
)

object TvLiteSettings {
    private const val PREFS_NAME = "byedpi_tv_lite_v2_prefs"
    private const val KEY_ROUTING_MODE = "routing_mode"
    private const val KEY_DPI_CMD = "dpi_command"
    private const val KEY_FAKE_SNI = "fake_sni"
    private const val KEY_DNS_PRIMARY = "dns_primary"
    private const val KEY_CAPTURE_IPV6 = "capture_ipv6"
    private const val KEY_OVERLAY_ANCHOR = "overlay_anchor"
    private const val KEY_AUTO_CLOSE_GUI = "auto_close_gui"
    private const val KEY_AUTO_BOOT = "auto_boot"
    private const val KEY_DROP_SACK_UDP = "drop_sack_udp"
    private const val KEY_HARD_QUIC = "hard_quic_block"
    private const val KEY_SELECTED_APPS = "selected_apps"
    private const val KEY_GITHUB_REPO = "github_repo"
    private const val KEY_WANT_RUNNING = "want_running"
    private const val KEY_IMPORTED_STRATEGIES = "imported_strategies"
    private const val KEY_IMPORTED_REPLACE = "imported_replace"
    private const val KEY_IMPORTED_LABEL = "imported_label"
    private const val KEY_RESULTS_JSON = "scan_results_json"

    val YAOS_SYSTEM_EXCLUDES: Set<String> = setOf(
        "ru.yandex.tv.home",
        "ru.yandex.tv.launcher",
        "ru.yandex.tv.services",
        "ru.yandex.tv.alice",
        "ru.yandex.tv.setup",
        "ru.yandex.tv.settings",
        "ru.yandex.tv.ota",
        "ru.yandex.quasar.app",
        "ru.yandex.quasar.services",
        "com.yandex.iot",
        "com.yandex.tv.home",
        "com.yandex.tv.alice",
        "ru.kinopoisk.tv"
    )

    val DEFAULT_YOUTUBE_APPS: Set<String> = setOf(
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv",
        "com.teamsmart.videomanager.tv",
        "com.google.android.youtube.tv",
        "com.google.android.youtube",
        "com.google.android.youtube.tvkids",
        "app.rvx.android.youtube",
        "app.revanced.android.youtube",
        "com.android.chrome",
        "org.mozilla.tv.firefox",
        "com.tvwebbrowser.v22"
    )

    fun load(context: Context): TvSettingsSnapshot {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedRepo = p.getString(KEY_GITHUB_REPO, null)
        val effectiveRepo = if (savedRepo != null) savedRepo.trim() else BuildConfig.DEFAULT_GITHUB_REPO.trim()
        return TvSettingsSnapshot(
            routingMode = TvRoutingMode.fromCode(p.getString(KEY_ROUTING_MODE, TvRoutingMode.VPN_YAOS_SAFE.code)),
            dpiCommand = (p.getString(KEY_DPI_CMD, TvStrategyCatalog.DEFAULT_STRATEGY) ?: TvStrategyCatalog.DEFAULT_STRATEGY)
                .trim().ifEmpty { TvStrategyCatalog.DEFAULT_STRATEGY },
            fakeSni = (p.getString(KEY_FAKE_SNI, "google.com") ?: "google.com").trim().ifEmpty { "google.com" },
            dnsPrimary = (p.getString(KEY_DNS_PRIMARY, "1.1.1.1") ?: "1.1.1.1").trim().ifEmpty { "1.1.1.1" },
            captureIpv6 = p.getBoolean(KEY_CAPTURE_IPV6, true),
            overlayAnchorEnabled = p.getBoolean(KEY_OVERLAY_ANCHOR, true),
            autoCloseGuiOnMinimize = p.getBoolean(KEY_AUTO_CLOSE_GUI, true),
            autoStartOnBoot = p.getBoolean(KEY_AUTO_BOOT, true),
            appendDropSackAndUdp = p.getBoolean(KEY_DROP_SACK_UDP, true),
            useHardQuicBlock = p.getBoolean(KEY_HARD_QUIC, false),
            selectedApps = p.getStringSet(KEY_SELECTED_APPS, emptySet())?.toSet() ?: emptySet(),
            githubRepo = effectiveRepo,
            wantRunning = p.getBoolean(KEY_WANT_RUNNING, false)
        )
    }

    fun save(context: Context, s: TvSettingsSnapshot) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROUTING_MODE, s.routingMode.code)
            .putString(KEY_DPI_CMD, s.dpiCommand)
            .putString(KEY_FAKE_SNI, s.fakeSni)
            .putString(KEY_DNS_PRIMARY, s.dnsPrimary)
            .putBoolean(KEY_CAPTURE_IPV6, s.captureIpv6)
            .putBoolean(KEY_OVERLAY_ANCHOR, s.overlayAnchorEnabled)
            .putBoolean(KEY_AUTO_CLOSE_GUI, s.autoCloseGuiOnMinimize)
            .putBoolean(KEY_AUTO_BOOT, s.autoStartOnBoot)
            .putBoolean(KEY_DROP_SACK_UDP, s.appendDropSackAndUdp)
            .putBoolean(KEY_HARD_QUIC, s.useHardQuicBlock)
            .putStringSet(KEY_SELECTED_APPS, HashSet(s.selectedApps))
            .putString(KEY_GITHUB_REPO, s.githubRepo.trim())
            .putBoolean(KEY_WANT_RUNNING, s.wantRunning)
            .apply()
    }

    fun setWantRunning(context: Context, want: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WANT_RUNNING, want)
            .apply()
    }

    fun loadImportedStrategies(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_IMPORTED_STRATEGIES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
    }

    fun isImportedReplaceMode(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_IMPORTED_REPLACE, false)
    }

    fun getImportedSourceLabel(context: Context): String {
        return (context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_IMPORTED_LABEL, "") ?: "").trim()
    }

    fun saveImportedStrategies(context: Context, list: List<String>, replaceBuiltin: Boolean, label: String) {
        val cleaned = list.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_IMPORTED_STRATEGIES, cleaned.joinToString("\n"))
            .putBoolean(KEY_IMPORTED_REPLACE, replaceBuiltin)
            .putString(KEY_IMPORTED_LABEL, label.trim())
            .apply()
    }

    fun clearImportedStrategies(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_IMPORTED_STRATEGIES)
            .remove(KEY_IMPORTED_REPLACE)
            .remove(KEY_IMPORTED_LABEL)
            .apply()
    }

    fun saveResults(context: Context, list: List<TvStrategyResult>) {
        val arr = JSONArray()
        for (r in list.take(150)) {
            val o = JSONObject()
            o.put("i", r.index)
            o.put("c", r.command)
            o.put("p", r.passedCount)
            o.put("t", r.totalCount)
            o.put("ms", r.avgPingMs)
            o.put("ys", r.ytVideoStatus)
            o.put("yk", r.ytVideoSpeedKbps)
            o.put("yd", r.ytVideoDetail)
            arr.put(o)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESULTS_JSON, arr.toString())
            .apply()
    }

    fun loadResults(context: Context): List<TvStrategyResult> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RESULTS_JSON, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<TvStrategyResult>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cmd = o.optString("c", "").trim()
                if (cmd.isEmpty()) continue
                out.add(
                    TvStrategyResult(
                        index = o.optInt("i", i + 1),
                        command = cmd,
                        passedCount = o.optInt("p", 0),
                        totalCount = o.optInt("t", 0),
                        avgPingMs = o.optInt("ms", 9999),
                        ytVideoStatus = o.optInt("ys", 0),
                        ytVideoSpeedKbps = o.optInt("yk", 0),
                        ytVideoDetail = o.optString("yd", "")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
