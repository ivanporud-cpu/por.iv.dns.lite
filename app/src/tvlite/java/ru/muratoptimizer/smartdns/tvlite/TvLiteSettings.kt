package ru.muratoptimizer.smartdns.tvlite

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class TvLiteConfig(
    val connectionMode: TvConnectionMode = TvConnectionMode.VPN_YAOS_SAFE,
    val dnsPreset: TvDnsPreset = TvDnsPreset.YANDEX_GOOGLE,
    val dpiCommand: String = TvLiteStrategies.DEFAULT_YAOS_COMMAND,
    val dpiSni: String = TvLiteStrategies.DEFAULT_SNI,
    val antiKillEnabled: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val desiredRunning: Boolean = false,
    val lastVideoSpeedKbps: Int = 0,
    val lastVideoDetail: String = ""
)

object TvLiteSettings {
    private const val PREFS = "byedpi_tv_lite_prefs"
    private const val K_MODE = "conn_mode"
    private const val K_DNS = "dns_preset"
    private const val K_CMD = "dpi_cmd"
    private const val K_SNI = "dpi_sni"
    private const val K_ANTIKILL = "anti_kill"
    private const val K_AUTOBOOT = "auto_boot"
    private const val K_DESIRED_RUN = "desired_running"
    private const val K_LAST_SPD = "last_vid_spd"
    private const val K_LAST_DET = "last_vid_det"
    private const val K_STRATS = "checked_strategies_v1"

    fun load(context: Context): TvLiteConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return TvLiteConfig(
            connectionMode = TvConnectionMode.fromCode(p.getString(K_MODE, null)),
            dnsPreset = TvDnsPreset.fromCode(p.getString(K_DNS, null)),
            dpiCommand = (p.getString(K_CMD, TvLiteStrategies.DEFAULT_YAOS_COMMAND)
                ?: TvLiteStrategies.DEFAULT_YAOS_COMMAND).trim().ifEmpty { TvLiteStrategies.DEFAULT_YAOS_COMMAND },
            dpiSni = (p.getString(K_SNI, TvLiteStrategies.DEFAULT_SNI)
                ?: TvLiteStrategies.DEFAULT_SNI).trim().ifEmpty { TvLiteStrategies.DEFAULT_SNI },
            antiKillEnabled = p.getBoolean(K_ANTIKILL, true),
            autoStartOnBoot = p.getBoolean(K_AUTOBOOT, true),
            desiredRunning = p.getBoolean(K_DESIRED_RUN, false),
            lastVideoSpeedKbps = p.getInt(K_LAST_SPD, 0),
            lastVideoDetail = p.getString(K_LAST_DET, "") ?: ""
        )
    }

    fun save(context: Context, c: TvLiteConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_MODE, c.connectionMode.code)
            .putString(K_DNS, c.dnsPreset.code)
            .putString(K_CMD, c.dpiCommand.trim())
            .putString(K_SNI, c.dpiSni.trim().ifEmpty { TvLiteStrategies.DEFAULT_SNI })
            .putBoolean(K_ANTIKILL, c.antiKillEnabled)
            .putBoolean(K_AUTOBOOT, c.autoStartOnBoot)
            .putBoolean(K_DESIRED_RUN, c.desiredRunning)
            .putInt(K_LAST_SPD, c.lastVideoSpeedKbps)
            .putString(K_LAST_DET, c.lastVideoDetail)
            .apply()
    }

    fun setDesiredRunning(context: Context, running: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_DESIRED_RUN, running)
            .apply()
    }

    fun saveStrategies(context: Context, list: List<LiteStrategyResult>) {
        val arr = JSONArray()
        for (item in list.take(90)) {
            val o = JSONObject()
            o.put("i", item.presetIndex)
            o.put("c", item.command)
            o.put("y", item.yaosKernelSafe)
            o.put("s", item.videoStatus)
            o.put("k", item.speedKbps)
            o.put("t", item.ttfbMs)
            o.put("b", item.bytesRead)
            o.put("d", item.detail)
            arr.put(o)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_STRATS, arr.toString())
            .apply()
    }

    fun loadStrategies(context: Context): List<LiteStrategyResult> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_STRATS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<LiteStrategyResult>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cmd = o.optString("c", "").trim()
                if (cmd.isEmpty()) continue
                out.add(
                    LiteStrategyResult(
                        presetIndex = o.optInt("i", i + 1),
                        command = cmd,
                        yaosKernelSafe = o.optBoolean("y", false),
                        videoStatus = o.optInt("s", 0),
                        speedKbps = o.optInt("k", 0),
                        ttfbMs = o.optInt("t", 9999),
                        bytesRead = o.optInt("b", 0),
                        detail = o.optString("d", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }
}
