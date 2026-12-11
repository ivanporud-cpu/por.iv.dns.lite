package ru.muratoptimizer.byedpitvlite.services

import android.app.Service
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import ru.muratoptimizer.byedpitvlite.core.ByeDpiProxy
import ru.muratoptimizer.byedpitvlite.core.TProxyService
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Изолированная нативная сессия (по архитектуре ByeByeDPI-master):
 * 1) Запускает ciadpi (ByeDpiProxy)
 * 2) Ждёт реальный SOCKS5 handshake (05 01 00 -> 05 00) на 127.0.0.1:port
 * 3) Только после готовности прокси поднимает TUN и запускает hev-socks5-tunnel (MTU 8500)
 * 4) При остановке чисто завершает рабочий процесс, чтобы следующий старт имел чистое C-состояние.
 */
class TvNativeSession(
    private val service: Service,
    private val createTunnel: (() -> ParcelFileDescriptor)? = null
) {
    companion object {
        private const val TAG = "TvNativeSession"
        private val processUsed = AtomicBoolean(false)
    }

    private val handler = Handler(service.mainLooper)
    private val stopping = AtomicBoolean(false)
    private var proxy: ByeDpiProxy? = null
    private var proxyThread: Thread? = null
    private var tunnelThread: Thread? = null
    private var tunFd: ParcelFileDescriptor? = null

    fun start(argv: Array<String>, host: String, port: Int, hardBlockQuicUdp: Boolean = false) {
        if (stopping.get()) return
        if (!processUsed.compareAndSet(false, true)) {
            Log.w(TAG, "Worker process already running")
            return
        }

        thread(name = "TvLiteStarter", isDaemon = false) {
            try {
                val engine = ByeDpiProxy()
                proxy = engine
                proxyThread = thread(name = "ByeDPI-ciadpi") {
                    val rc = try { engine.startProxy(argv) } catch (t: Throwable) {
                        Log.e(TAG, "ciadpi crash", t)
                        -1
                    }
                    Log.i(TAG, "ciadpi exited with code $rc")
                    if (!stopping.get()) {
                        handler.post { stopAndTerminate() }
                    }
                }

                if (!awaitSocksReady(host, port, timeoutMs = 8000L)) {
                    Log.e(TAG, "SOCKS5 $host:$port did not respond in time")
                    handler.post { stopAndTerminate() }
                    return@thread
                }

                createTunnel?.let { maker ->
                    val fd = maker()
                    tunFd = fd
                    val udpMode = if (hardBlockQuicUdp) "tcp" else "udp"
                    val tunnelYaml = buildString {
                        appendLine("tunnel:")
                        appendLine("  mtu: 8500")
                        appendLine("misc:")
                        appendLine("  task-stack-size: 81920")
                        appendLine("socks5:")
                        appendLine("  address: $host")
                        appendLine("  port: $port")
                        appendLine("  udp: $udpMode")
                    }
                    tunnelThread = thread(name = "HEV-Tunnel") {
                        val rc = try { TProxyService.startTunnel(tunnelYaml, fd.fd) } catch (t: Throwable) {
                            Log.e(TAG, "hev-socks5-tunnel crash", t)
                            -1
                        }
                        Log.i(TAG, "hev-socks5-tunnel exited with code $rc")
                        if (!stopping.get()) {
                            handler.post { stopAndTerminate() }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Start native failed", t)
                handler.post { stopAndTerminate() }
            }
        }
    }

    private fun awaitSocksReady(host: String, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopping.get()) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 250)
                    s.soTimeout = 250
                    s.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                    val inp = s.getInputStream()
                    if (inp.read() == 0x05 && inp.read() == 0x00) {
                        return true
                    }
                }
            } catch (_: Exception) {
            }
            try { Thread.sleep(60L) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    fun stopAndTerminate() {
        if (!stopping.compareAndSet(false, true)) return
        handler.postDelayed({ forceKill() }, 1800L)
        thread(name = "TvLiteStopper") {
            try {
                if (tunnelThread != null) TProxyService.stopTunnel()
                proxy?.stopProxy()
                tunnelThread?.join(700L)
                proxyThread?.join(700L)
                tunFd?.close()
            } catch (_: Throwable) {
            } finally {
                forceKill()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun forceKill() {
        try { TvLiteAntiKill.detachKeepAliveOverlay(service) } catch (_: Exception) {}
        try { service.stopForeground(true) } catch (_: Exception) {}
        try { service.stopSelf() } catch (_: Exception) {}
        Process.killProcess(Process.myPid())
    }
}
