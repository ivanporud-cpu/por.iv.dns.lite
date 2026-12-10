package ru.muratoptimizer.smartdns

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object DiagLogger {
    private const val MAX_LINES = 60
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArrayList<(List<String>) -> Unit>()

    @Volatile
    var enabled: Boolean = true

    fun d(tag: String, msg: String) = append("D", tag, msg)
    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun w(tag: String, msg: String) = append("W", tag, msg)
    fun e(tag: String, msg: String) = append("E", tag, msg)

    private fun append(level: String, tag: String, msg: String) {
        if (!enabled && level == "D") return
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$ts [$level/$tag] $msg"
        try {
            when (level) {
                "E" -> Log.e("ByeDpiLite/$tag", msg)
                "W" -> Log.w("ByeDpiLite/$tag", msg)
                "I" -> Log.i("ByeDpiLite/$tag", msg)
                else -> Log.d("ByeDpiLite/$tag", msg)
            }
        } catch (_: Exception) {
        }
        val snapshot: List<String> = synchronized(lines) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line)
            lines.toList()
        }
        for (l in listeners) {
            try { l(snapshot) } catch (_: Exception) {}
        }
    }

    fun recent(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() {
        synchronized(lines) { lines.clear() }
        for (l in listeners) {
            try { l(emptyList()) } catch (_: Exception) {}
        }
    }

    fun addListener(l: (List<String>) -> Unit) {
        listeners.addIfAbsent(l)
        try { l(recent()) } catch (_: Exception) {}
    }

    fun removeListener(l: (List<String>) -> Unit) {
        listeners.remove(l)
    }
}
