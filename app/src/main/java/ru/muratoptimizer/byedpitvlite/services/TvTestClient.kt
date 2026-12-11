package ru.muratoptimizer.byedpitvlite.services

import android.app.ActivityManager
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
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TvTestClient(private val context: Context) {

    private var serviceMessenger: Messenger? = null
    private var replyThread: HandlerThread? = null
    private var conn: ServiceConnection? = null
    private var disconnectedLatch: CountDownLatch? = null

    fun startBlocking(args: Array<String>, host: String, port: Int, timeoutMs: Long = 6000L): Pair<Boolean, String> {
        waitForPreviousTestProcessExit(1000L)

        val startedLatch = CountDownLatch(1)
        val discLatch = CountDownLatch(1)
        disconnectedLatch = discLatch
        var ok = false
        var errMsg = "Таймаут запуска :native_test"

        val ht = HandlerThread("TvTestReply").apply { start() }
        replyThread = ht
        val clientMessenger = Messenger(Handler(ht.looper) { msg ->
            when (msg.what) {
                TvLiteTestProxyService.MSG_STARTED -> {
                    ok = true
                    errMsg = ""
                    startedLatch.countDown()
                }
                TvLiteTestProxyService.MSG_FAILED -> {
                    ok = false
                    errMsg = msg.data.getString(TvLiteTestProxyService.EXTRA_ERROR) ?: "Ошибка запуска"
                    startedLatch.countDown()
                }
            }
            true
        })

        val sc = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val m = Messenger(service)
                serviceMessenger = m
                try {
                    val msg = Message.obtain(null, TvLiteTestProxyService.MSG_START).apply {
                        replyTo = clientMessenger
                        data = Bundle().apply {
                            putStringArray(TvLiteTestProxyService.EXTRA_ARGS, args)
                            putString(TvLiteTestProxyService.EXTRA_HOST, host)
                            putInt(TvLiteTestProxyService.EXTRA_PORT, port)
                        }
                    }
                    m.send(msg)
                } catch (e: Exception) {
                    errMsg = e.message ?: "IPC send failed"
                    startedLatch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceMessenger = null
                discLatch.countDown()
            }

            override fun onBindingDied(name: ComponentName?) {
                serviceMessenger = null
                discLatch.countDown()
            }
        }
        conn = sc

        val intent = Intent(context, TvLiteTestProxyService::class.java)
            .setAction(TvLiteTestProxyService.ACTION_CONTROL)
        val bound = try {
            context.bindService(intent, sc, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            errMsg = e.message ?: "bindService failed"
            false
        }
        if (!bound) {
            stopBlocking()
            return false to errMsg
        }

        startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!ok) {
            stopBlocking()
        }
        return ok to errMsg
    }

    fun stopBlocking() {
        try {
            serviceMessenger?.send(Message.obtain(null, TvLiteTestProxyService.MSG_STOP))
        } catch (_: Exception) {
        }
        serviceMessenger = null
        conn?.let {
            try { context.unbindService(it) } catch (_: Exception) {}
        }
        conn = null
        try { disconnectedLatch?.await(250L, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        waitForPreviousTestProcessExit(900L)
        try { replyThread?.quitSafely() } catch (_: Exception) {}
        replyThread = null
    }

    private fun waitForPreviousTestProcessExit(maxWaitMs: Long) {
        val targetProc = "${context.packageName}:native_test"
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val myUid = Process.myUid()
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val alive = try {
                am.runningAppProcesses?.any { it.uid == myUid && it.processName == targetProc } == true
            } catch (_: Exception) {
                false
            }
            if (!alive) return
            try { Thread.sleep(50L) } catch (_: InterruptedException) { return }
        }
    }
}
