package ru.muratoptimizer.byedpitvlite.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class TvReleaseInfo(
    val tagName: String,
    val apkUrl: String,
    val notes: String
)

data class TvUpdateCheckResult(
    val ok: Boolean,
    val hasUpdate: Boolean,
    val release: TvReleaseInfo? = null,
    val error: String = ""
)

object TvGithubUpdater {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun normalizeRepo(raw: String): String {
        val s = raw.trim().removePrefix("https://github.com/").removePrefix("http://github.com/").trim('/')
        val parts = s.split('/').filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else ""
    }

    fun checkLatest(repo: String, currentVersion: String): TvUpdateCheckResult {
        val norm = normalizeRepo(repo)
        if (norm.isEmpty()) return TvUpdateCheckResult(false, false, error = "Укажите GitHub-репозиторий (owner/repo)")
        return try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$norm/releases/latest")
                .header("User-Agent", "ByeDPI-TV-Lite")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return TvUpdateCheckResult(false, false, error = "GitHub HTTP ${resp.code}")
                }
                val obj = JSONObject(resp.body?.string().orEmpty())
                val tag = obj.optString("tag_name", "").trim()
                val notes = obj.optString("body", "").trim()
                val assets = obj.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "")
                            break
                        }
                    }
                }
                val newer = isVersionNewer(tag, currentVersion)
                TvUpdateCheckResult(true, newer, TvReleaseInfo(tag, apkUrl, notes))
            }
        } catch (e: Exception) {
            TvUpdateCheckResult(false, false, error = "${e.javaClass.simpleName}: ${e.message?.take(45)}")
        }
    }

    fun downloadApk(context: Context, url: String, onPct: (Int) -> Unit): Pair<File?, String> {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "ByeDPI-TV-Lite").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null to "HTTP ${resp.code}"
                val body = resp.body ?: return null to "Пустой ответ"
                val total = body.contentLength()
                val outFile = File(context.cacheDir, "tv_lite_update.apk")
                outFile.outputStream().use { os ->
                    val buf = ByteArray(16_384)
                    var done = 0L
                    var lastPct = -1
                    body.byteStream().use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            os.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onPct(pct)
                                }
                            }
                        }
                    }
                }
                outFile to ""
            }
        } catch (e: Exception) {
            null to "${e.javaClass.simpleName}: ${e.message?.take(45)}"
        }
    }

    fun launchInstall(context: Context, apkFile: File): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                return "NEEDS_PERMISSION"
            }
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            null
        } catch (e: Exception) {
            e.message ?: "Ошибка запуска установщика"
        }
    }

    private fun isVersionNewer(remoteTag: String, localVer: String): Boolean {
        val r = remoteTag.removePrefix("v").removePrefix("V").split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val l = localVer.removePrefix("v").removePrefix("V").split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val maxLen = maxOf(r.size, l.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
