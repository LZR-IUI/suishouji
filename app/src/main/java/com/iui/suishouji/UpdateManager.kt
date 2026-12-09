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
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 从 GitHub Releases 检查新版本、下载并安装。
 *
 * v1.7.0 重写了下载链路，针对「国内下载慢 / 老是失败」做了四件事：
 * 1) 检查更新：api.github.com 常被墙，改成「直连 + 多个镜像」并发抢答，
 *    再加一份仓库根目录的 update.json 作为兜底（纯静态文件，镜像都认）。
 * 2) 下载线路：先并发测速（各线路各拉一小段，比谁快），自动选最快的；
 *    直连不行就直接走镜像，不用用户干预。
 * 3) 分片并发：文件切成 4 段同时下载，而且每段尽量走不同线路，
 *    单线路被限速时能把几家的带宽叠起来；文件小自动降成 2 段。
 * 4) 断点/重试/校验：卡住 20 秒自动换线路重试（最多 3 轮）；
 *    下完用 PackageManager 解析 APK，包名和 versionCode 都对得上才算成功，
 *    缓存里已有同版本安装包就直接装，不再重复下载。
 */
object UpdateManager {

    const val OWNER = "LZR-IUI"
    const val REPO = "suishouji"

    private const val PREF = "app"
    private const val KEY_SKIP = "skip_code"
    private const val APK_NAME = "update.apk"

    /** 下载线路：空串 = 直连 GitHub，其余是前缀式镜像 */
    private val PROXIES = arrayOf(
        "",
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://github.moeyy.xyz/",
        "https://hub.gitmirror.com/"
    )

    private const val API_PATH = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val JSON_PATH = "https://raw.githubusercontent.com/$OWNER/$REPO/main/update.json"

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
        val notes: String,
        val size: Long
    )

    private data class Cand(
        val url: String,
        val rangeOk: Boolean,
        val size: Long,
        val speed: Double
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

    /* ===================== 检查更新 ===================== */

    private fun conn(url: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = connectMs
        c.readTimeout = readMs
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "W-IUI-Updater/2")
        c.setRequestProperty("Accept", "*/*")
        // 让代理别偷偷 gzip，否则 contentLength 不可信、进度条会乱跳
        c.setRequestProperty("Accept-Encoding", "identity")
        c.setRequestProperty("Connection", "keep-alive")
        return c
    }

    private fun withMirrors(u: String): List<String> =
        PROXIES.map { if (it.isEmpty()) u else it + u }

    /** 多线路并发抢答，谁先解析成功用谁 */
    private fun firstOf(base: String, parse: (String) -> Release?): Release? {
        val got = AtomicReference<Release?>(null)
        val done = CountDownLatch(1)
        withMirrors(base).forEach { u ->
            Thread {
                if (got.get() != null) return@Thread
                val r = try { parse(u) } catch (e: Exception) { null }
                if (r != null && got.compareAndSet(null, r)) done.countDown()
            }.apply { isDaemon = true }.start()
        }
        done.await(10, TimeUnit.SECONDS)
        return got.get()
    }

    /**
     * 「要不要整包」只认仓库里的 update.json，不再看 releases/latest。
     *
     * 原因：纯页面迭代（只改 index.html + web.json）会被页面热更新接走，
     * 根本不需要装 16MB 的新包；老逻辑拿 Release 的 versionCode 比大小，
     * 每次发页都会弹一次整包框，白下载一整个 APK。
     *
     * 现在的规则：
     *  - update.json 的 versionCode 只在「改了 Kotlin 原生代码」时才调大 → 才会提示整包；
     *  - update.json 里 native:false 或 apk 为空 → 明确表示这版只是页面变化，不提示；
     *  - update.json 所有线路都读不到，才退回 releases/latest，避免彻底失联。
     */
    private fun latestRelease(): Release? =
        firstOf(JSON_PATH) { parseJson(it) } ?: firstOf(API_PATH) { parseApi(it) }

    private fun parseApi(url: String): Release? {
        val c = conn(url, 7000, 9000)
        try {
            if (c.responseCode != 200) return null
            val body = c.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            val tag = o.optString("tag_name", "").trim()
            val notes = o.optString("body", "")
            val assets = o.optJSONArray("assets") ?: return null

            var apkUrl = ""
            var code = 0
            var size = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (!name.endsWith(".apk", true)) continue
                apkUrl = a.optString("browser_download_url", "")
                size = a.optLong("size", 0L)
                code = Regex("""(\d+)""").findAll(name.removeSuffix(".apk").substringAfterLast('-'))
                    .lastOrNull()?.value?.toIntOrNull() ?: 0
                break
            }
            if (apkUrl.isBlank()) return null

            val vName = tag.removePrefix("v").ifBlank { "1.0.0" }
            if (code == 0) code = versionToCode(vName)
            return Release(code, vName, apkUrl, notes, size)
        } catch (e: Exception) {
            return null
        } finally {
            try { c.disconnect() } catch (e: Exception) {}
        }
    }

    /** 静态兜底：{"versionCode":10700,"versionName":"1.7.0","apk":"suishouji-10700.apk","size":0,"notes":"..."} */
    private fun parseJson(url: String): Release? {
        val c = conn(url, 6000, 8000)
        try {
            if (c.responseCode != 200) return null
            val body = c.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            val code = o.optInt("versionCode", 0)
            if (code <= 0) return null
            val vName = o.optString("versionName", "").ifBlank { "1.0.0" }
            val apkName = o.optString("apk", "").trim()
            // native:false 或 apk 为空 = 这版只改了页面，页面热更新已经在跑，不需要整包
            val needApk = o.optBoolean("native", apkName.isNotEmpty()) && apkName.isNotEmpty()
            val url2 = if (needApk)
                "https://github.com/$OWNER/$REPO/releases/download/v$vName/$apkName"
            else ""
            return Release(code, vName, url2, o.optString("notes", ""), o.optLong("size", 0L))
        } catch (e: Exception) {
            return null
        } finally {
            try { c.disconnect() } catch (e: Exception) {}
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
            val latest = latestRelease()
            try {
                activity.runOnUiThread {
                    state = "idle"
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (latest == null) {
                        if (manual) Toast.makeText(activity, "检查更新失败，稍后再试", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val cur = currentCode(activity)
                    // 只有页面变化：整包不用动，热更新已经在后台换页面了
                    if (latest.apkUrl.isBlank()) {
                        if (manual) Toast.makeText(
                            activity,
                            "已是最新版本 v${currentName(activity)}，无需整包更新",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@runOnUiThread
                    }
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

    /* ===================== 界面 ===================== */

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

    private fun humanSize(b: Long): String = when {
        b >= 1024L * 1024 * 1024 -> String.format("%.2f GB", b / 1024.0 / 1024 / 1024)
        b >= 1024L * 1024 -> String.format("%.1f MB", b / 1024.0 / 1024)
        b >= 1024 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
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
            val extra = if (rel.size > 0) "\n\n安装包 ${humanSize(rel.size)}，自动选最快线路下载。" else ""
            text = rel.notes.replace(Regex("""[#*`>-]"""), "").trim()
                .ifBlank { "修了点问题，建议更新到最新版。" }.take(360) + extra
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
            text = "正在找最快线路…"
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

    private fun setPhase(activity: Activity, s: String) {
        if (backgroundMode) return
        try {
            activity.runOnUiThread { pct?.text = s; bar?.isIndeterminate = true }
        } catch (e: Exception) {
        }
    }

    private fun updateProgress(activity: Activity, p: Int, detail: String) {
        if (backgroundMode) return
        try {
            activity.runOnUiThread {
                bar?.isIndeterminate = false
                bar?.progress = p
                pct?.text = if (detail.isBlank()) "$p%" else "$p% · $detail"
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

    /* ===================== 下载 ===================== */

    private fun startDownload(activity: Activity, rel: Release, background: Boolean) {
        state = "downloading"
        progress = 0
        targetVer = rel.versionName
        backgroundMode = background
        if (!background) showProgressDialog(activity, rel.versionName)

        Thread {
            val out = File(activity.cacheDir, APK_NAME)
            // 上次已经完整下好，且版本对得上 → 直接装
            if (out.exists() && verifyApk(activity, out, rel.versionCode)) {
                state = "done"
                progress = 100
                closeProgress(activity)
                runInstall(activity)
                return@Thread
            }
            val part = File(activity.cacheDir, "$APK_NAME.part")
            var ok = false
            var errMsg = "网络中断"
            for (attempt in 1..3) {
                if (attempt > 1) {
                    setPhase(activity, "线路不稳，第 $attempt 次重试…")
                    try { Thread.sleep(800) } catch (e: Exception) {}
                }
                try {
                    if (part.exists()) part.delete()
                    ok = fetchApk(activity, rel, part)
                    if (ok) break
                } catch (e: Exception) {
                    errMsg = e.message ?: "网络中断"
                    if (part.exists()) part.delete()
                }
            }

            if (ok) {
                if (out.exists()) out.delete()
                if (!part.renameTo(out) || !verifyApk(activity, out, rel.versionCode)) {
                    if (out.exists()) out.delete()
                    state = "failed"
                    closeProgress(activity)
                    try {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "安装包校验没过，再试一次", Toast.LENGTH_LONG).show()
                        }
                    } catch (e: Exception) {}
                    return@Thread
                }
                progress = 100
                state = "done"
                closeProgress(activity)
                runInstall(activity)
            } else {
                state = "failed"
                if (part.exists()) part.delete()
                closeProgress(activity)
                try {
                    activity.runOnUiThread {
                        Toast.makeText(activity, "下载失败：$errMsg", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {}
            }
        }.start()
    }

    private fun runInstall(activity: Activity) {
        try {
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                Toast.makeText(activity, "下载完成，开始安装", Toast.LENGTH_SHORT).show()
                install(activity)
            }
        } catch (e: Exception) {
        }
    }

    /** 一次完整下载：测速选线路 → 分片并发（或单流）→ 落盘 */
    private fun fetchApk(activity: Activity, rel: Release, part: File): Boolean {
        setPhase(activity, "正在测速，找最快线路…")
        val cands = probe(rel)
        if (cands.isEmpty()) throw IllegalStateException("所有线路都连不上")

        val best = cands.first()
        var total = rel.size
        if (total <= 0) total = best.size
        if (total <= 0) total = cands.map { it.size }.maxOrNull() ?: -1L

        val ranged = cands.filter { it.rangeOk && it.size > 0 }
        if (ranged.isNotEmpty() && total > 0) {
            setPhase(activity, "走 ${hostOf(best.url)}，" + (if (ranged.size > 1) "多线路并发" else "4 线程") + "下载…")
            if (getParallel(activity, ranged.ifEmpty { cands }, total, part, rel.size)) return true
            // 分片失败 → 退回单流再兜一次
            setPhase(activity, "分片不稳，改用单线程…")
        }

        for (c in cands) {
            setPhase(activity, "从 ${hostOf(c.url)} 单线程下载…")
            if (getSingle(activity, c, total, part)) return true
        }
        return false
    }

    private fun hostOf(u: String): String = try {
        URL(u).host.removePrefix("www.")
    } catch (e: Exception) {
        "GitHub"
    }

    /** 各线路并发拉 256KB 试水，按速度排序 */
    private fun probe(rel: Release): List<Cand> {
        val res = Collections.synchronizedList(mutableListOf<Cand>())
        val threads = withMirrors(rel.apkUrl).map { u ->
            Thread {
                var ref: HttpURLConnection? = null
                try {
                    val c = conn(u, 3500, 6000)
                    ref = c
                    c.setRequestProperty("Range", "bytes=0-262143")
                    val code = c.responseCode
                    if (code != 200 && code != 206) return@Thread
                    val size = if (code == 206)
                        c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                    else c.contentLengthLong
                    val t0 = System.currentTimeMillis()
                    var got = 0L
                    val buf = ByteArray(16 * 1024)
                    c.inputStream.use { ins ->
                        while (got < 262144L && System.currentTimeMillis() - t0 < 2500) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            got += n
                        }
                    }
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1)
                    if (got >= 8192) res.add(Cand(u, code == 206, size, got.toDouble() / ms))
                } catch (e: Exception) {
                } finally {
                    try { ref?.disconnect() } catch (e: Exception) {}
                }
            }.apply { isDaemon = true; start() }
        }
        threads.forEach { it.join(9000) }
        return res.sortedByDescending { it.speed }
    }

    /** 分片并发：每片优先走不同线路，把几家带宽叠起来 */
    private fun getParallel(
        activity: Activity,
        cands: List<Cand>,
        total: Long,
        part: File,
        expect: Long
    ): Boolean {
        val threads = if (total >= 6L * 1024 * 1024) 4 else 2
        val chunk = ((total + threads - 1) / threads)
        val raf = RandomAccessFile(part, "rw")
        raf.setLength(total)
        val abort = AtomicBoolean(false)
        val bytes = AtomicLong(0)

        val workers = (0 until threads).map { i ->
            val start = i * chunk
            val end = minOf(total, start + chunk) - 1
            Thread {
                val first = cands[i % cands.size]
                val order = mutableListOf(first)
                cands.filter { it.url != first.url }.forEach { order.add(it) }
                for (cand in order) {
                    if (abort.get()) return@Thread
                    try {
                        if (getRange(cand.url, start, end, raf, abort, bytes)) return@Thread
                    } catch (e: Exception) {
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        var lastRead = 0L
        var lastT = System.currentTimeMillis()
        var lastSpeedT = lastT
        var lastSpeedB = 0L
        while (workers.any { it.isAlive }) {
            try { Thread.sleep(400) } catch (e: Exception) {}
            val now = bytes.get()
            val t = System.currentTimeMillis()
            if (now > lastRead) {
                lastRead = now
                lastT = t
            } else if (t - lastT > 20000) {
                abort.set(true)
            }
            val p = if (total > 0) ((now * 100) / total).toInt().coerceIn(0, 100) else 0
            if (p != progress) {
                progress = p
                val sp = if (t - lastSpeedT > 800) {
                    val v = (now - lastSpeedB) * 1000.0 / (t - lastSpeedT)
                    lastSpeedB = now; lastSpeedT = t
                    speedText(v, total - now)
                } else ""
                updateProgress(activity, p, sp)
            }
        }
        workers.forEach { it.join(2000) }
        try { raf.close() } catch (e: Exception) {}

        val read = bytes.get()
        if (read <= 0) return false
        if (expect > 0 && read != expect) return false
        if (total > 0 && read < total) return false
        if (part.length() != read) return false
        return true
    }

    private fun getRange(
        url: String,
        start: Long,
        end: Long,
        raf: RandomAccessFile,
        abort: AtomicBoolean,
        bytes: AtomicLong
    ): Boolean {
        val c = conn(url, 6000, 14000)
        c.setRequestProperty("Range", "bytes=$start-$end")
        try {
            if (c.responseCode != 206) return false
            var pos = start
            c.inputStream.use { ins ->
                val buf = ByteArray(32 * 1024)
                while (pos <= end && !abort.get()) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    val take = minOf(n.toLong(), end - pos + 1).toInt()
                    synchronized(raf) {
                        raf.seek(pos)
                        raf.write(buf, 0, take)
                    }
                    pos += take
                    bytes.addAndGet(take.toLong())
                }
            }
            return pos > end
        } finally {
            try { c.disconnect() } catch (e: Exception) {}
        }
    }

    private fun getSingle(activity: Activity, cand: Cand, total: Long, part: File): Boolean {
        val c = conn(cand.url, 8000, 20000)
        try {
            val code = c.responseCode
            if (code !in 200..299) return false
            val len = if (total > 0) total else c.contentLengthLong
            var read = 0L
            var lastPct = -1
            var lastT = System.currentTimeMillis()
            var lastB = 0L
            c.inputStream.use { ins ->
                FileOutputStream(part).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        read += n
                        if (len > 0) {
                            val p = ((read * 100) / len).toInt().coerceIn(0, 100)
                            if (p != lastPct) {
                                lastPct = p
                                progress = p
                                val t = System.currentTimeMillis()
                                val sp = if (t - lastT > 800) {
                                    val v = (read - lastB) * 1000.0 / (t - lastT)
                                    lastB = read; lastT = t
                                    speedText(v, len - read)
                                } else ""
                                updateProgress(activity, p, sp)
                            }
                        }
                    }
                }
            }
            if (len > 0 && read < len) return false
            if (part.length() <= 0) return false
            return true
        } finally {
            try { c.disconnect() } catch (e: Exception) {}
        }
    }

    private fun speedText(bps: Double, remain: Long): String {
        if (bps <= 0) return ""
        val s = if (bps >= 1024 * 1024) String.format("%.1f MB/s", bps / 1024 / 1024)
        else String.format("%.0f KB/s", bps / 1024)
        if (remain <= 0) return s
        val sec = (remain / bps).toLong()
        val eta = when {
            sec >= 60 -> "${sec / 60}分${sec % 60}秒"
            sec > 0 -> "${sec}秒"
            else -> "马上好"
        }
        return "$s · 剩 $eta"
    }

    /** 用系统解析 APK：包名 + versionCode 对得上才算下载成功（比只看大小靠谱） */
    private fun verifyApk(ctx: Context, f: File, code: Int): Boolean {
        if (!f.exists() || f.length() < 500_000) return false
        return try {
            val info = ctx.packageManager.getPackageArchiveInfo(f.absolutePath, 0) ?: return false
            val vc = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt()
            else @Suppress("DEPRECATION") info.versionCode
            info.packageName == ctx.packageName && vc == code
        } catch (e: Exception) {
            false
        }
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
