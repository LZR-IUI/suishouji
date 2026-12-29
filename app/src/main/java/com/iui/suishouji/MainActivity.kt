package com.iui.suishouji

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AppOpsManager
import android.graphics.Color
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

class MainActivity : Activity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var cameraFile: File? = null
    /** WebDAV 同步：单线程排队，避免并发抢同一个文件 */
    private val davIo: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor()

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
            // 页面自己管缩放（笔记正文双指缩放），别让 WebView 整页放大把按钮一起撑大
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        WebView.setWebContentsDebuggingEnabled(true)

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.grant(request.resources)
            }

            /**
             * 笔记里加照片要用到 <input type=file>：
             * capture 的输入框（拍照）直接拉起系统相机，普通图片输入框走相册选择器。
             */
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                cameraFile = null
                return try {
                    val accepts = fileChooserParams?.acceptTypes?.joinToString(" ") ?: ""
                    val imageOnly = accepts.isEmpty() || accepts.contains("image")
                    val capture = fileChooserParams?.isCaptureEnabled == true
                    // <input multiple> 会带 MODE_OPEN_MULTIPLE，原生这边必须放行多选，否则只能选一张
                    val multi = fileChooserParams?.mode ==
                        WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
                    if (imageOnly && capture) {
                        /* 没有相机权限时先要权限，授完直接接着拉起相机（onRequestPermissionsResult 里续上），
                           不能边要权限边开会把两个弹窗叠在一起 */
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity, Manifest.permission.CAMERA
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            ActivityCompat.requestPermissions(
                                this@MainActivity, arrayOf(Manifest.permission.CAMERA), 2003
                            )
                        } else {
                            startActivityForResult(cameraIntent(), 1001)
                        }
                    } else if (imageOnly) {
                        // 相册：直接用 WebView 给的那条 intent（1.8.45 之前一直这么走，各家 ROM 都认），
                        // 只在多选时补一个 EXTRA_ALLOW_MULTIPLE。
                        // 别用 ACTION_PICK_IMAGES，也别自己套 createChooser —— 部分机型选完回空。
                        val pick = try {
                            fileChooserParams?.createIntent()
                        } catch (e: Exception) {
                            null
                        } ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "image/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*"))
                        }
                        if (pick.type == null) pick.type = "image/*"
                        if (multi) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivityForResult(pick, 1001)
                    } else {
                        startActivityForResult(fileChooserParams?.createIntent(), 1001)
                    }
                    true
                } catch (e: Exception) {
                    cameraFile = null
                    fileCallback = null
                    false
                }
            }
        }

        web.webViewClient = object : WebViewClient() {
            /** 页面走自己的 https 地址，响应全部由 PageHost 直接给，绕开 WebView 缓存 */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? =
                PageHost.intercept(this@MainActivity, request)

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (u.startsWith("file://")) return false
                if (u.startsWith("https://w-i-ui.page")) return false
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
            }
        }

        web.addJavascriptInterface(Bridge(), "AndroidNative")
        WebPage.beginSession(this)
        PageHost.start(this, web)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2001)
        }

        // 启动即自动检查更新（跳过过的版本不会再打扰）
        web.postDelayed({ UpdateManager.check(this, false, true) }, 1200)
        // 页面热更新单独一条链路：只下 ~70KB，APK 不动
        web.postDelayed({ autoPageUpdate() }, 3400)

        // 银行短信：应用在前台时收到新短信，立刻交给页面入账
        try {
            val f = IntentFilter(SmsReceiver.ACTION_SMS_IN)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(smsRx, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(smsRx, f)
            }
        } catch (e: Exception) {
        }
    }

    /** 新短信到达（只在应用活着的这一路，切后台攒着的由页面启动时来取） */
    private val smsRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            flushSms()
        }
    }

    /** 把攒下来的短信交给页面解析入账；页面没起来就先留着 */
    private fun flushSms() {
        if (!::web.isInitialized) return
        try {
            val json = SmsSpool.drain(this)
            if (json.isEmpty() || json == "[]") return
            runOnUiThread { js("window.__smsIn&&window.__smsIn(" + jsStr(json) + ")") }
        } catch (e: Exception) {
        }
    }

    /**
     * 换上新页面后重新拉起。
     * 地址由 PageHost 生成（自带版本号 + 时间戳，且拦截器给的是 no-store），
     * 不会再出现「提示已更新、实际还是旧版」。
     */
    private fun reloadPage() {
        PageHost.reload(this, web)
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

    private fun openBatterySettings() {
        try {
            val i = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(i)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    /** 拉起系统相机，照片先落到 cacheDir，回来后再交给页面 */
    private fun cameraIntent(): Intent {
        val f = File(cacheDir, "shot_" + System.currentTimeMillis() + ".jpg")
        cameraFile = f
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val cam = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
        }
        return cam
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 1001) {
            val cb = fileCallback ?: return
            fileCallback = null
            val cam = cameraFile
            cameraFile = null
            val fromCam = cam != null && cam.exists() && cam.length() > 0 &&
                (data == null || data.data == null)
            // 相册/文件选择器返回：clipData（多选）或 data（单选）都收，并逐个补上读权限，
            // 否则个别 ROM 给的 content:// 读不出来，页面拿到的图就是空的
            val picked = ArrayList<Uri>()
            if (!fromCam && resultCode == RESULT_OK && data != null) {
                data.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount) cd.getItemAt(i)?.uri?.let { picked.add(it) }
                }
                if (picked.isEmpty()) data.data?.let { picked.add(it) }
                for (u in picked) {
                    try { grantUriPermission(packageName, u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) {}
                }
            }
            val result: Array<Uri>? = when {
                fromCam -> arrayOf(FileProvider.getUriForFile(this, "$packageName.fileprovider", cam!!))
                picked.isNotEmpty() -> picked.toTypedArray()
                resultCode == RESULT_OK && data != null ->
                    WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                else -> null
            }
            if ((result == null || result.isEmpty()) && resultCode == RESULT_OK) {
                // 选择器说成了却没给文件：告诉页面一声，别再静默无反应
                try { js("window.__pickFail&&window.__pickFail()") } catch (e: Exception) {}
            }
            cb.onReceiveValue(result ?: arrayOf())
            return
        }
        if (requestCode == REQ_VOICE_SHEET) {
            if (resultCode == RESULT_OK && data != null) {
                val list = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                js("window.__voiceDone(${jsStr(list?.firstOrNull().orEmpty())})")
            } else {
                js("window.__voiceCancel()")
            }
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
            unregisterReceiver(smsRx)
        } catch (e: Exception) {
        }
        try {
            speech?.destroy()
            speech = null
        } catch (e: Exception) {
        }
        restoreVolume()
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

        /**
         * WebDAV（坚果云 / OpenList / Nextcloud）代理：页面发请求，原生走 HttpURLConnection，
         * 绕开网页端拿不到 CORS 头的问题。结果异步回填到 window.__davDone(id, json)。
         */
        @JavascriptInterface
        fun dav(id: String, method: String, url: String, user: String, pass: String, body: String) {
            val ctx = this@MainActivity
            davIo.execute {
                var out = ""
                var keep: java.net.HttpURLConnection? = null
                if (method.equals("mkcol", true)) {
                    // HttpURLConnection 不允许自定义方法，建目录走裸 TLS
                    val code = davMkcol(url, user, pass)
                    out = try {
                        org.json.JSONObject()
                            .put("ok", code in 200..299)
                            .put("code", code)
                            .put("body", "")
                            .toString()
                    } catch (x: Exception) { "{\"ok\":false,\"code\":-1}" }
                    val jsM = "window.__davDone(" + org.json.JSONObject.quote(id) + "," + org.json.JSONObject.quote(out) + ");"
                    ctx.runOnUiThread { try { web.evaluateJavascript(jsM, null) } catch (e: Exception) {} }
                    return@execute
                }
                try {
                    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    keep = c
                    c.requestMethod = method.uppercase()
                    c.connectTimeout = 20000
                    c.readTimeout = 120000
                    c.instanceFollowRedirects = true
                    val tok = android.util.Base64.encodeToString(
                        (user + ":" + pass).toByteArray(Charsets.UTF_8),
                        android.util.Base64.NO_WRAP
                    )
                    c.setRequestProperty("Authorization", "Basic $tok")
                    c.setRequestProperty("User-Agent", "W-IUI-Android")
                    if (method.equals("put", true) || method.equals("post", true)) {
                        c.doOutput = true
                        val ct = if (url.lowercase().endsWith(".bin")) "application/octet-stream" else "application/json; charset=utf-8"
                        c.setRequestProperty("Content-Type", ct)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        c.setFixedLengthStreamingMode(bytes.size)
                        val os = c.outputStream
                        os.write(bytes)
                        os.flush()
                        os.close()
                    }
                    val code = c.responseCode
                    val stream = if (code in 200..299) c.inputStream else c.errorStream
                    val txt = try {
                        stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    } catch (e: Exception) { "" }
                    out = org.json.JSONObject()
                        .put("ok", code in 200..299)
                        .put("code", code)
                        .put("body", txt)
                        .toString()
                } catch (e: Exception) {
                    out = try {
                        org.json.JSONObject()
                            .put("ok", false)
                            .put("code", -1)
                            .put("err", e.message ?: e.javaClass.simpleName)
                            .toString()
                    } catch (x: Exception) { "{\"ok\":false,\"code\":-1}" }
                } finally {
                    try { keep?.disconnect() } catch (e: Exception) {}
                }
                val js = "window.__davDone(" + org.json.JSONObject.quote(id) + "," + org.json.JSONObject.quote(out) + ");"
                ctx.runOnUiThread {
                    try { web.evaluateJavascript(js, null) } catch (e: Exception) {}
                }
            }
        }

        /**
         * WebDAV 建目录：HttpURLConnection 不接受 MKCOL 这种自定义方法，
         * 这里用裸 TLS 发一个最小 HTTP/1.1 请求，只读状态码（201/405 都算通）。
         */
        private fun davMkcol(urlStr: String, user: String, pass: String): Int {
            var sock: javax.net.ssl.SSLSocket? = null
            return try {
                val u = java.net.URL(urlStr)
                if (!u.protocol.equals("https", true)) return -1
                val host = u.host
                val port = if (u.port > 0) u.port else 443
                var path = u.path ?: "/"
                if (path.isEmpty()) path = "/"
                if (!path.endsWith("/")) path += "/"
                val s = javax.net.ssl.SSLSocketFactory.getDefault().createSocket(host, port) as javax.net.ssl.SSLSocket
                sock = s
                s.soTimeout = 20000
                val tok = android.util.Base64.encodeToString(
                    (user + ":" + pass).toByteArray(Charsets.UTF_8),
                    android.util.Base64.NO_WRAP
                )
                val req = "MKCOL " + path + " HTTP/1.1\r\n" +
                        "Host: " + host + "\r\n" +
                        "Authorization: Basic " + tok + "\r\n" +
                        "Content-Length: 0\r\n" +
                        "User-Agent: W-IUI-Android\r\n" +
                        "Connection: close\r\n\r\n"
                val os = s.outputStream
                os.write(req.toByteArray(Charsets.UTF_8))
                os.flush()
                val line = s.inputStream.bufferedReader(Charsets.UTF_8).readLine() ?: ""
                val m = Regex("HTTP/1\\.[01] (\\d{3})").find(line)
                m?.groupValues?.get(1)?.toIntOrNull() ?: -1
            } catch (e: Exception) {
                -1
            } finally {
                try { sock?.close() } catch (e: Exception) {}
            }
        }

        /** 1 = 有短信权限，0 = 没给 */
        @JavascriptInterface
        fun smsPerm(): Int =
            if (ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.RECEIVE_SMS
                ) == PackageManager.PERMISSION_GRANTED
            ) 1 else 0

        @JavascriptInterface
        fun askSms() {
            runOnUiThread {
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.RECEIVE_SMS),
                    REQ_SMS
                )
            }
        }

        /** 页面起来时把攒着的短信取走（取完即清空） */
        @JavascriptInterface
        fun takeSms(): String = SmsSpool.drain(this@MainActivity)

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
            runOnUiThread { flushSms() }
            PageHost.onPageReady(this@MainActivity)
        }

        /** 当前生效的页面版本（内置或热更新下来的） */
        @JavascriptInterface
        fun pageVer(): Int = WebPage.currentVer(this@MainActivity)

        /**
         * 把页面给的 dataURL 图片真正写进系统剪贴板。
         * 做法：base64 落地成缓存文件 → FileProvider 换成 content:// → ClipData.newUri 交给系统，
         * 这样在微信、相册、其它笔记 App 里都能“粘贴图片”。成功返回 true。
         */
        @JavascriptInterface
        fun copyImage(dataUrl: String?): Boolean = try {
            val raw = (dataUrl ?: "").trim()
            if (raw.isEmpty()) false else {
                val b64 = if (raw.contains(",")) raw.substringAfter(",") else raw
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                if (bytes.isEmpty()) false else {
                    val dir = File(cacheDir, "clip")
                    if (!dir.exists()) dir.mkdirs()
                    dir.listFiles()?.forEach { if (it.isFile) it.delete() }   // 只留最新一张
                    val f = File(dir, "clip.png")
                    f.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    runOnUiThread {
                        try {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newUri(contentResolver, "照片", uri))
                        } catch (e: Exception) {
                        }
                    }
                    true
                }
            }
        } catch (e: Throwable) {
            false
        }

        /**
         * 反向：把系统剪贴板里的图片读出来交给页面（dataURL）。
         * WebView 的 paste 事件拿不到剪贴板里的图，只能由这里补上；没有图就返回空串。
         */
        @JavascriptInterface
        fun readClipImage(): String = try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) "" else {
                val uri = clip.getItemAt(0).uri
                if (uri == null) "" else {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes == null || bytes.isEmpty()) "" else {
                        val mime = contentResolver.getType(uri) ?: "image/jpeg"
                        if (!mime.startsWith("image/")) "" else
                            "data:" + mime + ";base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    }
                }
            }
        } catch (e: Throwable) {
            ""
        }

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

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }

        /** 笔记/速记里的超链接：交给系统浏览器打开，别让 WebView 自己跑去导航 */
        @JavascriptInterface
        fun openUrl(u: String) {
            val url = u.trim()
            if (url.isEmpty()) return
            runOnUiThread {
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "打不开这个链接", Toast.LENGTH_SHORT).show()
                }
            }
        }

        /** 待办页长按说话：起系统语音识别，边听边把中间结果推回页面 */
        @JavascriptInterface
        fun startVoice() {
            runOnUiThread { beginVoice(false) }
        }

        /** 卡片上点「转文字」：页面把这段录音放出来，这边用麦克风听着它转 */
        @JavascriptInterface
        fun startVoiceLoop() {
            runOnUiThread { beginVoice(true) }
        }

        /** 兜底：直接调起系统自己的语音输入面板 */
        @JavascriptInterface
        fun startVoiceSheet() {
            runOnUiThread { openVoiceSheet() }
        }

        @JavascriptInterface
        fun stopVoice() {
            runOnUiThread { endVoice() }
        }
    }

    /* ================= 语音转待办 ================= */
    private var speech: SpeechRecognizer? = null
    private val vUi = Handler(Looper.getMainLooper())
    private var vHolding = false        // 手指按着 = 一直录，松手才算说完
    private val vBuf = StringBuilder()  // 引擎每识别出一段就攒起来，边录边显示
    private var vClosed = false
    private var vFails = 0
    private var vOnDevice = false   // 当前实例是不是离线识别器
    private var vDevBroken = false  // 离线引擎试过不行就不再试
    private var vStopTask: Runnable? = null
    private var vLoop = false       // true：听的是页面放出来的录音，不是真人说话
    private var vVolSaved = -1      // 回放识别时临时把媒体音量顶上去，完事恢复

    private fun js(code: String) {
        try {
            web.evaluateJavascript(code, null)
        } catch (e: Exception) {
        }
    }

    private fun jsStr(s: String): String =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'")
            .replace("\n", " ").replace("\r", " ") + "'"

    @SuppressLint("MissingPermission")
    private fun beginVoice(loop: Boolean = false) {
        vLoop = loop
        if (!micAllowed()) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                /* 录音本身也要这个权限，顺手要一次，但不弹提示打断录音 */
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC
                )
            }
            js("window.__voiceQuiet('perm')")
            return
        }
        var devOn = false
        if (Build.VERSION.SDK_INT >= 33) {
            devOn = try { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) } catch (e: Exception) { false }
        }
        if (!devOn && !SpeechRecognizer.isRecognitionAvailable(this)) {
            js("window.__voiceQuiet('noservice')")
            return
        }
        if (!ensureSpeech()) {
            js("window.__voiceQuiet('init')")
            return
        }
        cancelStopTask()
        vClosed = false
        vHolding = true
        vFails = 0
        vBuf.setLength(0)
        /* 听录音时把外放音量顶上去，麦克风才拾得到；说话时不动用户的音量 */
        if (vLoop) boostVolume()
        launchVoice()
    }

    /** 没有实例才建；重建时会换上新的监听器 */
    private fun ensureSpeech(): Boolean {
        if (speech != null) return true
        /* 先试离线识别：不经过在线语音服务，国产 ROM 上被拦的概率低得多 */
        var s: SpeechRecognizer? = null
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (!vDevBroken && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                    s = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                    vOnDevice = true
                }
            } catch (e: Exception) {
                s = null
                vOnDevice = false
                vDevBroken = true
            }
        }
        if (s == null) {
            s = try {
                SpeechRecognizer.createSpeechRecognizer(this)
            } catch (e: Exception) {
                null
            }
            vOnDevice = false
        }
        val sr = s ?: return false
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                js("window.__voicePartial(${jsStr(vBuf.toString())})")
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onError(error: Int) {
                if (vClosed) return
                /* 手没松就一直听：静音超时、没匹配、网络抖一下，都自动接着录 */
                if (vHolding) {
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        resetSpeech()
                        vUi.postDelayed({
                            if (vHolding && !vClosed && ensureSpeech()) launchVoice()
                        }, 420)
                        return
                    }
                    if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_SERVER ||
                        error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                    ) {
                        vFails++
                        if (vFails <= 60) {
                            vUi.postDelayed({ if (vHolding && !vClosed) launchVoice() }, 200)
                            return
                        }
                    }
                }
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> onMicRefused("perm")
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> onMicRefused("net")
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    SpeechRecognizer.ERROR_NO_MATCH -> onMicRefused("silence")
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> onMicRefused("busy")
                    SpeechRecognizer.ERROR_AUDIO,
                    SpeechRecognizer.ERROR_CLIENT -> onMicRefused("audio")
                    else -> onMicRefused("deny")
                }
            }

            override fun onResults(results: Bundle?) {
                if (vClosed) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty().trim()
                if (vHolding) {
                    /* 引擎自己判了一句说完，不停，攒起来继续录 */
                    if (text.isNotEmpty()) {
                        if (vBuf.isNotEmpty()) vBuf.append(' ')
                        vBuf.append(text)
                    }
                    vFails = 0
                    js("window.__voicePartial(${jsStr(vBuf.toString())})")
                    vUi.postDelayed({ if (vHolding && !vClosed) launchVoice() }, 140)
                } else {
                    finishVoice(text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (vClosed) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (text.isEmpty()) return
                val all = if (vBuf.isEmpty()) text else vBuf.toString() + " " + text
                js("window.__voicePartial(${jsStr(all)})")
            }
        })
        speech = sr
        return true
    }

    @SuppressLint("MissingPermission")
    private fun launchVoice() {
        val sp = speech ?: return
        val it = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        it.putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
        )
        it.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        it.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        it.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        it.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        /* 听录音时改用原始 MIC 源：默认那套会开回声消除，把我们自己放出来的声音当回声抹掉 */
        if (vLoop) {
            try {
                it.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, MediaRecorder.AudioSource.MIC)
            } catch (e: Exception) {
            }
        }
        /* 默认一两秒不出声就收摊，按住说话会被它偷偷掐断；拉到很长，只在松手时才停 */
        it.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600000L)
        it.putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            600000L
        )
        try {
            sp.startListening(it)
        } catch (e: Exception) {
            /* 离线引擎可能不认这套参数：退回在线识别再试一次，仍不行就静默让录音照旧 */
            if (vOnDevice) {
                vDevBroken = true
                vOnDevice = false
                resetSpeech()
                vUi.postDelayed({
                    if (vHolding && !vClosed) {
                        if (ensureSpeech()) launchVoice() else js("window.__voiceQuiet('init')")
                    }
                }, 160)
            } else {
                js("window.__voiceQuiet('listen')")
            }
        }
    }

    /** 识别这边失败就静默收工：录音由页面自己负责，别弹提示打断用户；原因捎给页面显示 */
    private fun onMicRefused(code: String) {
        vClosed = true
        vHolding = false
        cancelStopTask()
        restoreVolume()
        vBuf.setLength(0)
        js("window.__voiceQuiet(${jsStr(code)})")
    }

    /** 调起系统语音输入面板，说完回传文字 */
    private fun openVoiceSheet() {
        vClosed = true
        vHolding = false
        cancelStopTask()
        vBuf.setLength(0)
        try { speech?.cancel() } catch (e: Exception) {}
        resetSpeech()
        js("window.__voiceSheetStart()")
        val it = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        it.putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
        )
        it.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        it.putExtra(RecognizerIntent.EXTRA_PROMPT, "说完点完成")
        try {
            startActivityForResult(it, REQ_VOICE_SHEET)
        } catch (e: Exception) {
            js("window.__voiceError('这台手机没有语音输入面板，用键盘上的麦克风也行')")
        }
    }

    @SuppressLint("MissingPermission")
    private fun micReallyWorks(): Boolean {
        val f = File(cacheDir, "mic_probe.3gp")
        val r = MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            Thread.sleep(90)
            r.stop()
            r.release()
            true
        } catch (e: Exception) {
            try { r.release() } catch (e2: Exception) {}
            false
        } finally {
            try { f.delete() } catch (e3: Exception) {}
        }
    }

    private fun resetSpeech() {
        try { speech?.destroy() } catch (e: Exception) {}
        speech = null
    }

    /** 临时把媒体音量顶到 85%：太小声麦克风拾不到放出来的录音 */
    private fun boostVolume() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (vVolSaved < 0) vVolSaved = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val want = Math.max(vVolSaved, (max * 0.85f).toInt())
            if (want > vVolSaved) am.setStreamVolume(AudioManager.STREAM_MUSIC, want, 0)
        } catch (e: Exception) {
        }
    }

    private fun restoreVolume() {
        try {
            if (vVolSaved < 0) return
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, vVolSaved, 0)
        } catch (e: Exception) {
        } finally {
            vVolSaved = -1
        }
    }

    private fun finishVoice(tail: String) {
        if (vClosed) return
        vClosed = true
        cancelStopTask()
        vHolding = false
        restoreVolume()
        val extra = tail.trim()
        val all = when {
            vBuf.isEmpty() -> extra
            extra.isEmpty() -> vBuf.toString()
            else -> vBuf.toString() + " " + extra
        }
        vBuf.setLength(0)
        js("window.__voiceDone(${jsStr(all.trim())})")
    }

    private fun errorOut(msg: String) {
        if (vClosed) return
        vClosed = true
        vHolding = false
        cancelStopTask()
        restoreVolume()
        vBuf.setLength(0)
        js("window.__voiceError(${jsStr(msg)})")
    }

    private fun cancelStopTask() {
        vStopTask?.let { vUi.removeCallbacks(it) }
        vStopTask = null
    }

    private fun endVoice() {
        if (vClosed) return
        vHolding = false
        try { speech?.stopListening() } catch (e: Exception) {}
        /* 有的机型 stopListening 不回结果，1.6 秒没动静就拿已经攒下的文字收尾 */
        val t = Runnable { finishVoice("") }
        vStopTask = t
        vUi.postDelayed(t, 1600)
    }

    /** 授权了也可能被系统隐私开关拦住，两个都查一遍 */
    private fun micAllowed(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ops.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_RECORD_AUDIO,
                    android.os.Process.myUid(), packageName
                )
            else
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(
                    AppOpsManager.OPSTR_RECORD_AUDIO,
                    android.os.Process.myUid(), packageName
                )
            mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_FOREGROUND
        } catch (e: Exception) {
            true
        }
    }

    /** 刚授权完手还按在加号上，直接接着听，用户不用再长按一次 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2003) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                /* 刚授权，接着把相机拉起来，用户不用再点一次 */
                try { startActivityForResult(cameraIntent(), 1001) } catch (e: Exception) {
                    cameraFile = null; fileCallback?.onReceiveValue(arrayOf()); fileCallback = null
                }
            } else {
                cameraFile = null
                fileCallback?.onReceiveValue(arrayOf())
                fileCallback = null
                js("window.__pickFail&&window.__pickFail()")
            }
            return
        }
        if (requestCode == REQ_SMS) {
            val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            js("window.__smsPerm&&window.__smsPerm(" + (if (ok) 1 else 0) + ")")
            return
        }
        if (requestCode == REQ_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                /* 旧实例可能还带着「没权限」的坏状态，重建一个再听，别让用户再长按一次 */
                resetSpeech()
                vUi.postDelayed({ beginVoice() }, 450)
            } else {
                js("window.__voiceError('没有麦克风权限，说话听不到')")
            }
        }
    }

    companion object {
        private const val REQ_MIC = 9071
        private const val REQ_SMS = 9073
        private const val REQ_VOICE_SHEET = 9072
    }
}