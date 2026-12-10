package ru.muratoptimizer.smartdns.tvlite

import ru.muratoptimizer.smartdns.DiagLogger
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Сверхлёгкий локальный DNS-форвардер (< 300 КБ ОЗУ) для порта 127.0.0.1:1053.
 * Не содержит DoH, SmartDNS-списков и тяжёлого кэша — просто быстро пересылает IPv4 A-запросы
 * через защищённый сокет и мгновенно режет IPv6 (AAAA) ответы, чтобы YouTube/SmartTube
 * на Яндекс ТВ не утекали по IPv6 в обход ByeDPI.
 */
class TvLiteMiniDns(
    private val port: Int,
    private val primaryDns: String,
    private val secondaryDns: String,
    private val blockAaaa: Boolean,
    private val protectDatagram: (DatagramSocket) -> Boolean
) {
    private val running = AtomicBoolean(false)
    private var udpServer: DatagramSocket? = null
    private var tcpServer: ServerSocket? = null
    private var workers: ExecutorService? = null

    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        return try {
            val loopback = InetAddress.getByName("127.0.0.1")
            val udp = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback, port))
            }
            val tcp = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback, port), 16)
            }
            val pool = Executors.newFixedThreadPool(4)
            udpServer = udp
            tcpServer = tcp
            workers = pool

            Thread({ udpLoop(udp, pool) }, "LiteDnsUdp").apply {
                isDaemon = true
                start()
            }
            Thread({ tcpLoop(tcp, pool) }, "LiteDnsTcp").apply {
                isDaemon = true
                start()
            }
            DiagLogger.i("DNS", "MiniDNS запущен на 127.0.0.1:$port (up=$primaryDns/$secondaryDns, blockAAAA=$blockAaaa)")
            true
        } catch (e: Exception) {
            DiagLogger.e("DNS", "Ошибка запуска MiniDNS:$port: ${e.message}")
            stop()
            false
        }
    }

    fun stop() {
        running.set(false)
        try { udpServer?.close() } catch (_: Exception) {}
        try { tcpServer?.close() } catch (_: Exception) {}
        try { workers?.shutdownNow() } catch (_: Exception) {}
        udpServer = null
        tcpServer = null
        workers = null
    }

    private fun udpLoop(srv: DatagramSocket, pool: ExecutorService) {
        val buf = ByteArray(1500)
        while (running.get()) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                srv.receive(pkt)
                val req = pkt.data.copyOf(pkt.length)
                val addr = pkt.address
                val srcPort = pkt.port
                pool.execute {
                    val resp = handleQuery(req)
                    if (resp != null && running.get()) {
                        try {
                            srv.send(DatagramPacket(resp, resp.size, addr, srcPort))
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun tcpLoop(srv: ServerSocket, pool: ExecutorService) {
        while (running.get()) {
            try {
                val sock = srv.accept()
                pool.execute {
                    try {
                        sock.soTimeout = 3000
                        val inp = DataInputStream(sock.getInputStream())
                        val out = DataOutputStream(sock.getOutputStream())
                        val len = inp.readUnsignedShort()
                        if (len in 12..4096) {
                            val req = ByteArray(len)
                            inp.readFully(req)
                            val resp = handleQuery(req)
                            if (resp != null) {
                                out.writeShort(resp.size)
                                out.write(resp)
                                out.flush()
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { sock.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handleQuery(req: ByteArray): ByteArray? {
        if (req.size < 12) return null
        if (blockAaaa && isAaaaQuery(req)) {
            return buildEmptyNoError(req)
        }
        return forwardUdp(req, primaryDns, 1400) ?: forwardUdp(req, secondaryDns, 1800)
    }

    private fun forwardUdp(req: ByteArray, upstreamIp: String, timeoutMs: Int): ByteArray? {
        var s: DatagramSocket? = null
        return try {
            s = DatagramSocket()
            protectDatagram(s)
            s.soTimeout = timeoutMs
            val dst = InetAddress.getByName(upstreamIp)
            s.send(DatagramPacket(req, req.size, dst, 53))
            val rx = ByteArray(1500)
            val rp = DatagramPacket(rx, rx.size)
            s.receive(rp)
            rp.data.copyOf(rp.length)
        } catch (_: Exception) {
            null
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }

    private fun isAaaaQuery(packet: ByteArray): Boolean {
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        if (qdCount < 1) return false
        var pos = 12
        while (pos < packet.size) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if ((len and 0xC0) == 0xC0) {
                pos += 2
                break
            }
            pos += 1 + len
        }
        if (pos + 2 > packet.size) return false
        val qType = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
        return qType == 28 // AAAA (IPv6)
    }

    private fun buildEmptyNoError(req: ByteArray): ByteArray {
        val out = req.copyOf()
        // QR=1, RD copied, RA=1, RCODE=0 (NOERROR, 0 answers)
        val rd = req[2].toInt() and 0x01
        out[2] = (0x80 or rd).toByte()
        out[3] = 0x80.toByte()
        out[6] = 0
        out[7] = 0
        out[8] = 0
        out[9] = 0
        out[10] = 0
        out[11] = 0
        return out
    }
}
