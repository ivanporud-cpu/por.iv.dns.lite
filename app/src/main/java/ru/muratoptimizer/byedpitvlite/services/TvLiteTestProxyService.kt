package ru.muratoptimizer.byedpitvlite.services

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import ru.muratoptimizer.byedpitvlite.core.ByeDpiProxy
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TvLiteTestProxyService : Service() {

    companion object {
        const val ACTION_CONTROL = "ru.muratoptimizer.byedpitvlite.TEST_CONTROL"
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val MSG_STARTED = 10
        const val MSG_FAILED = 11
        const val EXTRA_ARGS = "args"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_ERROR = "err"
    }

    private val stopping = AtomicBoolean(false)
    private val proxyExited = AtomicBoolean(false)
    private val proxyExitCode = AtomicInteger(0)
    private var proxy: ByeDpiProxy? = null
    private var replyTo: Messenger? = null

    private val handler by lazy {
        Handler(mainLooper) { msg ->
            when (msg.what) {
                MSG_START -> {
                    replyTo = msg.replyTo
                    val args = msg.data.getStringArray(EXTRA_ARGS) ?: emptyArray()
                    val host = msg.data.getString(EXTRA_HOST) ?: "127.0.0.1"
                    val port = msg.data.getInt(EXTRA_PORT, 1085)
                    startTestProxy(args, host, port)
                }
                MSG_STOP -> stopAndKill()
            }
            true
        }
    }

    private val messenger by lazy { Messenger(handler) }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        stopAndKill()
        return false
    }

    private fun startTestProxy(args: Array<String>, host: String, port: Int) {
        thread(name = "TestProxyStarter") {
            try {
                val p = ByeDpiProxy()
                proxy = p
                thread(name = "TestByeDPI") {
                    val rc = try { p.startProxy(args) } catch (_: Throwable) { -99 }
                    proxyExitCode.set(rc)
                    proxyExited.set(true)
                }
                val deadline = System.currentTimeMillis() + 4500L
                var ready = false
                while (!ready && !proxyExited.get() && System.currentTimeMillis() < deadline && !stopping.get()) {
                    try {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(host, port), 220)
                            s.soTimeout = 220
                            s.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                            val inp = s.getInputStream()
                            if (inp.read() == 0x05 && inp.read() == 0x00) {
                                ready = true
                            }
                        }
                    } catch (_: Exception) {
                    }
                    if (!ready && !proxyExited.get()) {
                        try { Thread.sleep(45L) } catch (_: InterruptedException) { break }
                    }
                }
                if (ready) {
                    sendReply(MSG_STARTED, null)
                } else {
                    val reason = if (proxyExited.get()) {
                        "ciadpi отверг стратегию (код ${proxyExitCode.get()})"
                    } else {
                        "Таймаут запуска SOCKS5 :$port"
                    }
                    sendReply(MSG_FAILED, reason)
                    stopAndKill()
                }
            } catch (t: Throwable) {
                sendReply(MSG_FAILED, t.message ?: "Ошибка теста")
                stopAndKill()
            }
        }
    }

    private fun sendReply(what: Int, err: String?) {
        try {
            val m = Message.obtain(null, what)
            if (err != null) {
                m.data = Bundle().apply { putString(EXTRA_ERROR, err) }
            }
            replyTo?.send(m)
        } catch (_: Exception) {
        }
    }

    private fun stopAndKill() {
        if (!stopping.compareAndSet(false, true)) return
        thread(name = "TestStopper") {
            try { proxy?.stopProxy() } catch (_: Throwable) {}
            try { Thread.sleep(60L) } catch (_: InterruptedException) {}
            try { stopSelf() } catch (_: Exception) {}
            Process.killProcess(Process.myPid())
        }
    }
}
