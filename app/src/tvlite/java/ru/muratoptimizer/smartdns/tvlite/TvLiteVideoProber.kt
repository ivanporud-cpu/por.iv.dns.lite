package ru.muratoptimizer.smartdns.tvlite

import android.content.Context
import android.os.Build
import org.json.JSONObject
import ru.muratoptimizer.smartdns.DiagLogger
import ru.muratoptimizer.smartdns.dpi.DpiNativeClient
import ru.muratoptimizer.smartdns.dpi.DpiTestProxyService
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class VideoProbeOutcome(
    val ok: Boolean,
    val ttfbMs: Int,
    val speedKbps: Int,
    val bytesRead: Int,
    val detail: String
)

/**
 * Сверхлёгкий тестер реальной загрузки видео YouTube без OkHttp (чистые Socket + SSLSocketFactory):
 * - Получает живой URL видеопотока googlevideo.com/videoplayback через InnerTube API.
 * - Скачивает реальный кусок видеопотока 256 КБ (&range=0-262143) через тестируемый SOCKS5-прокси.
 * - Отсеивает 16КБ-обрывы ТСПУ и бесконечную загрузку (требует >= 64 КБ и >= 35 КБ/с).
 */
object TvLiteVideoProber {

    private const val TEST_HOST = "127.0.0.1"
    private const val TEST_PORT = 1085
    private const val VIDEO_TARGET_BYTES = 262_144
    private const val VIDEO_MIN_OK_BYTES = 65_536
    private const val VIDEO_MIN_SPEED_KBPS = 35
    private const val URL_CACHE_TTL_MS = 180_000L

    private val TEST_VIDEO_IDS = listOf("jNQXAC9IVRw", "aqz-KE-bpKQ")
    private val HTML_ESC_RE = Regex("\"url\":\"(https:\\\\/\\\\/[^\"]*googlevideo\\.com\\\\/videoplayback[^\"]*)\"")
    private val HTML_PLAIN_RE = Regex("\"url\":\"(https://[^\"]*googlevideo\\.com/videoplayback[^\"]*)\"")

    data class CachedStream(
        val url: String,
        val userAgent: String,
        val fetchedAtMs: Long
    )

    @Volatile
    private var sharedCachedStream: CachedStream? = null

    fun clearCachedStream() {
        sharedCachedStream = null
    }

    /**
     * Быстрая проверка реальной загрузки видео через уже запущенный локальный SOCKS5 (127.0.0.1:1080).
     */
    fun probeActiveSocks5(
        host: String = "127.0.0.1",
        port: Int = 1080,
        cancelFlag: AtomicBoolean = AtomicBoolean(false)
    ): VideoProbeOutcome {
        val now = System.currentTimeMillis()
        var stream = sharedCachedStream?.takeIf { (now - it.fetchedAtMs) < URL_CACHE_TTL_MS }
        if (stream == null) {
            stream = fetchVideoStreamViaSocks(host, port, cancelFlag)
            if (stream == null) {
                return VideoProbeOutcome(false, 0, 0, 0, "нет доступа к YouTube API через $host:$port")
            }
            sharedCachedStream = stream
        }
        var res = downloadChunkViaSocks(host, port, stream, cancelFlag)
        if (!res.ok && (res.detail.contains("HTTP 403") || res.detail.contains("HTTP 410"))) {
            val fresh = fetchVideoStreamViaSocks(host, port, cancelFlag)
            if (fresh != null) {
                sharedCachedStream = fresh
                res = downloadChunkViaSocks(host, port, fresh, cancelFlag)
            }
        }
        return res
    }

    /**
     * Проверка локального MiniDNS (127.0.0.1:1053):
     * подтверждает, что A-запрос youtube.com отвечает и (если включено) AAAA (IPv6) реально режется.
     */
    fun verifyMiniDnsPort(port: Int = 1053, expectBlockAaaa: Boolean): Pair<Boolean, String> {
        val aOk = sendSimpleUdpDnsQuery("127.0.0.1", port, "youtube.com", qType = 1, timeoutMs = 1800)
        if (aOk < 0) return false to "MiniDNS:$port не ответил на A-запрос"
        if (expectBlockAaaa) {
            val aaaaAns = sendSimpleUdpDnsQuery("127.0.0.1", port, "youtube.com", qType = 28, timeoutMs = 1200)
            if (aaaaAns > 0) return false to "MiniDNS:$port пропустил AAAA ($aaaaAns)"
        }
        return true to "DNS OK (A=$aOk)"
    }

    /**
     * Проверка одной стратегии ByeDPI в изолированном процессе :native_test (порт 1085).
     */
    fun probeStrategyIsolated(
        context: Context,
        command: String,
        sni: String,
        cancelFlag: AtomicBoolean
    ): VideoProbeOutcome {
        val argv = TvLiteStrategies.buildByeDpiArgv(
            command = command,
            host = TEST_HOST,
            port = TEST_PORT,
            sni = sni
        )
        val client = DpiNativeClient(context, DpiTestProxyService::class.java, ":native_test")
        try {
            val (started, err) = client.startBlocking(
                args = argv,
                host = TEST_HOST,
                port = TEST_PORT,
                dnsRedirectPort = 0,
                blockQuic = false,
                tgRelayPort = 0,
                tunFd = null,
                timeoutMs = 5_000L
            )
            if (!started || cancelFlag.get()) {
                return VideoProbeOutcome(false, 0, 0, 0, "старт ByeDPI: $err")
            }
            return probeActiveSocks5(TEST_HOST, TEST_PORT, cancelFlag)
        } catch (e: Exception) {
            return VideoProbeOutcome(false, 0, 0, 0, "${e.javaClass.simpleName}: ${e.message?.take(32)}")
        } finally {
            try { client.stopBlocking() } catch (_: Exception) {}
        }
    }

    fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int = 700): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // ==================== Pure-Socket SOCKS5 + TLS HTTP/1.1 ====================

    private fun openTlsViaSocks5(
        socksHost: String,
        socksPort: Int,
        dstHost: String,
        dstPort: Int,
        connectTimeoutMs: Int = 3200,
        readTimeoutMs: Int = 4500
    ): Pair<Socket, SSLSocket> {
        val ipv4 = resolveIpv4(dstHost)
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(socksHost, socksPort), minOf(connectTimeoutMs, 2000))
            raw.soTimeout = connectTimeoutMs

            val out = raw.getOutputStream()
            val inp = DataInputStream(raw.getInputStream())

            // SOCKS5 greeting (no auth)
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            if (inp.readUnsignedByte() != 0x05 || inp.readUnsignedByte() != 0x00) {
                throw IllegalStateException("SOCKS5 greeting failed")
            }

            // SOCKS5 CONNECT (IPv4 если смогли отрезолвить, иначе DOMAINNAME)
            val req = if (ipv4 != null && ipv4.size == 4) {
                byteArrayOf(
                    0x05, 0x01, 0x00, 0x01,
                    ipv4[0], ipv4[1], ipv4[2], ipv4[3],
                    ((dstPort shr 8) and 0xFF).toByte(),
                    (dstPort and 0xFF).toByte()
                )
            } else {
                val hb = dstHost.toByteArray(Charsets.US_ASCII)
                val b = ByteArray(7 + hb.size)
                b[0] = 0x05; b[1] = 0x01; b[2] = 0x00; b[3] = 0x03
                b[4] = hb.size.toByte()
                System.arraycopy(hb, 0, b, 5, hb.size)
                b[5 + hb.size] = ((dstPort shr 8) and 0xFF).toByte()
                b[6 + hb.size] = (dstPort and 0xFF).toByte()
                b
            }
            out.write(req)
            out.flush()

            val rVer = inp.readUnsignedByte()
            val rRep = inp.readUnsignedByte()
            inp.readUnsignedByte()
            val rAtyp = inp.readUnsignedByte()
            if (rVer != 0x05 || rRep != 0x00) {
                throw IllegalStateException("SOCKS5 CONNECT rep=$rRep")
            }
            when (rAtyp) {
                0x01 -> inp.readFully(ByteArray(6))
                0x04 -> inp.readFully(ByteArray(18))
                0x03 -> {
                    val l = inp.readUnsignedByte()
                    inp.readFully(ByteArray(l + 2))
                }
            }

            val sf = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = sf.createSocket(raw, dstHost, dstPort, true) as SSLSocket
            ssl.soTimeout = readTimeoutMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val p = ssl.sslParameters
                p.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = p
            }
            ssl.startHandshake()
            val sess = ssl.session
            if (!sess.isValid || !HttpsURLConnection.getDefaultHostnameVerifier().verify(dstHost, sess)) {
                try { ssl.close() } catch (_: Exception) {}
                throw IllegalStateException("TLS cert mismatch")
            }
            return raw to ssl
        } catch (e: Exception) {
            try { raw.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun resolveIpv4(host: String): ByteArray? {
        return try {
            val all = InetAddress.getAllByName(host)
            all.firstOrNull { it is Inet4Address }?.address
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchVideoStreamViaSocks(
        socksHost: String,
        socksPort: Int,
        cancelFlag: AtomicBoolean
    ): CachedStream? {
        val clients = listOf(
            Triple(
                "ANDROID_VR",
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                """{"clientName":"ANDROID_VR","clientVersion":"1.60.19","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"}"""
            ),
            Triple(
                "IOS",
                "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1 like Mac OS X)",
                """{"clientName":"IOS","clientVersion":"19.45.4","deviceMake":"Apple","deviceModel":"iPhone16,2","osName":"iPhone","osVersion":"18.1.0.22B83","hl":"en","gl":"US"}"""
            ),
            Triple(
                "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
                """{"clientName":"TVHTML5_SIMPLY_EMBEDDED_PLAYER","clientVersion":"2.0","hl":"en","gl":"US"}"""
            )
        )

        for (videoId in TEST_VIDEO_IDS) {
            if (cancelFlag.get()) return null
            for ((name, ua, clientJson) in clients) {
                if (cancelFlag.get()) return null
                try {
                    val bodyStr = if (name == "TVHTML5_SIMPLY_EMBEDDED_PLAYER") {
                        """{"videoId":"$videoId","context":{"client":$clientJson,"thirdParty":{"embedUrl":"https://www.youtube.com/"}},"contentCheckOk":true,"racyCheckOk":true}"""
                    } else {
                        """{"videoId":"$videoId","context":{"client":$clientJson},"contentCheckOk":true,"racyCheckOk":true}"""
                    }
                    val (code, respBody) = httpRequestViaSocks(
                        socksHost = socksHost,
                        socksPort = socksPort,
                        method = "POST",
                        urlStr = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false",
                        userAgent = ua,
                        postBody = bodyStr,
                        maxReadBytes = 512_000
                    )
                    if (code in 200..299 && respBody.isNotEmpty()) {
                        val url = extractPlaybackUrl(respBody)
                        if (url != null) {
                            return CachedStream(url, ua, System.currentTimeMillis())
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        // Резерв через HTML-страницу watch
        val webUa = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        try {
            val (code, html) = httpRequestViaSocks(
                socksHost = socksHost,
                socksPort = socksPort,
                method = "GET",
                urlStr = "https://www.youtube.com/watch?v=${TEST_VIDEO_IDS.first()}",
                userAgent = webUa,
                postBody = null,
                maxReadBytes = 512_000
            )
            if (code in 200..299) {
                val m = HTML_ESC_RE.find(html) ?: HTML_PLAIN_RE.find(html)
                if (m != null) {
                    val cleaned = m.groupValues[1]
                        .replace("\\u0026", "&")
                        .replace("\\/", "/")
                    if (cleaned.startsWith("https://")) {
                        return CachedStream(cleaned, webUa, System.currentTimeMillis())
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun httpRequestViaSocks(
        socksHost: String,
        socksPort: Int,
        method: String,
        urlStr: String,
        userAgent: String,
        postBody: String?,
        maxReadBytes: Int
    ): Pair<Int, String> {
        val uri = URI(urlStr)
        val host = uri.host ?: return -1 to ""
        val port = if (uri.port > 0) uri.port else 443
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (if (!uri.rawQuery.isNullOrEmpty()) "?${uri.rawQuery}" else "")
        val bodyBytes = postBody?.toByteArray(Charsets.UTF_8)

        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val pair = openTlsViaSocks5(socksHost, socksPort, host, port, 3200, 4500)
            raw = pair.first
            ssl = pair.second

            val sb = StringBuilder()
            sb.append("$method $path HTTP/1.1\r\n")
            sb.append("Host: $host\r\n")
            sb.append("User-Agent: $userAgent\r\n")
            sb.append("Accept-Encoding: identity\r\n")
            if (bodyBytes != null) {
                sb.append("Content-Type: application/json; charset=utf-8\r\n")
                sb.append("Content-Length: ${bodyBytes.size}\r\n")
            }
            sb.append("Connection: close\r\n\r\n")

            val out = ssl.outputStream
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            if (bodyBytes != null) out.write(bodyBytes)
            out.flush()

            val inp = ssl.inputStream
            val headerBytes = readHttpHeaders(inp)
            val headerStr = String(headerBytes, Charsets.ISO_8859_1)
            val statusCode = parseStatusCode(headerStr)
            val isChunked = headerStr.lowercase().contains("transfer-encoding: chunked")

            val bodyRaw = if (isChunked) {
                readChunkedBody(inp, maxReadBytes)
            } else {
                readFixedBody(inp, maxReadBytes)
            }
            statusCode to String(bodyRaw, Charsets.UTF_8)
        } finally {
            try { ssl?.close() } catch (_: Exception) {}
            try { raw?.close() } catch (_: Exception) {}
        }
    }

    private fun downloadChunkViaSocks(
        socksHost: String,
        socksPort: Int,
        stream: CachedStream,
        cancelFlag: AtomicBoolean
    ): VideoProbeOutcome {
        var curUrl = if (stream.url.contains("range=")) {
            stream.url
        } else {
            val sep = if (stream.url.contains("?")) "&" else "?"
            "${stream.url}${sep}range=0-${VIDEO_TARGET_BYTES - 1}"
        }

        val t0 = System.nanoTime()
        for (redirectHop in 0..2) {
            if (cancelFlag.get()) return VideoProbeOutcome(false, 0, 0, 0, "отменено")
            val uri = try { URI(curUrl) } catch (_: Exception) {
                return VideoProbeOutcome(false, 0, 0, 0, "некорректный URL видео")
            }
            val host = uri.host ?: return VideoProbeOutcome(false, 0, 0, 0, "пустой хост")
            val port = if (uri.port > 0) uri.port else 443
            val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (if (!uri.rawQuery.isNullOrEmpty()) "?${uri.rawQuery}" else "")

            var raw: Socket? = null
            var ssl: SSLSocket? = null
            try {
                val pair = openTlsViaSocks5(socksHost, socksPort, host, port, 3200, 4500)
                raw = pair.first
                ssl = pair.second

                val req = (
                    "GET $path HTTP/1.1\r\n" +
                        "Host: $host\r\n" +
                        "User-Agent: ${stream.userAgent}\r\n" +
                        "Accept: */*\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                ssl.outputStream.write(req)
                ssl.outputStream.flush()

                val inp = ssl.inputStream
                val headerStr = String(readHttpHeaders(inp), Charsets.ISO_8859_1)
                val code = parseStatusCode(headerStr)

                if (code in 301..308) {
                    val loc = parseHeaderValue(headerStr, "location")
                    if (!loc.isNullOrBlank() && loc.startsWith("https://")) {
                        curUrl = loc
                        continue
                    }
                }
                if (code !in 200..299) {
                    return VideoProbeOutcome(false, 0, 0, 0, "googlevideo HTTP $code")
                }

                val ttfbMs = maxOf(1, ((System.nanoTime() - t0) / 1_000_000L).toInt())
                val buf = ByteArray(8192)
                var totalRead = 0
                val dlStart = System.nanoTime()
                val deadlineNs = dlStart + 6_500_000_000L

                while (totalRead < VIDEO_TARGET_BYTES && System.nanoTime() < deadlineNs && !cancelFlag.get()) {
                    val remMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt().coerceIn(400, 3500)
                    ssl.soTimeout = remMs
                    val n = try {
                        inp.read(buf)
                    } catch (_: Exception) {
                        break
                    }
                    if (n <= 0) break
                    totalRead += n
                }

                val dlMs = maxOf(1L, (System.nanoTime() - dlStart) / 1_000_000L)
                val speedKbps = ((totalRead.toLong() * 1000L) / dlMs / 1024L).toInt()
                val kb = totalRead / 1024

                return when {
                    totalRead >= VIDEO_MIN_OK_BYTES && speedKbps >= VIDEO_MIN_SPEED_KBPS ->
                        VideoProbeOutcome(true, ttfbMs, speedKbps, totalRead, "Видео OK: ${kb}КБ · ${speedKbps}КБ/с · ${ttfbMs}мс")
                    totalRead in 1..24_576 ->
                        VideoProbeOutcome(false, ttfbMs, speedKbps, totalRead, "обрыв ТСПУ на ${kb}КБ")
                    totalRead < VIDEO_MIN_OK_BYTES ->
                        VideoProbeOutcome(false, ttfbMs, speedKbps, totalRead, "недогруз ${kb}КБ (${speedKbps}КБ/с)")
                    else ->
                        VideoProbeOutcome(false, ttfbMs, speedKbps, totalRead, "медленно: ${speedKbps}КБ/с (${kb}КБ)")
                }
            } catch (e: Exception) {
                return VideoProbeOutcome(false, 0, 0, 0, "обрыв googlevideo: ${e.javaClass.simpleName}")
            } finally {
                try { ssl?.close() } catch (_: Exception) {}
                try { raw?.close() } catch (_: Exception) {}
            }
        }
        return VideoProbeOutcome(false, 0, 0, 0, "слишком много редиректов")
    }

    private fun readHttpHeaders(inp: InputStream): ByteArray {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < 16_384) {
            val b = inp.read()
            if (b < 0) break
            out.write(b)
            state = when (state) {
                0 -> if (b == 13) 1 else 0
                1 -> if (b == 10) 2 else if (b == 13) 1 else 0
                2 -> if (b == 13) 3 else 0
                3 -> if (b == 10) 4 else if (b == 13) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        return out.toByteArray()
    }

    private fun readFixedBody(inp: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 32_768))
        val buf = ByteArray(8192)
        while (out.size() < maxBytes) {
            val n = try { inp.read(buf) } catch (_: Exception) { break }
            if (n <= 0) break
            val take = minOf(n, maxBytes - out.size())
            out.write(buf, 0, take)
        }
        return out.toByteArray()
    }

    private fun readChunkedBody(inp: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 32_768))
        while (out.size() < maxBytes) {
            val sizeLine = readAsciiLine(inp) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            if (hex.isEmpty()) continue
            val chunkSize = hex.toIntOrNull(16) ?: break
            if (chunkSize <= 0) break
            var rem = chunkSize
            val buf = ByteArray(4096)
            while (rem > 0) {
                val n = inp.read(buf, 0, minOf(buf.size, rem))
                if (n <= 0) return out.toByteArray()
                val canWrite = maxBytes - out.size()
                if (canWrite > 0) out.write(buf, 0, minOf(n, canWrite))
                rem -= n
            }
            readAsciiLine(inp) // trailing CRLF
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 256) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 10) break
            if (b != 13) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun parseStatusCode(headers: String): Int {
        val first = headers.lineSequence().firstOrNull() ?: return -1
        val parts = first.trim().split(' ')
        return parts.getOrNull(1)?.toIntOrNull() ?: -1
    }

    private fun parseHeaderValue(headers: String, keyLower: String): String? {
        for (line in headers.lineSequence().drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().lowercase() == keyLower) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }

    private fun extractPlaybackUrl(raw: String): String? {
        return try {
            val root = JSONObject(raw)
            val sd = root.optJSONObject("streamingData") ?: return null
            val arrays = listOfNotNull(sd.optJSONArray("formats"), sd.optJSONArray("adaptiveFormats"))
            var fallback: String? = null
            for (arr in arrays) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val u = item.optString("url", "").trim()
                    if (u.startsWith("https://") && u.contains("googlevideo.com/videoplayback")) {
                        val mime = item.optString("mimeType", "")
                        if (mime.startsWith("video/")) return u
                        if (fallback == null) fallback = u
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    private fun sendSimpleUdpDnsQuery(host: String, port: Int, domain: String, qType: Int, timeoutMs: Int): Int {
        return try {
            val out = ByteArrayOutputStream(64)
            out.write(0x12); out.write(0x34) // ID
            out.write(0x01); out.write(0x00) // RD=1
            out.write(0x00); out.write(0x01) // QDCOUNT=1
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            for (label in domain.split('.')) {
                val lb = label.toByteArray(Charsets.US_ASCII)
                out.write(lb.size)
                out.write(lb)
            }
            out.write(0x00)
            out.write((qType shr 8) and 0xFF); out.write(qType and 0xFF)
            out.write(0x00); out.write(0x01) // IN
            val req = out.toByteArray()

            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                s.send(DatagramPacket(req, req.size, InetAddress.getByName(host), port))
                val rx = ByteArray(512)
                val rp = DatagramPacket(rx, rx.size)
                s.receive(rp)
                if (rp.length < 12) return -1
                ((rx[6].toInt() and 0xFF) shl 8) or (rx[7].toInt() and 0xFF)
            }
        } catch (_: Exception) {
            -1
        }
    }
}
