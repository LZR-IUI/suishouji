package com.iui.suishouji

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 从 GitHub Releases 检查新版本、下载并安装。
 * 仓库必须是公开的，否则需要在这行代码里塞 token（不安全，不推荐）。
 */
object UpdateManager {

    const val OWNER = "LZR-IUI"
    const val REPO = "suishouji"

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String
    )

    fun currentCode(ctx: Context): Int {
        return try {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
        } catch (e: Exception) {
            0
        }
    }

    fun currentName(ctx: Context): String {
        return try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }
    }

    private fun fetchLatest(): Release? {
        val url = URL("https://api.github.com/repos/$OWNER/$REPO/releases/latest")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 12000
        conn.readTimeout = 12000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "Suishouji-Updater")
        return try {
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            val tag = o.optString("tag_name", "").trim()
            val notes = o.optString("body", "")
            val assets = o.optJSONArray("assets") ?: return null

            var apkUrl = ""
            var code = 0
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (!name.endsWith(".apk", true)) continue
                apkUrl = a.optString("browser_download_url", "")
                code = Regex("""(\d+)""").findAll(name.removeSuffix(".apk").substringAfterLast('-'))
                    .lastOrNull()?.value?.toIntOrNull() ?: 0
                break
            }
            if (apkUrl.isBlank()) return null

            val vName = tag.removePrefix("v").ifBlank { "1.0.0" }
            if (code == 0) code = versionToCode(vName)
            Release(code, vName, apkUrl, notes)
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun versionToCode(v: String): Int {
        val p = v.split(".").map { it.toIntOrNull() ?: 0 }
        val major = p.getOrElse(0) { 0 }
        val minor = p.getOrElse(1) { 0 }
        val patch = p.getOrElse(2) { 0 }
        return major * 10000 + minor * 100 + patch
    }

    fun check(activity: Activity, manual: Boolean) {
        Thread {
            val latest = fetchLatest()
            activity.runOnUiThread {
                if (latest == null) {
                    if (manual) Toast.makeText(activity, "检查更新失败，请检查网络", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val cur = currentCode(activity)
                if (latest.versionCode <= cur) {
                    if (manual) Toast.makeText(activity, "已是最新版本 v${currentName(activity)}", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(activity)
                    .setTitle("发现新版本 v${latest.versionName}")
                    .setMessage(latest.notes.ifBlank { "建议更新到最新版。" })
                    .setPositiveButton("下载更新") { _, _ -> download(activity, latest) }
                    .setNegativeButton("稍后", null)
                    .show()
            }
        }.start()
    }

    private fun download(activity: Activity, rel: Release) {
        Toast.makeText(activity, "开始下载 v${rel.versionName}", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val conn = URL(rel.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.inputStream.use { input ->
                    val out = File(activity.cacheDir, "update.apk")
                    FileOutputStream(out).use { fos -> input.copyTo(fos, 64 * 1024) }
                }
                activity.runOnUiThread { install(activity) }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "下载失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    fun install(activity: Activity) {
        val apk = File(activity.cacheDir, "update.apk")
        if (!apk.exists()) return

        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "请允许安装未知来源应用后重试", Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            return
        }

        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(i)
    }
}