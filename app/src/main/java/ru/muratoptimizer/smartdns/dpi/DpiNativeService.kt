package ru.muratoptimizer.smartdns.dpi

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

open class DpiNativeService : Service() {

    private val running = AtomicBoolean(false)
    private var activeTunPfd: ParcelFileDescriptor? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                DpiProtocol.MSG_START -> handleStart(msg.data, msg.replyTo)
                DpiProtocol.MSG_STOP -> handleStop()
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        handleStop()
        super.onDestroy()
    }

    private fun handleStart(data: Bundle, replyTo: Messenger?) {
        val args = data.getStringArray(DpiProtocol.KEY_ARGS) ?: emptyArray()
        val host = data.getString(DpiProtocol.KEY_HOST, DpiProtocol.VPN_PROXY_HOST)
        val port = data.getInt(DpiProtocol.KEY_PORT, DpiProtocol.VPN_PROXY_PORT)
        val dnsPort = data.getInt(DpiProtocol.KEY_DNS_PORT, 0)
        val blockQuic = data.getBoolean(DpiProtocol.KEY_BLOCK_QUIC, false)
        val mtu = data.getInt(DpiProtocol.KEY_MTU, 1500).coerceIn(1280, 9000)
        @Suppress("DEPRECATION")
        val tunPfd = data.getParcelable<ParcelFileDescriptor>(DpiProtocol.KEY_TUN_FD)

        if (args.isEmpty()) {
            sendReply(replyTo, DpiProtocol.MSG_FAILED, "Пустые аргументы ByeDPI")
            return
        }

        activeTunPfd = tunPfd
        running.set(true)

        try {
            DpiNativeBridge.nativeConfigureRouting(dnsPort, blockQuic)
        } catch (e: Throwable) {
            sendReply(replyTo, DpiProtocol.MSG_FAILED, "Ошибка загрузки libbyedpi: ${e.message}")
            return
        }

        thread(name = "ByeDpiCore", isDaemon = true) {
            val rc = try {
                DpiNativeBridge.nativeRunByeDpi(args)
            } catch (_: Throwable) {
                -1
            }
            val wasRunning = running.getAndSet(false)
            try { DpiNativeBridge.nativeStopHevTunnel() } catch (_: Throwable) {}
            try { activeTunPfd?.close() } catch (_: Exception) {}
            activeTunPfd = null
            if (wasRunning) {
                sendReply(replyTo, DpiProtocol.MSG_EXITED, "ByeDPI завершился (код $rc)")
            }
        }

        thread(name = "ByeDpiReadyWait", isDaemon = true) {
            val deadline = System.currentTimeMillis() + 5_000L
            var portUp = false
            while (System.currentTimeMillis() < deadline && running.get()) {
                if (isLocalPortOpen(host, port)) {
                    portUp = true
                    break
                }
                try { Thread.sleep(80L) } catch (_: InterruptedException) { break }
            }
            if (!portUp || !running.get()) {
                sendReply(replyTo, DpiProtocol.MSG_FAILED, "Порт $host:$port не открылся")
                handleStop()
                return@thread
            }

            if (tunPfd != null) {
                val yaml = buildLowRamHevYaml(host, port, mtu)
                val libPath = "${applicationInfo.nativeLibraryDir}/libhev-socks5-tunnel.so"
                thread(name = "HevTun2Socks", isDaemon = true) {
                    val rc = try {
                        DpiNativeBridge.nativeStartHevTunnel(libPath, yaml, tunPfd.fd)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (running.get()) {
                        sendReply(replyTo, DpiProtocol.MSG_EXITED, "hev-socks5-tunnel завершился (код $rc)")
                    }
                }
            }
            sendReply(replyTo, DpiProtocol.MSG_STARTED, null)
        }
    }

    private fun buildLowRamHevYaml(host: String, port: Int, mtu: Int): String {
        return """
tunnel:
  mtu: $mtu
  ipv4: 10.215.0.1
  ipv6: 'fd00:2:fd00::1'
socks5:
  port: $port
  address: $host
  udp: 'udp'
misc:
  task-stack-size: 24576
  tcp-buffer-size: 4096
  max-session-count: 512
  connect-timeout: 5000
  read-write-timeout: 60000
  log-level: error
""".trimIndent()
    }

    private fun handleStop() {
        running.set(false)
        try { DpiNativeBridge.nativeStopHevTunnel() } catch (_: Throwable) {}
        try { DpiNativeBridge.nativeStopByeDpi() } catch (_: Throwable) {}
        try { activeTunPfd?.close() } catch (_: Exception) {}
        activeTunPfd = null
        incomingHandler.postDelayed({
            if (!running.get()) {
                Process.killProcess(Process.myPid())
            }
        }, 250L)
    }

    private fun isLocalPortOpen(host: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 250)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sendReply(replyTo: Messenger?, what: Int, error: String?) {
        val target = replyTo ?: return
        try {
            val m = Message.obtain(null, what)
            if (error != null) {
                m.data = Bundle().apply { putString(DpiProtocol.KEY_ERROR, error) }
            }
            target.send(m)
        } catch (_: Exception) {
        }
    }
}
