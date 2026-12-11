package ru.muratoptimizer.byedpitvlite.prober

import android.content.Context
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.muratoptimizer.byedpitvlite.data.TvStrategyCatalog
import ru.muratoptimizer.byedpitvlite.data.TvStrategyResult
import ru.muratoptimizer.byedpitvlite.services.TvLiteAntiKill
import ru.muratoptimizer.byedpitvlite.services.TvTestClient
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class YtVideoOutcome(
    val ok: Boolean,
    val pingMs: Int,
    val speedKbps: Int,
    val bytesRead: Int,
    val detail: String
)

data class GithubDownloadOutcome(
    val ok: Boolean,
    val strategies: List<String>,
    val label: String,
    val error: String = ""
)

/**
 * Проверка реальной загрузки видео YouTube (256 КБ) + сканер всех стратегий + загрузчик с GitHub.
 * Портировано из основного приложения SmartDNS-ByeDPI:
 * - Независимый IPv4 UDP DNS (8.8.8.8 / 1.1.1.1 / 77.88.8.8 -> системный)
 * - Реальный поток googlevideo.com (InnerTube ANDROID_VR/IOS/WEB_EMBEDDED_PLAYER + HLS + watch CONSENT)
 * - Честный 2-уровневый резерв (redirector.googlevideo.com + медиа YouTube >= 64..256 КБ) для отсева 16КБ-обрыва ТСПУ.
 */
object TvYoutubeVideoProber {

    private const val TEST_HOST = TvStrategyCatalog.PROXY_HOST
    private const val TEST_PORT = TvStrategyCatalog.TEST_PORT
    private const val VIDEO_TARGET_BYTES = 262_144 // 256 КБ
    private const val VIDEO_MIN_OK_BYTES = 65_536  // 64 КБ (строго выше 16КБ-обрыва ТСПУ)
    private const val VIDEO_MIN_SPEED_KBPS = 35
    private const val URL_CACHE_TTL_MS = 180_000L

    private val TEST_VIDEO_IDS = listOf("jNQXAC9IVRw", "aqz-KE-bpKQ")
    private val HTML_ESCAPED_URL_RE = Regex("\"url\":\"(https:\\\\/\\\\/[^\"]*googlevideo\\.com\\\\/videoplayback[^\"]*)\"")
    private val HTML_PLAIN_URL_RE = Regex("\"url\":\"(https://[^\"]*googlevideo\\.com/videoplayback[^\"]*)\"")
    private val HTML_HLS_ESCAPED_RE = Regex("\"hlsManifestUrl\":\"(https:\\\\/\\\\/[^\"]*googlevideo\\.com[^\"]*)\"")
    private val HTML_HLS_PLAIN_RE = Regex("\"hlsManifestUrl\":\"(https://[^\"]*googlevideo\\.com[^\"]*)\"")

    private val dnsCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private val portSeq = AtomicInteger(0)
    private fun nextTestPort(): Int = TEST_PORT + (portSeq.getAndIncrement() % 10)

    private data class CachedVideoStream(
        val url: String,
        val userAgent: String,
        val fetchedAtMs: Long,
        val isHls: Boolean = false
    )

    private val dohHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun queryDohA(domain: String): List<InetAddress> {
        val urls = listOf(
            "https://dns.google/resolve?name=$domain&type=A",
            "https://1.1.1.1/dns-query?name=$domain&type=A"
        )
        for (u in urls) {
            try {
                val req = Request.Builder()
                    .url(u)
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                dohHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string().orEmpty()
                    val ans = JSONObject(body).optJSONArray("Answer") ?: return@use
                    val ips = mutableListOf<InetAddress>()
                    for (i in 0 until ans.length()) {
                        val item = ans.optJSONObject(i) ?: continue
                        if (item.optInt("type", 0) == 1) {
                            val ip = item.optString("data", "").trim()
                            if (ip.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) && !ip.startsWith("127.") && !ip.startsWith("0.")) {
                                ips.add(InetAddress.getByName(ip))
                            }
                        }
                    }
                    if (ips.isNotEmpty()) return ips
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private val cleanIpv4Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val host = hostname.trim().lowercase()
            val now = System.currentTimeMillis()
            dnsCache[host]?.let { (ts, list) ->
                if (now - ts < 120_000L && list.isNotEmpty()) return list
            }
            val dohIps = queryDohA(host)
            if (dohIps.isNotEmpty()) {
                dnsCache[host] = now to dohIps
                return dohIps
            }
            for (srv in listOf("8.8.8.8", "1.1.1.1", "77.88.8.8")) {
                val ips = queryUdpA(srv, host, 800).filter {
                    val a = it.hostAddress ?: ""
                    !a.startsWith("127.") && !a.startsWith("0.")
                }
                if (ips.isNotEmpty()) {
                    dnsCache[host] = now to ips
                    return ips
                }
            }
            val sysAll = InetAddress.getAllByName(host).toList()
            val v4 = sysAll.filterIsInstance<Inet4Address>()
            val chosen = if (v4.isNotEmpty()) v4 else sysAll
            if (chosen.isEmpty()) throw UnknownHostException("Cannot resolve $host")
            dnsCache[host] = now to chosen
            return chosen
        }
    }

    private fun queryUdpA(dnsServer: String, domain: String, timeoutMs: Int): List<InetAddress> {
        return try {
            val out = ByteArrayOutputStream(64)
            out.write(0x3A); out.write(0x7F)
            out.write(0x01); out.write(0x00)
            out.write(0x00); out.write(0x01)
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            for (label in domain.split('.')) {
                if (label.isEmpty()) continue
                val lb = label.toByteArray(Charsets.US_ASCII)
                out.write(lb.size)
                out.write(lb)
            }
            out.write(0x00)
            out.write(0x00); out.write(0x01)
            out.write(0x00); out.write(0x01)
            val req = out.toByteArray()

            var result: List<InetAddress> = emptyList()
            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                s.send(DatagramPacket(req, req.size, InetAddress.getByName(dnsServer), 53))
                val rx = ByteArray(512)
                val rp = DatagramPacket(rx, rx.size)
                s.receive(rp)
                result = parseDnsA(rx, rp.length)
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseDnsA(buf: ByteArray, len: Int): List<InetAddress> {
        if (len < 12) return emptyList()
        val qdCount = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
        val anCount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
        if (anCount <= 0) return emptyList()
        var pos = 12
        fun skipName() {
            var guard = 0
            while (pos < len && guard++ < 64) {
                val b = buf[pos].toInt() and 0xFF
                if (b == 0) { pos++; return }
                if ((b and 0xC0) == 0xC0) { pos += 2; return }
                pos += 1 + b
            }
        }
        for (i in 0 until qdCount) {
            skipName()
            pos += 4
            if (pos > len) return emptyList()
        }
        val res = mutableListOf<InetAddress>()
        for (i in 0 until anCount) {
            if (pos >= len) break
            skipName()
            if (pos + 10 > len) break
            val rType = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val rdLen = ((buf[pos + 8].toInt() and 0xFF) shl 8) or (buf[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLen > len) break
            if (rType == 1 && rdLen == 4) {
                res.add(InetAddress.getByAddress(byteArrayOf(buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3])))
            }
            pos += rdLen
        }
        return res
    }

    private fun buildSocksClient(port: Int, readTimeoutSec: Long = 5L): OkHttpClient {
        return OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(TEST_HOST, port)))
            .dns(cleanIpv4Dns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun runTvNetworkDiagnostics(context: Context, sni: String): String {
        val sb = StringBuilder()
        val nowStr = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
        sb.appendLine("Время на ТВ: $nowStr")

        for (h in listOf("youtube.com", "redirector.googlevideo.com")) {
            val sysIp = try { InetAddress.getByName(h).hostAddress } catch (e: Exception) { "ERR:${e.javaClass.simpleName}" }
            val dohIp = queryDohA(h).firstOrNull()?.hostAddress ?: "ERR"
            sb.appendLine("DNS $h:")
            sb.appendLine("  Системный=$sysIp | DoH=$dohIp")
        }

        val direct = OkHttpClient.Builder()
            .dns(cleanIpv4Dns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        sb.appendLine("Прямой доступ (без ByeDPI):")
        for (u in listOf("https://google.com/generate_204", "https://i.ytimg.com/generate_204", "https://youtube.com/")) {
            val r = try {
                direct.newCall(Request.Builder().url(u).get().build()).execute().use { "HTTP ${it.code}" }
            } catch (e: Exception) {
                "${e.javaClass.simpleName}: ${e.message?.take(40)}"
            }
            sb.appendLine("  ${u.removePrefix("https://").substringBefore("/")}: $r")
        }

        sb.appendLine("Тест движка ByeDPI (ciadpi):")
        for (cmd in listOf("-s1", "-o1 -r-5+se -a1", "-d1 -s3+s -a1")) {
            val port = nextTestPort()
            val argv = TvStrategyCatalog.buildArgv(cmd, TEST_HOST, port, sni, false)
            val cli = TvTestClient(context)
            try {
                val (ok, err) = cli.startBlocking(argv, TEST_HOST, port)
                if (!ok) {
                    sb.appendLine("  [$cmd] НЕ ЗАПУСТИЛСЯ: $err")
                    continue
                }
                val socks = buildSocksClient(port, readTimeoutSec = 4L)
                val ytRes = try {
                    socks.newCall(Request.Builder().url("https://youtube.com/").get().build()).execute().use { "YT HTTP ${it.code}" }
                } catch (e: Exception) {
                    "YT ${e.javaClass.simpleName}: ${e.message?.take(36)}"
                }
                val gvRes = try {
                    socks.newCall(Request.Builder().url("https://redirector.googlevideo.com/report_mapping").get().build()).execute().use { "GV HTTP ${it.code}" }
                } catch (e: Exception) {
                    "GV ${e.javaClass.simpleName}: ${e.message?.take(36)}"
                }
                sb.appendLine("  [$cmd] $ytRes | $gvRes")
            } finally {
                cli.stopBlocking()
            }
        }
        return sb.toString().trim()
    }

    fun downloadStrategiesFromGithub(
        context: Context,
        sources: List<TvStrategyCatalog.GithubStrategySource>,
        customUrl: String? = null
    ): GithubDownloadOutcome {
        val directClient = OkHttpClient.Builder()
            .dns(cleanIpv4Dns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val socksClient = if (TvLiteAntiKill.getRunningServiceMode(context) != null) {
            OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(TvStrategyCatalog.PROXY_HOST, TvStrategyCatalog.PROXY_PORT)))
                .dns(cleanIpv4Dns)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        } else null

        fun fetchText(url: String): String? {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "ByeDPI-TV-Lite/2.0")
                .header("Accept", "text/plain, */*")
                .get()
                .build()
            for (cli in listOfNotNull(directClient, socksClient)) {
                try {
                    cli.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val b = resp.body?.string().orEmpty()
                            if (b.isNotBlank()) return b
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return null
        }

        val collected = LinkedHashSet<String>()
        if (!customUrl.isNullOrBlank()) {
            val norm = TvStrategyCatalog.normalizeGithubRawUrl(customUrl)
            val txt = fetchText(norm) ?: return GithubDownloadOutcome(false, emptyList(), "GitHub URL", "Не удалось скачать $norm")
            val parsed = TvStrategyCatalog.prioritizeForYoutube(TvStrategyCatalog.parseStrategiesText(txt))
            return if (parsed.isNotEmpty()) {
                GithubDownloadOutcome(true, parsed, "GitHub URL (${parsed.size})")
            } else {
                GithubDownloadOutcome(false, emptyList(), "GitHub URL", "По ссылке не найдено валидных команд ByeDPI")
            }
        }

        var okCount = 0
        for (src in sources) {
            for (u in src.urls) {
                val txt = fetchText(u)
                if (txt != null) {
                    val parsed = TvStrategyCatalog.parseStrategiesText(txt)
                    if (parsed.isNotEmpty()) {
                        collected.addAll(parsed)
                        okCount++
                        break
                    }
                }
            }
        }
        if (collected.isNotEmpty() && sources.size > 1) {
            collected.addAll(TvStrategyCatalog.YOUTUBE_CURATED_EXTRA)
        }
        val prioritized = TvStrategyCatalog.prioritizeForYoutube(collected.toList())
        val label = if (sources.size > 1) {
            "GitHub YouTube (${prioritized.size})"
        } else {
            "${sources.firstOrNull()?.title?.substringBefore(" (") ?: "GitHub"} (${prioritized.size})"
        }
        return if (prioritized.isNotEmpty()) {
            GithubDownloadOutcome(true, prioritized, label)
        } else {
            GithubDownloadOutcome(false, emptyList(), label, "Не удалось скачать стратегии с GitHub (проверьте сеть)")
        }
    }

    /**
     * Полный перебор всех стратегий по YouTube/GoogleVideo сайтам через изолированный :native_test.
     */
    fun scanAllStrategies(
        context: Context,
        strategies: List<String>,
        sni: String,
        enhanceByeByeDpi: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (done: Int, total: Int, status: String, partial: List<TvStrategyResult>) -> Unit
    ): List<TvStrategyResult> {
        val sites = TvStrategyCatalog.loadYoutubeTestSites(context)
        val results = mutableListOf<TvStrategyResult>()
        val total = strategies.size

        for ((idx, cmd) in strategies.withIndex()) {
            if (cancelFlag.get()) break
            val num = idx + 1
            onProgress(idx, total, "Тест $num/$total · проверка сайтов YouTube…", results.toList())

            val r = testSingleStrategySitesAndOptionalVideo(
                context = context,
                index = num,
                command = cmd,
                sites = sites,
                sni = sni,
                enhanceByeByeDpi = enhanceByeByeDpi,
                checkVideo = false,
                cachedStream = null,
                cancelFlag = cancelFlag
            ).first
            results.add(r)
            val working = results.count { it.passedCount > 0 }
            onProgress(num, total, "Проверено $num/$total · рабочих: $working · текущая: ${r.passedCount}/${r.totalCount}", results.toList())
        }
        return TvStrategyCatalog.sortResults(results)
    }

    /**
     * Полная проверка ОДНОЙ стратегии: сайты YouTube + реальная загрузка 256 КБ видео.
     */
    fun testSingleStrategyFull(
        context: Context,
        index: Int,
        command: String,
        sni: String,
        enhanceByeByeDpi: Boolean,
        cancelFlag: AtomicBoolean,
        onStatus: (String) -> Unit
    ): TvStrategyResult {
        val sites = TvStrategyCatalog.loadYoutubeTestSites(context)
        onStatus("Запуск изолированного теста ByeDPI (:native_test)…")
        return testSingleStrategySitesAndOptionalVideo(
            context = context,
            index = index,
            command = command,
            sites = sites,
            sni = sni,
            enhanceByeByeDpi = enhanceByeByeDpi,
            checkVideo = true,
            cachedStream = null,
            cancelFlag = cancelFlag,
            onStatus = onStatus
        ).first
    }

    /**
     * Массовая проверка загрузки видео YouTube (256 КБ) по топ-20 стратегиям из списка.
     */
    fun verifyListForYoutubeVideo(
        context: Context,
        list: List<TvStrategyResult>,
        sni: String,
        enhanceByeByeDpi: Boolean,
        cancelFlag: AtomicBoolean,
        maxToCheck: Int = 20,
        onProgress: (done: Int, total: Int, updated: List<TvStrategyResult>, status: String) -> Unit
    ): List<TvStrategyResult> {
        val mutable = list.toMutableList()
        if (mutable.isEmpty()) return mutable
        val hasScan = mutable.any { it.totalCount > 0 }
        val indices = mutable.indices.filter { !hasScan || mutable[it].passedCount > 0 }.take(maxToCheck)
        if (indices.isEmpty()) return mutable

        var cachedStream: CachedVideoStream? = null
        var okCnt = 0
        val total = indices.size

        for ((step, pos) in indices.withIndex()) {
            if (cancelFlag.get()) break
            val ev = mutable[pos]
            onProgress(step, total, mutable.toList(), "🎬 Видео ${step + 1}/$total · стратегия №${pos + 1}…")

            val (res, freshCache) = probeVideoForCommand(
                context = context,
                command = ev.command,
                sni = sni,
                enhanceByeByeDpi = enhanceByeByeDpi,
                cachedStream = cachedStream,
                cancelFlag = cancelFlag
            )
            if (freshCache != null) cachedStream = freshCache
            if (cancelFlag.get()) break

            if (res.ok) okCnt++
            mutable[pos] = ev.copy(
                ytVideoStatus = if (res.ok) 1 else -1,
                ytVideoSpeedKbps = if (res.ok) res.speedKbps else 0,
                ytVideoDetail = res.detail
            )
            val mark = if (res.ok) "✓ ВИДЕО OK (${res.speedKbps} КБ/с)" else "✖ ${res.detail}"
            onProgress(step + 1, total, mutable.toList(), "🎬 ${step + 1}/$total · видео OK: $okCnt · №${pos + 1}: $mark")
        }
        return TvStrategyCatalog.sortResults(mutable)
    }

    private fun testSingleStrategySitesAndOptionalVideo(
        context: Context,
        index: Int,
        command: String,
        sites: List<String>,
        sni: String,
        enhanceByeByeDpi: Boolean,
        checkVideo: Boolean,
        cachedStream: CachedVideoStream?,
        cancelFlag: AtomicBoolean,
        onStatus: ((String) -> Unit)? = null
    ): Pair<TvStrategyResult, CachedVideoStream?> {
        val testPort = nextTestPort()
        val argv = TvStrategyCatalog.buildArgv(command, TEST_HOST, testPort, sni, enhanceByeByeDpi)
        val client = TvTestClient(context)
        try {
            val (started, err) = client.startBlocking(argv, TEST_HOST, testPort)
            if (!started || cancelFlag.get()) {
                return TvStrategyResult(
                    index = index,
                    command = command,
                    passedCount = 0,
                    totalCount = sites.size,
                    avgPingMs = 9999,
                    ytVideoStatus = if (checkVideo) -1 else 0,
                    ytVideoDetail = if (cancelFlag.get()) "отменено" else err
                ) to cachedStream
            }

            val http = buildSocksClient(testPort, readTimeoutSec = 5L)
            onStatus?.invoke("Проверка ${sites.size} доменов YouTube/GoogleVideo…")

            val pings = IntArray(sites.size) { -1 }
            val exec = Executors.newFixedThreadPool(minOf(6, maxOf(1, sites.size)))
            try {
                val tasks = sites.mapIndexed { i, host ->
                    Callable {
                        if (cancelFlag.get()) return@Callable
                        pings[i] = probeSiteViaSocks(http, host, cancelFlag)
                    }
                }
                exec.invokeAll(tasks, 10, TimeUnit.SECONDS)
            } finally {
                exec.shutdownNow()
            }

            val okPings = pings.filter { it > 0 }
            val avgPing = if (okPings.isNotEmpty()) okPings.average().toInt() else 9999

            var ytStatus = 0
            var ytSpeed = 0
            var ytDetail = ""
            var newCache = cachedStream

            if (checkVideo && !cancelFlag.get()) {
                onStatus?.invoke("Сайты ${okPings.size}/${sites.size} · качаю 256 КБ видео YouTube…")
                val (vRes, c2) = probeVideoWithFallback(http, cachedStream, cancelFlag)
                newCache = c2
                ytStatus = if (vRes.ok) 1 else -1
                ytSpeed = if (vRes.ok) vRes.speedKbps else 0
                ytDetail = vRes.detail
            }

            return TvStrategyResult(
                index = index,
                command = command,
                passedCount = okPings.size,
                totalCount = sites.size,
                avgPingMs = avgPing,
                ytVideoStatus = ytStatus,
                ytVideoSpeedKbps = ytSpeed,
                ytVideoDetail = ytDetail
            ) to newCache
        } finally {
            client.stopBlocking()
        }
    }

    private fun probeVideoForCommand(
        context: Context,
        command: String,
        sni: String,
        enhanceByeByeDpi: Boolean,
        cachedStream: CachedVideoStream?,
        cancelFlag: AtomicBoolean
    ): Pair<YtVideoOutcome, CachedVideoStream?> {
        val testPort = nextTestPort()
        val argv = TvStrategyCatalog.buildArgv(command, TEST_HOST, testPort, sni, enhanceByeByeDpi)
        val client = TvTestClient(context)
        try {
            val (started, err) = client.startBlocking(argv, TEST_HOST, testPort)
            if (!started || cancelFlag.get()) {
                return YtVideoOutcome(false, 0, 0, 0, if (cancelFlag.get()) "отменено" else err) to cachedStream
            }
            val http = buildSocksClient(testPort, readTimeoutSec = 5L)
            return probeVideoWithFallback(http, cachedStream, cancelFlag)
        } finally {
            client.stopBlocking()
        }
    }

    private fun probeSiteViaSocks(http: OkHttpClient, host: String, cancelFlag: AtomicBoolean): Int {
        val t0 = System.nanoTime()
        return try {
            val req = Request.Builder()
                .url("https://$host/")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36")
                .header("Connection", "close")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                val stream = resp.body?.byteStream()
                var readBytes = 0
                if (stream != null) {
                    val buf = ByteArray(4096)
                    while (readBytes < 24_576 && !cancelFlag.get()) {
                        val n = try { stream.read(buf) } catch (_: Exception) { break }
                        if (n <= 0) break
                        readBytes += n
                    }
                }
                if (resp.code in 200..499) maxOf(1, ((System.nanoTime() - t0) / 1_000_000L).toInt()) else -1
            }
        } catch (_: Exception) {
            -1
        }
    }

    private fun probeVideoWithFallback(
        http: OkHttpClient,
        cachedStream: CachedVideoStream?,
        cancelFlag: AtomicBoolean
    ): Pair<YtVideoOutcome, CachedVideoStream?> {
        val now = System.currentTimeMillis()
        var stream = cachedStream?.takeIf { (now - it.fetchedAtMs) < URL_CACHE_TTL_MS }
        if (stream == null) {
            stream = fetchLiveYoutubeStream(http, cancelFlag)
        }
        if (stream != null) {
            var res = downloadVideoChunk(http, stream, cancelFlag)
            if (!res.ok && cachedStream != null && (res.detail.contains("403") || res.detail.contains("410"))) {
                val refreshed = fetchLiveYoutubeStream(http, cancelFlag)
                if (refreshed != null) {
                    stream = refreshed
                    res = downloadVideoChunk(http, refreshed, cancelFlag)
                }
            }
            if (res.ok || res.detail.contains("обрыв") || res.detail.contains("медленно") || res.detail.contains("недогруз")) {
                return res to stream
            }
        }
        if (cancelFlag.get()) return YtVideoOutcome(false, 0, 0, 0, "отменено") to stream
        return probeGgcAndHeavyMediaFallback(http, cancelFlag) to stream
    }

    private fun probeGgcAndHeavyMediaFallback(http: OkHttpClient, cancelFlag: AtomicBoolean): YtVideoOutcome {
        val ua = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36"
        var ggcOk = false
        var ggcPing = 0
        var ggcHost: String? = null
        var lastGgcErr = ""
        val t0 = System.nanoTime()
        try {
            val req = Request.Builder()
                .url("https://redirector.googlevideo.com/report_mapping")
                .header("User-Agent", ua)
                .header("Connection", "close")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.code in 200..499) {
                    ggcOk = true
                    ggcPing = maxOf(1, ((System.nanoTime() - t0) / 1_000_000L).toInt())
                    val body = resp.body?.string().orEmpty()
                    Regex("""(sn-[a-z0-9-]+)""").find(body)?.let { m ->
                        ggcHost = "rr1---${m.groupValues[1]}.googlevideo.com"
                    }
                } else {
                    lastGgcErr = "HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            lastGgcErr = "${e.javaClass.simpleName}: ${e.message?.take(32) ?: ""}"
        }

        if (!ggcOk && !cancelFlag.get()) {
            val t1 = System.nanoTime()
            try {
                val req = Request.Builder()
                    .url("https://manifest.googlevideo.com/generate_204")
                    .header("User-Agent", ua)
                    .header("Connection", "close")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.code in 200..499) {
                        ggcOk = true
                        ggcPing = maxOf(1, ((System.nanoTime() - t1) / 1_000_000L).toInt())
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (!ggcOk) {
            val cause = lastGgcErr.ifBlank { "нет связи с googlevideo.com" }
            return YtVideoOutcome(false, 0, 0, 0, "googlevideo: $cause")
        }

        if (!ggcHost.isNullOrBlank() && !cancelFlag.get()) {
            try {
                val req = Request.Builder()
                    .url("https://$ggcHost/generate_204")
                    .header("User-Agent", ua)
                    .header("Connection", "close")
                    .get()
                    .build()
                http.newCall(req).execute().use { }
            } catch (_: Exception) {
                return YtVideoOutcome(false, ggcPing, 0, 0, "обрыв на узле GGC")
            }
        }

        val mediaUrls = listOf(
            "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg",
            "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            "https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg"
        )
        var totalBytes = 0
        val dlStart = System.nanoTime()
        for (u in mediaUrls) {
            if (totalBytes >= VIDEO_TARGET_BYTES || cancelFlag.get()) break
            try {
                val req = Request.Builder()
                    .url(u)
                    .header("User-Agent", ua)
                    .header("Accept-Encoding", "identity")
                    .header("Cookie", "CONSENT=YES+cb.20240101-01-p0.en+FX+999")
                    .header("Connection", "close")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.code in 200..299) {
                        val st = resp.body?.byteStream() ?: return@use
                        val buf = ByteArray(8192)
                        val deadline = dlStart + 6_500_000_000L
                        while (totalBytes < VIDEO_TARGET_BYTES && System.nanoTime() < deadline && !cancelFlag.get()) {
                            val n = try { st.read(buf) } catch (_: Exception) { break }
                            if (n <= 0) break
                            totalBytes += n
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val dlMs = maxOf(1L, (System.nanoTime() - dlStart) / 1_000_000L)
        val speedKbps = ((totalBytes.toLong() * 1000L) / dlMs / 1024L).toInt()
        val kb = totalBytes / 1024

        return when {
            totalBytes >= VIDEO_MIN_OK_BYTES && speedKbps >= VIDEO_MIN_SPEED_KBPS ->
                YtVideoOutcome(true, ggcPing, speedKbps, totalBytes, "Видео/GGC OK: ${kb}КБ · ${speedKbps}КБ/с · ${ggcPing}мс")
            totalBytes in 1..24_576 ->
                YtVideoOutcome(false, ggcPing, speedKbps, totalBytes, "обрыв ТСПУ на ${kb}КБ")
            totalBytes < VIDEO_MIN_OK_BYTES ->
                YtVideoOutcome(false, ggcPing, speedKbps, totalBytes, "недогруз ${kb}КБ (${speedKbps}КБ/с)")
            else ->
                YtVideoOutcome(false, ggcPing, speedKbps, totalBytes, "медленно: ${speedKbps}КБ/с")
        }
    }

    private fun fetchLiveYoutubeStream(http: OkHttpClient, cancelFlag: AtomicBoolean): CachedVideoStream? {
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val clients = listOf(
            Triple("28", "1.62.27", """{"clientName":"ANDROID_VR","clientVersion":"1.62.27","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"}"""),
            Triple("5", "20.10.4", """{"clientName":"IOS","clientVersion":"20.10.4","deviceMake":"Apple","deviceModel":"iPhone16,2","osName":"iPhone","osVersion":"18.3.2.22D82","hl":"en","gl":"US"}""")
        )
        val uas = listOf(
            "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L) gzip",
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"
        )
        val endpoints = listOf(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
        )
        for (vid in TEST_VIDEO_IDS) {
            if (cancelFlag.get()) return null
            for (ci in clients.indices) {
                val (cid, cver, cjson) = clients[ci]
                val ua = uas[ci]
                val body = """{"videoId":"$vid","context":{"client":$cjson},"contentCheckOk":true,"racyCheckOk":true}"""
                for (ep in endpoints) {
                    if (cancelFlag.get()) return null
                    try {
                        val req = Request.Builder()
                            .url(ep)
                            .header("User-Agent", ua)
                            .header("Content-Type", "application/json")
                            .header("Origin", "https://www.youtube.com")
                            .header("X-YouTube-Client-Name", cid)
                            .header("X-YouTube-Client-Version", cver)
                            .post(body.toRequestBody(jsonMedia))
                            .build()
                        http.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val raw = resp.body?.string().orEmpty()
                                extractPlaybackUrl(raw)?.let { return CachedVideoStream(it, ua, System.currentTimeMillis(), false) }
                                extractHlsUrl(raw)?.let { hls ->
                                    resolveHlsSegment(http, hls, ua)?.let { seg ->
                                        return CachedVideoStream(seg, ua, System.currentTimeMillis(), true)
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val webUa = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36"
        try {
            val req = Request.Builder()
                .url("https://www.youtube.com/watch?v=${TEST_VIDEO_IDS.first()}")
                .header("User-Agent", webUa)
                .header("Cookie", "CONSENT=YES+cb.20240101-01-p0.en+FX+999")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val html = resp.body?.string().orEmpty()
                    val m = HTML_ESCAPED_URL_RE.find(html) ?: HTML_PLAIN_URL_RE.find(html)
                    if (m != null) {
                        val cleaned = m.groupValues[1].replace("\\u0026", "&").replace("\\/", "/")
                        if (cleaned.startsWith("https://")) return CachedVideoStream(cleaned, webUa, System.currentTimeMillis())
                    }
                    val mh = HTML_HLS_ESCAPED_RE.find(html) ?: HTML_HLS_PLAIN_RE.find(html)
                    if (mh != null) {
                        val hls = mh.groupValues[1].replace("\\u0026", "&").replace("\\/", "/")
                        resolveHlsSegment(http, hls, webUa)?.let { return CachedVideoStream(it, webUa, System.currentTimeMillis(), true) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun resolveHlsSegment(http: OkHttpClient, masterUrl: String, ua: String): String? {
        return try {
            val r1 = Request.Builder().url(masterUrl).header("User-Agent", ua).get().build()
            val variant = http.newCall(r1).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string().orEmpty().lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("https://") && it.contains("googlevideo.com") }
            } ?: return null
            val r2 = Request.Builder().url(variant).header("User-Agent", ua).get().build()
            http.newCall(r2).execute().use { resp ->
                if (!resp.isSuccessful) return variant
                resp.body?.string().orEmpty().lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("https://") && it.contains("googlevideo.com") } ?: variant
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractPlaybackUrl(raw: String): String? {
        if (raw.isBlank()) return null
        return try {
            val sd = JSONObject(raw).optJSONObject("streamingData") ?: return null
            val arrays = listOfNotNull(sd.optJSONArray("formats"), sd.optJSONArray("adaptiveFormats"))
            var fallback: String? = null
            for (arr in arrays) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val u = item.optString("url", "").trim()
                    if (u.startsWith("https://") && u.contains("googlevideo.com/videoplayback")) {
                        if (item.optString("mimeType", "").startsWith("video/")) return u
                        if (fallback == null) fallback = u
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    private fun extractHlsUrl(raw: String): String? {
        if (raw.isBlank()) return null
        return try {
            val hls = JSONObject(raw).optJSONObject("streamingData")?.optString("hlsManifestUrl", "").orEmpty().trim()
            if (hls.startsWith("https://") && hls.contains("googlevideo.com")) hls else null
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadVideoChunk(http: OkHttpClient, stream: CachedVideoStream, cancelFlag: AtomicBoolean): YtVideoOutcome {
        val url = if (stream.isHls || stream.url.contains("range=")) stream.url
        else "${stream.url}${if (stream.url.contains("?")) "&" else "?"}range=0-${VIDEO_TARGET_BYTES - 1}"

        val t0 = System.nanoTime()
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", stream.userAgent)
                .header("Connection", "close")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) {
                    return YtVideoOutcome(false, 0, 0, 0, "googlevideo HTTP ${resp.code}")
                }
                val ttfb = maxOf(1, ((System.nanoTime() - t0) / 1_000_000L).toInt())
                val st = resp.body?.byteStream() ?: return YtVideoOutcome(false, ttfb, 0, 0, "пустой поток")
                val buf = ByteArray(8192)
                var totalRead = 0
                val dlStart = System.nanoTime()
                val deadline = dlStart + 6_500_000_000L
                while (totalRead < VIDEO_TARGET_BYTES && System.nanoTime() < deadline && !cancelFlag.get()) {
                    val n = try { st.read(buf) } catch (_: Exception) { break }
                    if (n <= 0) break
                    totalRead += n
                }
                val dlMs = maxOf(1L, (System.nanoTime() - dlStart) / 1_000_000L)
                val speed = ((totalRead.toLong() * 1000L) / dlMs / 1024L).toInt()
                val kb = totalRead / 1024
                when {
                    totalRead >= VIDEO_MIN_OK_BYTES && speed >= VIDEO_MIN_SPEED_KBPS ->
                        YtVideoOutcome(true, ttfb, speed, totalRead, "Видео OK: ${kb}КБ · ${speed}КБ/с · ${ttfb}мс")
                    totalRead in 1..24_576 ->
                        YtVideoOutcome(false, ttfb, speed, totalRead, "обрыв ТСПУ на ${kb}КБ")
                    totalRead < VIDEO_MIN_OK_BYTES ->
                        YtVideoOutcome(false, ttfb, speed, totalRead, "недогруз ${kb}КБ (${speed}КБ/с)")
                    else ->
                        YtVideoOutcome(false, ttfb, speed, totalRead, "медленно: ${speed}КБ/с")
                }
            }
        } catch (e: Exception) {
            YtVideoOutcome(false, 0, 0, 0, "обрыв: ${e.javaClass.simpleName}")
        }
    }
}
