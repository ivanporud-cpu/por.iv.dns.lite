package ru.muratoptimizer.smartdns.dpi

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DpiNativeClient(
    private val context: Context,
    private val serviceClass: Class<*>,
    private val processTag: String
) {
    var onUnexpectedExit: ((String) -> Unit)? = null

    private val appCtx = context.applicationContext
    private val stopped = AtomicBoolean(false)
    private var serviceMessenger: Messenger? = null
    private var replyThread: HandlerThread? = null
    private var replyMessenger: Messenger? = null
    private var conn: ServiceConnection? = null

    fun startBlocking(
        args: Array<String>,
        host: String,
        port: Int,
        dnsRedirectPort: Int = 0,
        blockQuic: Boolean = false,
        tgRelayPort: Int = 0,
        tunFd: ParcelFileDescriptor? = null,
        mtu: Int = 1500,
        timeoutMs: Long = 10_000L
    ): Pair<Boolean, String> {
        stopped.set(false)
        val bindLatch = CountDownLatch(1)
        val startLatch = CountDownLatch(1)
        var startOk = false
        var startErr = "Таймаут запуска процесса $processTag"

        val ht = HandlerThread("DpiClient-$processTag").apply { start() }
        replyThread = ht
        val rm = Messenger(object : Handler(ht.looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    DpiProtocol.MSG_STARTED -> {
                        startOk = true
                        startErr = ""
                        startLatch.countDown()
                    }
                    DpiProtocol.MSG_FAILED -> {
                        startOk = false
                        startErr = msg.data?.getString(DpiProtocol.KEY_ERROR) ?: "Ошибка запуска"
                        startLatch.countDown()
                    }
                    DpiProtocol.MSG_EXITED -> {
                        val reason = msg.data?.getString(DpiProtocol.KEY_ERROR) ?: "Процесс остановился"
                        if (startLatch.count > 0) {
                            startOk = false
                            startErr = reason
                            startLatch.countDown()
                        } else if (!stopped.get()) {
                            onUnexpectedExit?.invoke(reason)
                        }
                    }
                }
            }
        })
        replyMessenger = rm

        val sc = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                serviceMessenger = Messenger(service)
                bindLatch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceMessenger = null
                if (startLatch.count > 0) {
                    startOk = false
                    startErr = "Процесс $processTag завершился при старте"
                    startLatch.countDown()
                } else if (!stopped.get()) {
                    onUnexpectedExit?.invoke("Процесс $processTag аварийно завершился")
                }
            }
        }
        conn = sc

        val bound = try {
            appCtx.bindService(Intent(appCtx, serviceClass), sc, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            startErr = "bindService: ${e.message}"
            false
        }
        if (!bound) {
            stopBlocking()
            return false to startErr
        }

        if (!bindLatch.await(minOf(timeoutMs, 4_000L), TimeUnit.MILLISECONDS) || serviceMessenger == null) {
            stopBlocking()
            return false to "Не удалось подключиться к процессу $processTag"
        }

        try {
            val msg = Message.obtain(null, DpiProtocol.MSG_START).apply {
                replyTo = rm
                data = Bundle().apply {
                    putStringArray(DpiProtocol.KEY_ARGS, args)
                    putString(DpiProtocol.KEY_HOST, host)
                    putInt(DpiProtocol.KEY_PORT, port)
                    putInt(DpiProtocol.KEY_DNS_PORT, dnsRedirectPort)
                    putBoolean(DpiProtocol.KEY_BLOCK_QUIC, blockQuic)
                    putInt(DpiProtocol.KEY_MTU, mtu)
                    if (tunFd != null) putParcelable(DpiProtocol.KEY_TUN_FD, tunFd)
                }
            }
            serviceMessenger?.send(msg)
        } catch (e: Exception) {
            stopBlocking()
            return false to "Ошибка IPC ($processTag): ${e.message}"
        }

        startLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!startOk) {
            stopBlocking()
        }
        return startOk to startErr
    }

    fun stopBlocking() {
        stopped.set(true)
        try {
            serviceMessenger?.send(Message.obtain(null, DpiProtocol.MSG_STOP))
        } catch (_: Exception) {
        }
        serviceMessenger = null
        conn?.let {
            try { appCtx.unbindService(it) } catch (_: Exception) {}
        }
        conn = null
        try { replyThread?.quitSafely() } catch (_: Exception) {}
        replyThread = null
        replyMessenger = null
    }
}
