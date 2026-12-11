package ru.muratoptimizer.byedpitvlite.data

import android.content.Context

object TvStrategyCatalog {

    const val DEFAULT_STRATEGY = "-s3:5:2+sm -f-200 -Qr -a1 -At,r,s,c -d1 -s4+sm -s8+sm -d10:3:4+sm -a1"
    const val DEFAULT_SNI = "google.com"
    const val PROXY_HOST = "127.0.0.1"
    const val PROXY_PORT = 1080
    const val TEST_PORT = 1085

    data class GithubStrategySource(
        val id: String,
        val title: String,
        val urls: List<String>
    )

    val GITHUB_SOURCES: List<GithubStrategySource> = listOf(
        GithubStrategySource(
            id = "byebyedpi_official",
            title = "romanvht/ByeByeDPI (официальный каталог)",
            urls = listOf(
                "https://raw.githubusercontent.com/romanvht/ByeByeDPI/master/app/src/main/assets/proxytest_strategies.list"
            )
        ),
        GithubStrategySource(
            id = "byebyedpi_xtg",
            title = "EwenLoy/ByeByeDPI-x-tg (свежие РФ/YouTube)",
            urls = listOf(
                "https://raw.githubusercontent.com/EwenLoy/ByeByeDPI-x-tg/main/app/src/main/assets/proxytest_strategies.list",
                "https://raw.githubusercontent.com/EwenLoy/ByeByeDPI-x-tg/master/app/src/main/assets/proxytest_strategies.list"
            )
        ),
        GithubStrategySource(
            id = "blockchecks_byedpi",
            title = "zhoel-sherk/blockcheckS (подборка ТСПУ)",
            urls = listOf(
                "https://raw.githubusercontent.com/zhoel-sherk/blockcheckS/master/presets/byedpi/proxytest_strategies.list",
                "https://raw.githubusercontent.com/zhoel-sherk/blockcheckS/main/presets/byedpi/proxytest_strategies.list"
            )
        )
    )

    val YOUTUBE_CURATED_EXTRA: List<String> = listOf(
        "-s3:5:2+sm -f-200 -Qr -a1 -At,r,s,c -d1 -s4+sm -s8+sm -d10:3:4+sm -a1",
        "-o1 -r-5+se -a1",
        "-o1 -r-5+se -a1 -At,r,s,c -d1 -n {sni} -Qr -f-1 -a1",
        "-d1 -d3+s -s6+s -d9+s -s20+s -d25+s -s30+s -a1",
        "-d1 -d3:5:3+s -r1+s -a1",
        "-o2 -f-30 -At,r,s,c -Mh -r6+s -s2:7:2+sm -s16:6:3+sm -f-250 -a1",
        "-q1+s -o5+s -s14+s -s29+s -s30+s -f-1 -S -a1",
        "-n {sni} -Qr -s1+sm -f-204 -a1 -At,r,s,c -d1 -s3+s -s5+s -a1"
    )

    fun normalizeGithubRawUrl(rawInput: String): String {
        val s = rawInput.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("https://raw.githubusercontent.com/", ignoreCase = true)) return s
        val blobRe = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE)
        blobRe.matchEntire(s)?.let { m ->
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
        }
        val rawRe = Regex("""^https?://github\.com/([^/]+)/([^/]+)/raw/(.+)$""", RegexOption.IGNORE_CASE)
        rawRe.matchEntire(s)?.let { m ->
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
        }
        return s
    }

    fun parseStrategiesText(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        val validFlagRe = Regex("""(?:^|\s)-(?:[dsroOfqtSnMAQKTbEgp]|-?(?:split|disorder|oob|fake|tlsrec|auto|mod-http|hosts|ipset))""")
        for (rawLine in raw.lines()) {
            var line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//") || line.startsWith(";")) continue
            if (line.startsWith("<") || line.contains("<!DOCTYPE", ignoreCase = true)) continue
            line = line.replace(Regex("""^(?:\d+[.)]\s*|[-*•]\s+(?=-)|`+)"""), "").trim().trimEnd('`')
            if (line.startsWith("ciadpi ", ignoreCase = true)) line = line.substring(7).trim()
            if (line.startsWith("byedpi ", ignoreCase = true)) line = line.substring(7).trim()
            if (!line.startsWith("-")) continue
            if (line.contains("--dpi-desync") || line.contains("--wf-tcp") || line.contains("--wf-udp") || line.contains("winws")) continue
            if (line.length < 3 || line.length > 420) continue
            if (!validFlagRe.containsMatchIn(line)) continue
            out.add(line)
        }
        return out.toList()
    }

    fun prioritizeForYoutube(strategies: List<String>): List<String> {
        fun score(cmd: String): Int {
            var sc = 0
            if (cmd.contains("+sm") || cmd.contains("+se") || cmd.contains("+s")) sc += 35
            if (cmd.contains("-At,r,s,c") || cmd.contains("-A")) sc += 25
            if (cmd.contains("-o1") || cmd.contains("-o2") || cmd.contains("-o")) sc += 20
            if (cmd.contains("-r-") || cmd.contains("-r1") || cmd.contains("-r")) sc += 18
            if (cmd.contains("-d1") || cmd.contains("-d3") || cmd.contains("-d")) sc += 16
            if (cmd.contains("-f-") || cmd.contains("-Qr") || cmd.contains("{sni}")) sc += 15
            if (cmd.contains("-S")) sc += 10
            if (cmd.contains("-a1")) sc += 8
            return sc
        }
        return strategies.distinct().sortedByDescending { score(it) }
    }

    fun loadBuiltinStrategiesRaw(context: Context): List<String> {
        val raw = try {
            context.assets.open("proxytest_strategies.list").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            DEFAULT_STRATEGY
        }
        return parseStrategiesText(raw).ifEmpty { listOf(DEFAULT_STRATEGY) }
    }

    fun loadAllStrategies(context: Context, sni: String = DEFAULT_SNI): List<String> {
        val cleanSni = sni.trim().ifEmpty { DEFAULT_SNI }
        val imported = TvLiteSettings.loadImportedStrategies(context)
        val replaceMode = TvLiteSettings.isImportedReplaceMode(context)
        val out = LinkedHashSet<String>()
        for (l in imported) out.add(l.replace("{sni}", cleanSni))
        if (imported.isEmpty() || !replaceMode) {
            for (l in loadBuiltinStrategiesRaw(context)) out.add(l.replace("{sni}", cleanSni))
        }
        if (out.isEmpty()) out.add(DEFAULT_STRATEGY.replace("{sni}", cleanSni))
        return out.toList()
    }

    fun loadYoutubeTestSites(context: Context): List<String> {
        val out = LinkedHashSet<String>()
        for (asset in listOf("proxytest_youtube.sites", "proxytest_googlevideo.sites")) {
            try {
                context.assets.open(asset).bufferedReader().use { br ->
                    br.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .take(if (asset.contains("googlevideo")) 4 else 10)
                        .forEach { out.add(it) }
                }
            } catch (_: Exception) {
            }
        }
        if (out.isEmpty()) {
            out.addAll(listOf("youtube.com", "youtu.be", "i.ytimg.com", "youtubei.googleapis.com", "manifest.googlevideo.com"))
        }
        return out.toList()
    }

    fun shellSplit(cmd: String): List<String> {
        val res = mutableListOf<String>()
        val sb = StringBuilder()
        var quote: Char? = null
        var escape = false
        for (ch in cmd) {
            when {
                escape -> {
                    sb.append(ch)
                    escape = false
                }
                ch == '\\' && quote != '\'' -> escape = true
                quote != null -> {
                    if (ch == quote) quote = null else sb.append(ch)
                }
                ch == '"' || ch == '\'' -> quote = ch
                ch.isWhitespace() -> {
                    if (sb.isNotEmpty()) {
                        res.add(sb.toString())
                        sb.setLength(0)
                    }
                }
                else -> sb.append(ch)
            }
        }
        if (sb.isNotEmpty()) res.add(sb.toString())
        return res
    }

    /**
     * Формирует argv для ciadpi аналогично ByeByeDPI-master (ByeDpiProxyCmdPreferences):
     * - Подставляет {sni}
     * - Принудительно добавляет --ip и --port (если не заданы)
     * - Опционально усиливает обход флагами -S (drop SACK) и -a1 (UDP/QUIC fake), если их ещё нет
     */
    fun buildArgv(
        command: String,
        host: String,
        port: Int,
        sni: String,
        enhanceByeByeDpi: Boolean = true
    ): Array<String> {
        val cleanSni = sni.trim().ifEmpty { DEFAULT_SNI }
        val blacklist = setOf("--help", "--version", "-h", "-v")
        val rawTokens = shellSplit(command.replace("{sni}", cleanSni))
            .dropWhile { !it.startsWith("-") }
            .filter { it !in blacklist }
            .toMutableList()

        if (enhanceByeByeDpi) {
            val joined = rawTokens.joinToString(" ")
            if (!joined.contains("-a1") && !joined.contains("--udp-fake")) {
                rawTokens.add("-a1")
            }
        }

        val hasIp = rawTokens.any { it == "-i" || it == "--ip" || it.startsWith("-i") || it.startsWith("--ip=") }
        val hasPort = rawTokens.any { it == "-p" || it == "--port" || it.startsWith("-p") || it.startsWith("--port=") }

        val argv = mutableListOf("ciadpi")
        if (!hasIp) {
            argv.add("--ip")
            argv.add(host)
        }
        if (!hasPort) {
            argv.add("--port")
            argv.add(port.toString())
        }
        argv.addAll(rawTokens)
        return argv.toTypedArray()
    }

    fun sortResults(list: List<TvStrategyResult>): List<TvStrategyResult> {
        return list.sortedWith(
            compareByDescending<TvStrategyResult> { it.ytVideoStatus == 1 }
                .thenByDescending { if (it.ytVideoStatus == 1) it.ytVideoSpeedKbps else 0 }
                .thenByDescending { it.passedCount }
                .thenBy { if (it.passedCount > 0) it.avgPingMs else Int.MAX_VALUE }
                .thenBy { it.index }
        )
    }
}
