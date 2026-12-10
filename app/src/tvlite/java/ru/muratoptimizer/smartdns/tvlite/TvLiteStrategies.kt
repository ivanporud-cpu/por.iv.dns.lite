package ru.muratoptimizer.smartdns.tvlite

import android.content.Context

object TvLiteStrategies {
    const val DEFAULT_SNI = "google.com"
    const val DEFAULT_YAOS_COMMAND = "-d1 -s1+s -a1"

    val CANDIDATE_SNIS = listOf("google.com", "ya.ru", "vk.com", "rutube.ru")

    /**
     * Группа A: стратегии без OOB (-o) и без TTL-фейков (-f / -t).
     * Работают даже на старых 32-битных ядрах Linux 4.9 / 4.14 в телевизорах Яндекс ТВ (YaOS)!
     */
    val YAOS_SAFE_STRATEGIES: List<String> = listOf(
        "-d1 -s1+s -a1",
        "-s1+s -a1",
        "-d1 -d3+s -s6+s -d9+s -s20+s -d25+s -s30+s -a1",
        "-d1 -d3:5:3+s -r1+s -a1",
        "-r1+s -s1+s -a1",
        "-r5+s -s25+s -a1 -At,r,s,c -s50 -r5+s -s50+s -a1",
        "-s4+s -r9+s -a1",
        "-r1+s -d1+s -a1",
        "-s2+s -a1",
        "-d2 -s2+s -a1",
        "-s1+s -s5+s -s15+s -a1",
        "-d1 -s1+s -d3+s -s6+s -d9+s -s12+s -d15+s -s20+s -d25+s -s30+s -d35+s -a1",
        "-d1 -s1+s -s3+s -s6+s -s9+s -s12+s -s15+s -s20+s -s30+s -a1",
        "-d1 -s1+s -d2+s -s3+s -d6+s -s12+s -d14+s -s20+s -d24+s -s30+s -a1",
        "-r1+s -a1",
        "-r2+s -s1+s -a1",
        "-d1 -r1+s -s3+s -a1",
        "-Mh -s1+s -a1",
        "-q1+s -a1",
        "-d1 -q1+s -a1",
        "-d1 -s3+s -a1",
        "-s1 -d3+s -a1 -At,r,s,c -r1+s -a1",
        "-d1 -s4 -d8 -s1+s -d5+s -s10+s -d20+s -a1",
        "-q2 -s4 -s3+s -r3+s -s5+s -s6+s -s7+s -s9+s -Mh,d,r -a1 -At,r,s,c -s2+s -r2+s -d4+s -d5+s -s6+s -s7+s -d8+s -a1",
        "-s5+s -s35+s -m3 -a1",
        "-d1+s -r6 -a1",
        "-q1 -r25+s -a1",
        "-d7 -a1"
    )

    /**
     * Группа B: расширенные стратегии ByeDPI с OOB (-o), Fake (-f), TTL (-t) и подменой SNI ({sni}).
     */
    val EXTENDED_STRATEGIES: List<String> = listOf(
        "-o1 -r-5+se -a1",
        "-o1 -r-5+se -a1 -At,r,s,c -d1 -n {sni} -Qr -f-1 -a1",
        "-o1+s -d3+s -a1",
        "-o1 -r1+s -s1+s -d3+s -a1",
        "-o2 -d6+s -q5+hm -a1",
        "-o3 -d7 -a1",
        "-d1 -d3+s -s5+s -d6+s -s7+s -d8+s -s10+s -a1 -t12 -At,r,s,c -r6",
        "-d9+s -q20+s -s25+s -t5 -a1 -At,r,s,c -r1+s -a1",
        "-o1 -a1 -At,r,s,c -d1 -a1",
        "-o1 -a1 -At,r,s,c -q1 -a1 -At,r,s,c -f-1 -r1+s -a1",
        "-o1 -s4 -s6 -a1",
        "-o1 -f-1 -r-5+se -a1",
        "-o2 -O4 -a1 -At,r,s,c -s5 -o1+s -r20+s -a1",
        "-d1+s -s50+s -a1 -At,r,s,c -f20 -r2+s -a1 -At,r,s,c -d2 -s1+s -s5+s -s10+s -s15+s -s25+s -s35+s -s50+s -s60+s -a1",
        "-o1 -a1 -At,r,s,c -f-1 -a1 -At,r,s,c -d1+sm -a1 -At,r,s,c -n {sni} -Qr -f1 -d1+sm -s2+sm -S -a1",
        "-o1 -a1 -At,r,s,c -f1+nm -t6 -a1",
        "-f-1 -n {sni} -Qr -r6 -t4 -a1",
        "-r8 -o2 -s7 -q4+s -a1",
        "-d1 -o2 -a1 -At,r,s,c -o1 -a1 -At,r,s,c -f-1 -r1+s -a1",
        "-f-1 -a1",
        "-n {sni} -Qr -f-1 -r1+s -a1",
        "-n {sni} -Qr -d1 -f-1 -a1",
        "-f-1 -t8 -n {sni} -a1",
        "-f-1 -Qr -a1 -At,r,s,c -r1+s -d8+s -a1",
        "-n {sni} -o2 -d2:5:2+h -o50+s -f-4 -r2+s -a1",
        "-n {sni} -Qr -m2 -f-1 -a1"
    )

    val KNOWN_YT_PACKAGES: List<String> = listOf(
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv",
        "com.teamsmart.videomanager.tv",
        "com.yuliskov.smarttube",
        "com.google.android.youtube.tv",
        "com.google.android.youtube.tvkids",
        "com.google.android.youtube",
        "com.google.android.apps.youtube.kids",
        "app.rvx.android.youtube",
        "app.revanced.android.youtube",
        "org.schabi.newpipe",
        "com.github.libretube"
    )

    fun isYaosKernelSafe(command: String): Boolean {
        val tokens = shellSplit(command)
        return tokens.none { t ->
            t.startsWith("-o") || t.startsWith("-O") ||
                t.startsWith("-f") || t.startsWith("-t") ||
                t.startsWith("--oob") || t.startsWith("--fake") || t.startsWith("--ttl")
        }
    }

    fun buildInitialList(context: Context, sni: String): List<LiteStrategyResult> {
        val cleanSni = sni.trim().ifEmpty { DEFAULT_SNI }
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<LiteStrategyResult>()
        var idx = 1

        fun addCmd(raw: String, forceSafe: Boolean? = null) {
            val exp = raw.trim().replace("{sni}", cleanSni)
            if (exp.isEmpty() || exp.startsWith("#")) return
            if (seen.add(exp)) {
                out.add(
                    LiteStrategyResult(
                        presetIndex = idx++,
                        command = exp,
                        yaosKernelSafe = forceSafe ?: isYaosKernelSafe(exp)
                    )
                )
            }
        }

        // 1) Сначала все YaOS-безопасные (высочайший шанс сработать на старом ядре ТВ с первой попытки)
        for (c in YAOS_SAFE_STRATEGIES) addCmd(c, true)
        // 2) Затем расширенные стратегии
        for (c in EXTENDED_STRATEGIES) addCmd(c, null)
        // 3) Дополняем из assets/proxytest_strategies.list, если файл есть в репозитории
        try {
            context.assets.open("proxytest_strategies.list").bufferedReader().useLines { seq ->
                for (ln in seq) addCmd(ln, null)
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun sortResults(list: List<LiteStrategyResult>): List<LiteStrategyResult> {
        return list.sortedWith(
            compareBy<LiteStrategyResult>(
                {
                    when (it.videoStatus) {
                        1 -> 0   // Видео реально грузится — всегда наверх!
                        0 -> 1   // Ещё не проверены
                        else -> 2 // Видео не грузится — в конец
                    }
                },
                { -it.speedKbps }, // Быстрее загрузка видео -> №1, помедленнее -> №2...
                { it.ttfbMs },
                { if (it.yaosKernelSafe) 0 else 1 },
                { it.presetIndex }
            )
        )
    }

    fun buildByeDpiArgv(
        command: String,
        host: String,
        port: Int,
        sni: String = DEFAULT_SNI
    ): Array<String> {
        val cleanSni = sni.trim().ifEmpty { DEFAULT_SNI }
        val expanded = command.trim().replace("{sni}", cleanSni)
        val blacklist = setOf("--help", "--version", "-h", "-v", "-D", "--daemon")
        val tokens = shellSplit(expanded)
            .dropWhile { !it.startsWith("-") }
            .filter { it !in blacklist }

        var hasIp = false
        var hasPort = false
        for (t in tokens) {
            if (t == "-i" || t == "--ip" || t.startsWith("-i") || t.startsWith("--ip=")) hasIp = true
            if (t == "-p" || t == "--port" || t.startsWith("-p") || t.startsWith("--port=")) hasPort = true
        }

        val out = mutableListOf("ciadpi")
        if (!hasIp) {
            out.add("--ip")
            out.add(host)
        }
        if (!hasPort) {
            out.add("--port")
            out.add(port.toString())
        }
        out.addAll(tokens)
        return out.toTypedArray()
    }

    fun shellSplit(string: CharSequence): List<String> {
        val tokens = ArrayList<String>()
        var quoteChar = ' '
        var escaping = false
        var quoting = false
        var lastCloseQuoteIndex = Int.MIN_VALUE
        var current = StringBuilder()

        for (i in string.indices) {
            val c = string[i]
            if (escaping) {
                current.append(c)
                escaping = false
            } else if (c == '\\' && quoting) {
                if (i + 1 < string.length && string[i + 1] == quoteChar) {
                    escaping = true
                } else {
                    current.append(c)
                }
            } else if (quoting && c == quoteChar) {
                quoting = false
                lastCloseQuoteIndex = i
            } else if (!quoting && (c == '\'' || c == '"')) {
                quoting = true
                quoteChar = c
            } else if (!quoting && Character.isWhitespace(c)) {
                if (current.isNotEmpty() || lastCloseQuoteIndex == i - 1) {
                    tokens.add(current.toString())
                    current = StringBuilder()
                }
            } else {
                current.append(c)
            }
        }
        if (current.isNotEmpty() || lastCloseQuoteIndex == string.length - 1) {
            tokens.add(current.toString())
        }
        return tokens
    }
}
