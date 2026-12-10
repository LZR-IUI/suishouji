package com.iui.suishouji

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * 页面加载（新方案）。
 *
 * 以前的做法：地址仍是 file:///android_asset/index.html，用 shouldInterceptRequest 把内容
 * 换成 filesDir 里的新页面。真机上换完 reload 还是把旧页面端出来（同地址被缓存），
 * 结果「提示已更新到 v224、实际还是 v223」。
 *
 * 现在：页面走一套自己的 https 地址（w-i-ui.page），所有请求都由拦截器直接应答，
 * 新页面从 filesDir 现读、带 no-store、每次换页还换 query，缓存这条路彻底断掉。
 *
 * 换地址会让 localStorage 换一个 origin，所以首次切换要做一次搬迁：
 *   1. 先用一个临时 WebView 在旧地址（asset）把 localStorage 整份 dump 出来存进 prefs
 *   2. 再让新地址先加载一张 boot 页，把这份数据写回去，然后跳到正式页面
 *   3. 正式页面回调 pageReady 之后才清掉备份；任何一步失败都退回旧地址，账本不受影响
 */
object PageHost {

    private const val HOST = "https://w-i-ui.page"
    private const val PREF = "page_host"
    private const val K_DOM2 = "dom2"      // 已经切到新地址
    private const val K_DUMP = "ls_dump"   // 旧地址 localStorage 的整份备份
    private const val K_ACTIVE = "active"  // 这一次真的跑在新地址上

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun pageFile(ctx: Context): File = WebPage.hotFile(ctx)

    private fun token(ctx: Context): Int = WebPage.navToken(ctx)

    private fun indexUrl(ctx: Context): String =
        "$HOST/p/index.html?p=${token(ctx)}&v=${UpdateManager.currentCode(ctx)}"

    /* ================= 首次启动：搬迁 / 直接加载 ================= */

    fun start(activity: Activity, web: WebView) {
        prefs(activity).edit().putBoolean(K_ACTIVE, false).apply()
        if (prefs(activity).getBoolean(K_DOM2, false)) {
            initialLoad(activity, web)
            return
        }
        migrate(activity) { ok ->
            if (ok) {
                prefs(activity).edit().putBoolean(K_DOM2, true).apply()
                initialLoad(activity, web)
            } else {
                // 搬迁没成：这次先按旧地址跑，数据一点不动，下次启动再试
                web.loadUrl("file:///android_asset/index.html?v=${UpdateManager.currentCode(activity)}")
            }
        }
    }

    private fun initialLoad(ctx: Context, web: WebView) {
        val dump = prefs(ctx).getString(K_DUMP, "") ?: ""
        if (dump.isNotEmpty()) {
            web.loadUrl("$HOST/p/boot.html?p=${token(ctx)}&v=${UpdateManager.currentCode(ctx)}")
        } else {
            web.loadUrl(indexUrl(ctx))
        }
    }

    /** 换上新页面后重新拉起整页（换 query + 关缓存，不会再拿旧的） */
    fun reload(activity: Activity, web: WebView) {
        try {
            web.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            web.clearCache(true)
            web.loadUrl("$HOST/p/index.html?p=${token(activity)}&t=${System.currentTimeMillis()}&v=${UpdateManager.currentCode(activity)}")
        } catch (e: Exception) {
            try { web.reload() } catch (e2: Exception) {}
        }
    }

    /** 页面真跑起来了：确认是在新地址上，备份才可以清 */
    fun onPageReady(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean(K_ACTIVE, false)) return
        if (p.getString(K_DUMP, "")!!.isNotEmpty()) {
            p.edit().putString(K_DUMP, "").apply()
        }
    }

    /* ================= 应答 ================= */

    fun intercept(ctx: Context, request: WebResourceRequest?): WebResourceResponse? {
        val u = request?.url?.toString() ?: return null
        if (!u.startsWith(HOST)) return null
        val path = u.substring(HOST.length)
        return when {
            path.startsWith("/p/index.html") -> pageHtml(ctx)
            path.startsWith("/p/boot.html") -> bootHtml(ctx)
            else -> null
        }
    }

    private fun pageHtml(ctx: Context): WebResourceResponse? =
        try {
            val f = pageFile(ctx)
            val ins: InputStream = if (f.exists() && f.length() > 20000L) f.inputStream()
            else ctx.assets.open("index.html")
            try { prefs(ctx).edit().putBoolean(K_ACTIVE, true).apply() } catch (e: Exception) {}
            noStore("text/html", ins)
        } catch (e: Exception) {
            null
        }

    private fun bootHtml(ctx: Context): WebResourceResponse {
        val dump = (prefs(ctx).getString(K_DUMP, "") ?: "").ifEmpty { "[]" }.replace("</", "<\\/")
        val next = indexUrl(ctx)
        val code = UpdateManager.currentCode(ctx)
        // 写回后核对一下：条数对得上才进新地址；对不上就退回原来的 asset 地址（数据还在原地）
        val body = "<!doctype html><meta charset=\"utf-8\"><title>W-IUI</title>" +
            "<style>html,body{height:100%;margin:0;background:#e6e4df}body{display:flex;align-items:center;justify-content:center;" +
            "font:500 15px/1.4 -apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;color:#2f6a51}</style>" +
            "<div>正在把账本搬过来…</div>" +
            "<script>(function(){var d=$dump;var ok=false;" +
            "try{for(var i=0;i<d.length;i++){try{localStorage.setItem(d[i][0],d[i][1]);}catch(e){}}" +
            "ok=(localStorage.length>=d.length);}catch(e){ok=false;}" +
            "if(ok){location.replace(\"$next\");}else{location.replace(\"file:///android_asset/index.html?v=$code\");}" +
            "})();</script>"
        return noStore("text/html", ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
    }

    private fun noStore(mime: String, ins: InputStream): WebResourceResponse =
        WebResourceResponse(
            mime, "utf-8", 200, "OK",
            mapOf(
                "Cache-Control" to "no-cache, no-store, must-revalidate",
                "Pragma" to "no-cache",
                "Expires" to "0"
            ),
            ins
        )

    /* ================= 旧数据搬迁 ================= */

    private const val PROBE =
        "(function(){try{var a=[];for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);a.push([k,localStorage.getItem(k)]);}" +
            "return JSON.stringify(a);}catch(e){return JSON.stringify([]);}})()"

    private fun migrate(activity: Activity, done: (Boolean) -> Unit) {
        val ui = Handler(Looper.getMainLooper())
        val tmp = WebView(activity)
        var settled = false
        fun finish(ok: Boolean) {
            if (settled) return
            settled = true
            try { tmp.removeAllViews() } catch (e: Exception) {}
            try { tmp.destroy() } catch (e: Exception) {}
            done(ok)
        }
        try {
            tmp.settings.javaScriptEnabled = true
            tmp.settings.domStorageEnabled = true
            tmp.settings.allowFileAccess = true
            tmp.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    try {
                        view?.evaluateJavascript(PROBE, ValueCallback<String> { raw ->
                            val s = try {
                                (JSONTokener(raw ?: "").nextValue() as? String) ?: ""
                            } catch (e: Exception) {
                                ""
                            }
                            val arr = try { JSONArray(s) } catch (e: Exception) { null }
                            if (arr == null) {
                                finish(false)
                            } else {
                                if (arr.length() > 0) {
                                    prefs(activity).edit().putString(K_DUMP, s).apply()
                                }
                                finish(true)   // 真的空也算成功：没有可丢的东西
                            }
                        })
                    } catch (e: Exception) {
                        finish(false)
                    }
                }
            }
            tmp.loadUrl("file:///android_asset/index.html")
            ui.postDelayed({ finish(false) }, 7000)
        } catch (e: Exception) {
            finish(false)
        }
    }
}
