package com.iui.suishouji

import android.content.Context
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 页面热更新。
 *
 * 为什么做这个：APK 里 11MB 是 ML Kit 的 OCR 引擎 .so、7MB 是 dex，
 * 而真正每天在改的只有 assets/index.html（约 240KB，压缩后 ~70KB）。
 * 每次改页面都重下 16MB 太亏，所以把页面拆出来单独走一条更新链路。
 *
 * 关键取舍：不改 WebView 的加载地址。
 * 仍然 loadUrl("file:///android_asset/index.html")，只是用
 * WebViewClient.shouldInterceptRequest 把这次请求的响应体换成
 * filesDir/page/index.html 的内容。
 * 这样文档来源（file://）不变 → localStorage / IndexedDB 里的记账数据
 * 不会有任何迁移风险；拦截失败时自动退回内置页面，最坏结果只是没热更新。
 *
 * 自愈：新页面写盘前把旧页面备份成 prev.html；页面加载成功后由 JS 回调
 * pageReady() 确认。若连续两次启动都没收到确认，下一次启动自动回滚备份。
 */
object WebPage {

    private const val PREF = "app"
    private const val K_VER = "web_ver"        // 当前生效的页面版本
    private const val K_PENDING = "web_pend"   // 待确认的新页面版本
    private const val K_RETRY = "web_retry"    // 未确认的启动次数
    private const val K_OFF = "web_off"        // 用户/自检关掉热更新

    private const val OWNER = "LZR-IUI"
    private const val REPO = "suishouji"
    private const val MANIFEST = "https://raw.githubusercontent.com/$OWNER/$REPO/main/web.json"
    private const val PAGE = "https://raw.githubusercontent.com/$OWNER/$REPO/main/app/src/main/assets/index.html"

    /** 与 UpdateManager 同一套镜像，raw 文件也认 */
    private val MIRRORS = arrayOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "",
        "https://github.moeyy.xyz/",
        "https://hub.gitmirror.com/"
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    private fun dir(ctx: Context) = File(ctx.filesDir, "page")
    fun hotFile(ctx: Context) = File(dir(ctx), "index.html")
    private fun prevFile(ctx: Context) = File(dir(ctx), "prev.html")
    private fun tmpFile(ctx: Context) = File(dir(ctx), "index.tmp")

    /* ===================== 版本号 ===================== */

    /** 内置页面里写的 PAGE_VER=xxx */
    fun bundledVer(ctx: Context): Int = try {
        val buf = CharArray(4096)
        val sb = StringBuilder()
        ctx.assets.open("index.html").use { ins ->
            val rd = ins.bufferedReader()
            var n = rd.read(buf)
            while (n > 0 && sb.length < 4096) { sb.append(buf, 0, n); n = rd.read(buf) }
        }
        Regex("""PAGE_VER\s*=\s*(\d+)""").find(sb)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    } catch (e: Exception) {
        0
    }

    fun currentVer(ctx: Context): Int =
        prefs(ctx).getInt(K_VER, 0).takeIf { it > 0 } ?: bundledVer(ctx)

    /**
     * 加载地址里带的口令。热更新装上的页面还没被确认时用它的版本号，
     * 这样每次换页 URL 都不同，WebView 不会把旧的 android_asset 响应从缓存里端出来。
     */
    fun navToken(ctx: Context): Int {
        val p = prefs(ctx)
        val pend = p.getInt(K_PENDING, 0)
        return if (pend > 0) pend else currentVer(ctx)
    }

    /* ===================== 启动时的准备 ===================== */

    /** 每次启动调一次：安装包升级后覆盖内置页、坏页自动回滚 */
    fun beginSession(ctx: Context) {
        val p = prefs(ctx)

        // 1) 上次写入的新页面有没有被 pageReady 确认过
        val pending = p.getInt(K_PENDING, 0)
        if (pending > 0) {
            val n = p.getInt(K_RETRY, 0) + 1
            if (n >= 2) {
                if (restorePrev(ctx)) {
                    p.edit().putInt(K_VER, verOf(prevFile(ctx))).apply()
                } else {
                    hotFile(ctx).delete()
                    p.edit().putInt(K_VER, 0).apply()
                }
                p.edit().putInt(K_PENDING, 0).putInt(K_RETRY, 0).apply()
            } else {
                p.edit().putInt(K_RETRY, n).apply()
            }
        }

        // 2) 装了新 APK：内置页比本地新就以内置为准（重装/升级一定拿到最新页面）
        val bv = bundledVer(ctx)
        if (bv > 0 && bv > p.getInt(K_VER, 0)) {
            if (copyAsset(ctx)) {
                p.edit().putInt(K_VER, bv).putInt(K_PENDING, 0).putInt(K_RETRY, 0).apply()
            }
        }
    }

    /** 页面脚本启动成功后回调，确认这一版可用 */
    fun markReady(ctx: Context, ver: Int) {
        val p = prefs(ctx)
        val pend = p.getInt(K_PENDING, 0)
        val e = p.edit()
        if (pend > 0) {
            if (ver >= pend) {
                // 真的跑起来了：这一版成为当前版本
                e.putInt(K_VER, ver).putInt(K_PENDING, 0).putInt(K_RETRY, 0)
            } else {
                // 报上来的是旧版本 → 说明这次没换成，版本号不要跟着退回去
                e.putInt(K_RETRY, p.getInt(K_RETRY, 0) + 1)
            }
        } else if (ver > 0) {
            e.putInt(K_VER, ver)
        }
        e.apply()
    }

    /** 把内置页面拷到本地，作为热更新的基线 */
    private fun copyAsset(ctx: Context): Boolean = try {
        dir(ctx).mkdirs()
        val hot = hotFile(ctx)
        if (hot.exists() && hot.length() > 20000L) {
            val bk = prevFile(ctx)
            bk.delete()
            hot.copyTo(bk, overwrite = true)
        }
        val tmp = tmpFile(ctx)
        ctx.assets.open("index.html").use { ins ->
            FileOutputStream(tmp).use { out -> ins.copyTo(out); out.flush(); out.fd.sync() }
        }
        hot.delete()
        if (!tmp.renameTo(hot)) {
            tmp.copyTo(hot, overwrite = true)
            tmp.delete()
        }
        hot.exists() && hot.length() > 20000L
    } catch (e: Exception) {
        false
    }

    /* ===================== 拦截：用本地页顶替内置页 ===================== */
    fun intercept(ctx: Context, url: String?): WebResourceResponse? {
        if (url == null) return null
        if (!url.contains("/android_asset/index.html")) return null
        if (prefs(ctx).getBoolean(K_OFF, false)) return null
        val f = hotFile(ctx)
        if (!f.exists() || f.length() < 20000L) return null
        return try {
            WebResourceResponse(
                "text/html", "utf-8", 200, "OK",
                mapOf(
                    "Cache-Control" to "no-cache, no-store, must-revalidate",
                    "Pragma" to "no-cache",
                    "Expires" to "0"
                ),
                f.inputStream()
            )
        } catch (e: Exception) {
            null
        }
    }

    /* ===================== 检查并下载新页面 ===================== */

    fun autoCheck(ctx: Context, manual: Boolean, cb: (JSONObject) -> Unit) {
        Thread {
            val r = try {
                fetch(ctx)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("err", e.message ?: "网络异常")
            }
            if (manual) r.put("manual", true)
            cb(r)
        }.apply { isDaemon = true }.start()
    }

    private fun fetch(ctx: Context): JSONObject {
        val man = getText(MANIFEST, 9000) ?: return JSONObject().put("ok", false).put("err", "取不到版本清单")
        val m = try { JSONObject(man) } catch (e: Exception) {
            return JSONObject().put("ok", false).put("err", "版本清单格式不对")
        }
        val ver = m.optInt("ver", 0)
        val sha = m.optString("sha256", "").lowercase()
        if (ver <= 0) return JSONObject().put("ok", false).put("err", "版本清单缺 ver")

        val cur = currentVer(ctx)
        if (ver <= cur) return JSONObject().put("ok", true).put("updated", false).put("ver", cur)
        // 同一版已经下过、只是还没被确认：文件在手，别再重复下载（也就不再重复弹提示）
        if (prefs(ctx).getInt(K_PENDING, 0) == ver) {
            return JSONObject().put("ok", true).put("updated", false).put("ver", ver)
        }

        val body = getBytes(PAGE, 20000) ?: return JSONObject().put("ok", false).put("err", "页面下载失败")
        if (body.size < 20000) return JSONObject().put("ok", false).put("err", "页面内容不完整")
        if (sha.isNotBlank() && sha256(body) != sha) {
            return JSONObject().put("ok", false).put("err", "校验不一致，放弃这次更新")
        }
        if (!apply(ctx, body, ver)) return JSONObject().put("ok", false).put("err", "写文件失败")
        return JSONObject().put("ok", true).put("updated", true).put("ver", ver).put("size", body.size)
    }

    /** 原子写入：tmp → 备份旧页 → 换上新页 */
    private fun apply(ctx: Context, body: ByteArray, ver: Int): Boolean = try {
        dir(ctx).mkdirs()
        val tmp = tmpFile(ctx)
        FileOutputStream(tmp).use { it.write(body); it.flush(); it.fd.sync() }
        val hot = hotFile(ctx)
        if (hot.exists()) {
            val bk = prevFile(ctx)
            bk.delete()
            hot.copyTo(bk, overwrite = true)
        }
        hot.delete()
        val ok = tmp.renameTo(hot)
        if (!ok) {
            tmp.copyTo(hot, overwrite = true)
            tmp.delete()
        }
        prefs(ctx).edit()
            .putInt(K_PENDING, ver)
            .putInt(K_RETRY, 0)
            .putBoolean(K_OFF, false)
            .apply()
        true
    } catch (e: Exception) {
        false
    }

    private fun restorePrev(ctx: Context): Boolean = try {
        val bk = prevFile(ctx)
        if (!bk.exists() || bk.length() < 20000L) false else {
            val hot = hotFile(ctx)
            hot.delete()
            bk.copyTo(hot, overwrite = true)
            true
        }
    } catch (e: Exception) {
        false
    }

    private fun verOf(f: File): Int = try {
        val s = f.inputStream().bufferedReader().use { it.readText().take(4096) }
        Regex("""PAGE_VER\s*=\s*(\d+)""").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    } catch (e: Exception) {
        0
    }

    /* ===================== 网络小工具 ===================== */

    private fun conn(url: String, readMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 7000
        c.readTimeout = readMs
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "W-IUI-Updater/2")
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("Accept-Encoding", "identity")
        return c
    }

    private fun getText(url: String, readMs: Int): String? = getBytes(url, readMs)?.let {
        try { String(it, Charsets.UTF_8) } catch (e: Exception) { null }
    }

    private fun getBytes(url: String, readMs: Int): ByteArray? {
        for (pre in MIRRORS) {
            val u = if (pre.isEmpty()) url else pre + url
            try {
                val c = conn(u, readMs)
                try {
                    if (c.responseCode != 200) continue
                    val b = c.inputStream.use { it.readBytes() }
                    if (b.isNotEmpty()) return b
                } finally {
                    try { c.disconnect() } catch (e: Exception) {}
                }
            } catch (e: Exception) {
                // 换下一条线路
            }
        }
        return null
    }

    private fun sha256(b: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(b)
        val sb = StringBuilder(d.size * 2)
        d.forEach { sb.append(String.format("%02x", it)) }
        return sb.toString()
    }
}
