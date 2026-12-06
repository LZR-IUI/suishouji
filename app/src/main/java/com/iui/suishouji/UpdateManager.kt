package com.iui.suishouji

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 从 GitHub Releases 检查新版本、下载并安装。
 * 仓库必须公开；下载支持前台进度条、转后台继续、跳过某一版本。
 */
object UpdateManager {

    const val OWNER = "LZR-IUI"
    const val REPO = "suishouji"

    private const val PREF = "app"
    private const val KEY_SKIP = "skip_code"
    private const val APK_NAME = "update.apk"

    /** idle / checking / downloading / done / failed */
    @Volatile
    var state: String = "idle"
        private set

    @Volatile
    var progress: Int = 0
        private set

    @Volatile
    var targetVer: String = ""
        private set

    private var backgroundMode = false
    private var dlg: AlertDialog? = null
    private var bar: ProgressBar? = null
    private var pct: TextView? = null

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String
    )

    fun currentCode(ctx: Context): Int = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt()
        else @Suppress("DEPRECATION") info.versionCode
    } catch (e: Exception) {
        0
    }

    fun currentName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
    } catch (e: Exception) {
        "1.0.0"
    }

    fun stateJson(): String = JSONObject().apply {
        put("state", state)
        put("progress", progress)
        put("version", targetVer)
    }.toString()

    private fun skipCode(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(KEY_SKIP, 0)

    private fun setSkip(ctx: Context, code: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(KEY_SKIP, code).apply()
    }

    private fun fetchLatest(): Release? {
        val url = URL("https://api.github.com/repos/$OWNER/$REPO/releases/latest")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 12000
        conn.readTimeout = 12000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "W-IUI-Updater")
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
        return p.getOrElse(0) { 0 } * 10000 + p.getOrElse(1) { 0 } * 100 + p.getOrElse(2) { 0 }
    }

    /**
     * @param manual 用户主动点「检查更新」——会给出「已是最新」「检查失败」的提示
     * @param auto   启动时自动检查——发现新版直接弹更新框，被跳过的版本不再打扰
     */
    fun check(activity: Activity, manual: Boolean, auto: Boolean = false) {
        if (state == "downloading") {
            if (manual) Toast.makeText(activity, "正在下载 v$targetVer $progress%", Toast.LENGTH_SHORT).show()
            return
        }
        state = "checking"
        Thread {
            val latest = fetchLatest()
            try {
                activity.runOnUiThread {
                    state = "idle"
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (latest == null) {
                        if (manual) Toast.makeText(activity, "检查更新失败，检查下网络", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val cur = currentCode(activity)
                    if (latest.versionCode <= cur) {
                        if (manual) Toast.makeText(activity, "已是最新版本 v${currentName(activity)}", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    if (!manual && latest.versionCode <= skipCode(activity)) return@runOnUiThread
                    showUpdateDialog(activity, latest)
                }
            } catch (e: Exception) {
                state = "idle"
            }
        }.start()
    }

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun pillButton(activity: Activity, label: String, primary: Boolean): Button {
        return Button(activity).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(if (primary) Color.WHITE else Color.parseColor("#33513f"))
            stateListAnimator = null
            background = GradientDrawable().apply {
                cornerRadius = dp(activity, 14).toFloat()
                setColor(if (primary) Color.parseColor("#3D6A55") else Color.parseColor("#EFF2EA"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 46)
            ).apply { bottomMargin = dp(activity, 8) }
        }
    }

    private fun showUpdateDialog(activity: Activity, rel: Release) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 6), dp(activity, 20), dp(activity, 6))
        }
        val head = TextView(activity).apply {
            text = "发现新版本 v${rel.versionName}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#20241d"))
        }
        val body = TextView(activity).apply {
            text = rel.notes.replace(Regex("""[#*`>-]"""), "").trim()
                .ifBlank { "修了点问题，建议更新到最新版。" }.take(360)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#6d6c64"))
            setPadding(0, dp(activity, 10), 0, dp(activity, 16))
        }
        box.addView(head)
        box.addView(body)

        val bNow = pillButton(activity, "立即更新", true)
        val bBg = pillButton(activity, "后台更新", false)
        val bSkip = pillButton(activity, "跳过这个版本", false)
        val bLater = pillButton(activity, "稍后", false)
        box.addView(bNow); box.addView(bBg); box.addView(bSkip); box.addView(bLater)

        val dialog = AlertDialog.Builder(activity).setView(box).setCancelable(true).create()
        dialog.setCanceledOnTouchOutside(true)

        bNow.setOnClickListener {
            dialog.dismiss()
            startDownload(activity, rel, false)
        }
        bBg.setOnClickListener {
            dialog.dismiss()
            Toast.makeText(activity, "在后台下载 v${rel.versionName}，好了会弹安装", Toast.LENGTH_SHORT).show()
            startDownload(activity, rel, true)
        }
        bSkip.setOnClickListener {
            dialog.dismiss()
            setSkip(activity, rel.versionCode)
            Toast.makeText(activity, "已跳过 v${rel.versionName}，可在「检查更新」里再叫出来", Toast.LENGTH_SHORT).show()
        }
        bLater.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    private fun showProgressDialog(activity: Activity, ver: String) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), 0)
        }
        val tv = TextView(activity).apply {
            text = "0%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#4b6b59"))
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#3D6A55"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#E3E7DC"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 10)
            ).apply { topMargin = dp(activity, 8) }
        }
        box.addView(tv)
        box.addView(pb)

        pct = tv
        bar = pb
        dlg = AlertDialog.Builder(activity)
            .setTitle("正在下载 v$ver")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("转到后台") { d, _ ->
                backgroundMode = true
                d.dismiss()
                Toast.makeText(activity, "已转后台，下载完自动弹安装", Toast.LENGTH_SHORT).show()
            }
            .create()
        dlg?.show()
    }

    private fun updateProgress(activity: Activity, p: Int) {
        if (backgroundMode) return
        try {
            activity.runOnUiThread {
                bar?.progress = p
                pct?.text = "$p%"
            }
        } catch (e: Exception) {
        }
    }

    private fun closeProgress(activity: Activity) {
        try {
            activity.runOnUiThread {
                dlg?.dismiss()
                dlg = null; bar = null; pct = null
            }
        } catch (e: Exception) {
        }
    }

    private fun startDownload(activity: Activity, rel: Release, background: Boolean) {
        state = "downloading"
        progress = 0
        targetVer = rel.versionName
        backgroundMode = background
        if (!background) showProgressDialog(activity, rel.versionName)

        Thread {
            val tmp = File(activity.cacheDir, "$APK_NAME.part")
            val out = File(activity.cacheDir, APK_NAME)
            try {
                if (tmp.exists()) tmp.delete()
                val conn = URL(rel.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "W-IUI-Updater")
                conn.setRequestProperty("Accept", "application/octet-stream")
                val total = try { conn.contentLengthLong } catch (e: Exception) { -1L }

                var read = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val p = ((read * 100) / total).toInt().coerceIn(0, 100)
                                if (p != lastPct) {
                                    lastPct = p
                                    progress = p
                                    updateProgress(activity, p)
                                }
                            }
                        }
                    }
                }
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out) || out.length() < 100_000) {
                    throw IllegalStateException("文件不完整")
                }
                progress = 100
                state = "done"
                closeProgress(activity)
                try {
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        Toast.makeText(activity, "下载完成，开始安装", Toast.LENGTH_SHORT).show()
                        install(activity)
                    }
                } catch (e: Exception) {
                }
            } catch (e: Exception) {
                state = "failed"
                if (tmp.exists()) tmp.delete()
                closeProgress(activity)
                try {
                    activity.runOnUiThread {
                        Toast.makeText(activity, "下载失败：${e.message ?: "网络中断"}", Toast.LENGTH_LONG).show()
                    }
                } catch (x: Exception) {
                }
            }
        }.start()
    }

    fun install(activity: Activity) {
        val apk = File(activity.cacheDir, APK_NAME)
        if (!apk.exists()) {
            Toast.makeText(activity, "安装包不在，重新下载一次", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "请允许「安装未知应用」后会自动继续", Toast.LENGTH_LONG).show()
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                )
            } catch (e: Exception) {
            }
            return
        }

        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(activity, "拉起安装失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}