package com.iui.suishouji

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : Activity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var receiver: BroadcastReceiver? = null

    /** 系统栏（状态栏 / 小白条）高度，单位 dp，注入给页面的 --safe-t / --safe-b */
    private var barTopDp = 0f
    private var barBottomDp = 0f

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 边到边：让页面背景一直铺到状态栏和导航条底下，这两个区域不再是窗口底色块
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        applyBarIcons(false)

        val root = FrameLayout(this)
        web = WebView(this)
        root.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        // 系统栏高度随时可能变（旋转、手势条切换），实时把值喂给页面
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val d = resources.displayMetrics.density
            barTopDp = i.top / d
            barBottomDp = i.bottom / d
            injectSafeArea()
            insets
        }
        ViewCompat.requestApplyInsets(root)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        WebView.setWebContentsDebuggingEnabled(true)

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.grant(request.resources)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                return try {
                    startActivityForResult(fileChooserParams?.createIntent(), 1001)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        web.webViewClient = object : WebViewClient() {
            /** 热更新：地址仍是 android_asset/index.html，内容换成 filesDir 里的新页面 */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? =
                WebPage.intercept(this@MainActivity, request?.url?.toString())

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (u.startsWith("file://")) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                    true
                } catch (e: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectSafeArea()
                view?.evaluateJavascript("window.__nativeOnPay&&window.__nativeOnPay()", null)
            }
        }

        web.addJavascriptInterface(Bridge(), "AndroidNative")
        WebPage.beginSession(this)
        web.loadUrl("file:///android_asset/index.html?p=${WebPage.navToken(this)}&v=${UpdateManager.currentCode(this)}")

        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                web.post {
                    web.evaluateJavascript("window.__nativeOnPay&&window.__nativeOnPay()", null)
                    Toast.makeText(this@MainActivity, "已自动记一笔", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val filter = IntentFilter(PayListenerService.ACTION_NEW_PAY)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2001)
        }

        if (!hasSmsPerm()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS),
                2002
            )
        }

        if (!isNotifyAccessOn() && !getSharedPreferences("app", MODE_PRIVATE).getBoolean("asked_notify", false)) {
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("asked_notify", true).apply()
            AlertDialog.Builder(this)
                .setTitle("开启自动记账")
                .setMessage("W-IUI 靠两条路自动记账：\n\n1. 银行短信 —— 收短信就记，需要「短信」权限。\n2. 通知使用权 —— 短信被系统拦了时的备用通道。\n\n下一步跳到系统设置，找到「W-IUI」打开开关即可。")
                .setPositiveButton("去开启") { _, _ -> openNotifySettings() }
                .setNegativeButton("稍后", null)
                .show()
        }

        // 启动即自动检查更新（跳过过的版本不会再打扰）
        web.postDelayed({ UpdateManager.check(this, false, true) }, 1200)
        // 页面热更新单独一条链路：只下 ~70KB，APK 不动
        web.postDelayed({ autoPageUpdate() }, 3400)
    }

    /**
     * 换上新页面后重新拉起。
     * 不能用 reload()：地址没变，WebView 很可能直接把上一次次页面的响应从缓存里端出来，
     * 结果「提示已更新到 v223、实际跑的还是 v222」。这里改地址（带上新版本号）+ 关缓存 + 清缓存。
     */
    private fun reloadPage() {
        try {
            web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            web.clearCache(true)
            web.loadUrl(
                "file:///android_asset/index.html?p=" + WebPage.navToken(this) +
                    "&t=" + System.currentTimeMillis() +
                    "&v=" + UpdateManager.currentCode(this)
            )
        } catch (e: Exception) {
            try { web.reload() } catch (e2: Exception) {}
        }
    }

    /** 静默检查页面更新：有就换上并刷新，没有就什么都不做 */
    private fun autoPageUpdate() {
        if (isFinishing || isDestroyed) return
        WebPage.autoCheck(this, false) { r ->
            if (r.optBoolean("updated", false)) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(
                        this@MainActivity,
                        "页面已更新到 v" + r.optInt("ver", 0),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadPage()
                }
            }
        }
    }

    fun isNotifyAccessOn(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(packageName)
    }

    fun hasSmsPerm(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    fun openNotifySettings() {
        try {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openBatterySettings() {
        try {
            val i = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(i)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 1001) {
            val cb = fileCallback ?: return
            fileCallback = null
            val result = if (resultCode == RESULT_OK && data != null)
                WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            else null
            cb.onReceiveValue(result ?: arrayOf())
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && web.canGoBack()) {
            web.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        try {
            receiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    /** 返回手势 / 返回键：先问页面还能不能退一层，页面退到底了才真的退出 */
    private var backPending = false

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (backPending) return
        if (!::web.isInitialized) {
            finish()
            return
        }
        backPending = true
        var settled = false
        val exit = {
            if (!settled) {
                settled = true
                backPending = false
                finish()
            }
        }
        // 页面脚本没响应（异常/未就绪）时兜底，别让返回键卡死
        web.postDelayed({ exit() }, 350)
        web.evaluateJavascript("(window.__onBack&&window.__onBack())===true") { r ->
            if (r == "true") {
                settled = true
                backPending = false
            } else {
                exit()
            }
        }
    }

    /** 把系统栏高度写进页面，页面里 --safe-t / --safe-b 用它避让刘海与小白条 */
    private fun injectSafeArea() {
        if (!::web.isInitialized) return
        val js = "try{" +
            "document.documentElement.style.setProperty('--safe-t','${barTopDp}px');" +
            "document.documentElement.style.setProperty('--safe-b','${barBottomDp}px');" +
            "}catch(e){}"
        web.post {
            try {
                web.evaluateJavascript(js, null)
            } catch (e: Exception) {
            }
        }
    }

    /** 状态栏 / 导航条图标的明暗：深色主题下要浅色图标，浅色主题下要深色图标 */
    private fun applyBarIcons(dark: Boolean) {
        try {
            val c = WindowInsetsControllerCompat(window, window.decorView)
            c.isAppearanceLightStatusBars = !dark
            c.isAppearanceLightNavigationBars = !dark
        } catch (e: Exception) {
        }
    }

    inner class Bridge {

        @JavascriptInterface
        fun appVersion(): String = UpdateManager.currentName(this@MainActivity)

        @JavascriptInterface
        fun drain(): String = PayQueue.allJson(this@MainActivity)

        @JavascriptInterface
        fun consume(idsCsv: String) {
            val ids = idsCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
            PayQueue.consume(this@MainActivity, ids)
        }

        @JavascriptInterface
        fun todaySummary(): String = PayQueue.todayText(this@MainActivity)

        @JavascriptInterface
        fun notifyAccess(): Boolean = isNotifyAccessOn()

        @JavascriptInterface
        fun openNotifySettingsJs() {
            runOnUiThread { openNotifySettings() }
        }

        @JavascriptInterface
        fun openBatterySettingsJs() {
            runOnUiThread { openBatterySettings() }
        }

        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread { UpdateManager.check(this@MainActivity, true) }
            autoPageUpdate()
        }

        /** 页面脚本启动成功后回调，确认这一版页面可用（供热更新自检/回滚） */
        @JavascriptInterface
        fun pageReady(ver: Int) {
            WebPage.markReady(this@MainActivity, ver)
        }

        /** 当前生效的页面版本（内置或热更新下来的） */
        @JavascriptInterface
        fun pageVer(): Int = WebPage.currentVer(this@MainActivity)

        /** 页面切换深色/浅色时同步状态栏图标明暗 */
        @JavascriptInterface
        fun setDarkMode(dark: Boolean) {
            runOnUiThread { applyBarIcons(dark) }
        }

        /** 手动检查页面更新，只下页面不动 APK */
        @JavascriptInterface
        fun checkPageUpdate() {
            WebPage.autoCheck(this@MainActivity, true) { r ->
                val ok = r.optBoolean("ok", false)
                val up = r.optBoolean("updated", false)
                val msg = when {
                    up -> "页面已更新到 v" + r.optInt("ver", 0)
                    !ok -> "页面检查失败：" + r.optString("err", "网络异常")
                    else -> "页面已是最新 v" + r.optInt("ver", 0)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    if (up) reloadPage()
                }
            }
        }

        @JavascriptInterface
        fun updateState(): String = UpdateManager.stateJson()

        /** 自动记账体检：授权、服务连接、最近捕获、队列积压 */
        @JavascriptInterface
        fun diagnose(): String = try {
            org.json.JSONObject().apply {
                put("native", true)
                put("access", isNotifyAccessOn())
                put("sms", hasSmsPerm())
                put("ver", UpdateManager.currentName(this@MainActivity))
                put("diag", PayDiag.json(this@MainActivity))
                put("queue", PayQueue.all(this@MainActivity).size)
                put("summary", PayQueue.todayText(this@MainActivity))
            }.toString()
        } catch (e: Exception) {
            "{\"native\":false}"
        }

        /** 申请短信权限（银行短信自动记账用） */
        @JavascriptInterface
        fun askSmsPerm() {
            runOnUiThread {
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS),
                    2002
                )
            }
        }

        /** 兜底：直接扫最近几天的短信收件箱，补上那些压根没投递广播的短信 */
        @JavascriptInterface
        fun syncSms(days: Int): String = try {
            if (!hasSmsPerm()) {
                org.json.JSONObject().put("ok", false).put("needPerm", true).toString()
            } else {
                SmsInbox.scan(this@MainActivity, days.coerceIn(1, 30))
            }
        } catch (e: Exception) {
            org.json.JSONObject().put("ok", false).put("err", e.message ?: "").toString()
        }

        /** 识别账单截图：结果异步回给页面 window.__onOcr */
        @JavascriptInterface
        fun ocrBill(dataUrl: String) {
            BillOcr.recognize(this@MainActivity, dataUrl) { json -> pushOcr(json) }
        }

        /** 同上，但带用户手选的来源（wechat / alipay），按这两个来源分别识别 */
        @JavascriptInterface
        fun ocrBillChan(dataUrl: String, chan: String) {
            BillOcr.recognize(this@MainActivity, dataUrl, chan) { json -> pushOcr(json) }
        }

        private fun pushOcr(json: String) {
            runOnUiThread {
                try {
                    web.evaluateJavascript("window.__onOcr&&window.__onOcr(${org.json.JSONObject.quote(json)})", null)
                } catch (e: Exception) {
                }
            }
        }

        /** 解析器自检：拿几条典型银行短信跑一遍，确认规则没被改坏 */
        @JavascriptInterface
        fun selfTest(): String {
            val cases = listOf(
                Triple("95588", "工商银行", "【工商银行】您尾号1234卡12月6日14:30消费人民币18.50元，余额5000.00元。"),
                Triple("95555", "招商银行", "【招商银行】您账户8231于12月6日收款人民币25.00元，来自张三。"),
                Triple("95533", "建设银行", "【建设银行】您尾号8888的账户12月6日15:20向李四转账100.00元。"),
                Triple("95588", "", "尾号****卡12月8日07:20支出128.50元，余额12345.67元。")
            )
            val arr = org.json.JSONArray()
            cases.forEachIndexed { i, c ->
                val raw = "${c.second}${c.third}"
                val it0 = try { BankSmsParser.parse(c.first, raw, System.currentTimeMillis()) } catch (e: Exception) { null }
                arr.put(
                    org.json.JSONObject().apply {
                        put("i", i + 1)
                        put("ok", it0 != null)
                        put("bank", BankSmsParser.bankOfSender(c.first))
                        put("type", it0?.type ?: "")
                        put("amount", it0?.amount ?: 0.0)
                        put("note", it0?.note ?: "")
                    }
                )
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun resetDiag() {
            PayDiag.reset(this@MainActivity)
        }

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }
    }
}