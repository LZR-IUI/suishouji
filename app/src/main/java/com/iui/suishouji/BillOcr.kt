package com.iui.suishouji

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * 识别「账单 / 收支明细」截图，还原成一笔一笔的流水。
 * 全离线：ML Kit 中文识别 + 本地版式还原，图片不出手机。
 *
 * 版式规矩（微信零钱明细 / 支付宝余额变动明细 通用）：
 *   ① 先按卡片之间那条浅灰横向分隔线把整页切成一块块，一块＝一笔流水；
 *   ② 每块里左边的摘要、日期时间按文字正常识别；
 *   ③ 右侧金额的方向不看正负号，直接看颜色：
 *        暖色（微信的黄、支付宝的橙）＝收入；
 *        黑色加粗（深色像素）      ＝支出；
 *   ④ 余额列整列切掉，永远不当流水。
 */
object BillOcr {

    private data class Ln(val text: String, val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
        val h: Float get() = y1 - y0
        val cy: Float get() = (y0 + y1) / 2f
    }

    private val amtStrict = Regex("""^([+\-])?\s*[¥￥]?\s*(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?$""")
    /** 行尾金额：名称很长被 OCR 粘成一整块时，金额在块的末尾 */
    private val amtTail = Regex("""([+\-])?\s*(?:[¥￥]\s*)?(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?\s*(?:元)?\s*$""")
    private val timeAny = Regex("""(\d{1,2})[:：](\d{2})""")

    private val inWords = listOf("收款", "收入", "转入", "退款", "红包", "转账给你", "入账", "工资", "利息")
    private val outWords = listOf("支出", "付款", "消费", "转出", "还款", "缴费", "提现", "转账给")

    /** brand 是用户在页面上手选的来源（wechat / alipay），选了就以它为准，自动判断只做兜底 */
    fun recognize(ctx: Context, dataUrl: String, brand: String? = null, cb: (String) -> Unit) {
        val bmp = decode(dataUrl)
        if (bmp == null) {
            cb(errJson("图片读不出来，换一张试试"))
            return
        }
        val scaled = shrink(bmp)
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        recognizer.process(InputImage.fromBitmap(scaled, 0))
            .addOnSuccessListener { result ->
                val lines = ArrayList<Ln>()
                result.textBlocks.forEach { b ->
                    b.lines.forEach { ln ->
                        val box = ln.boundingBox ?: return@forEach
                        val t = ln.text.trim()
                        if (t.isNotEmpty()) {
                            lines.add(
                                Ln(t, box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())
                            )
                        }
                    }
                }
                val entries = buildEntries(lines, scaled)
                val o = JSONObject()
                o.put("ok", true)
                o.put("count", entries.length())
                o.put("entries", entries)
                o.put("lines", lines.size)
                o.put("chan", if (!brand.isNullOrEmpty()) brand else chanOf(lines))
                // 页面里出现过的余额数值，交给前端再兜一次
                val bals = JSONArray()
                val seen = HashSet<Double>()
                lines.forEach { l -> balanceVals(l.text).forEach { v -> if (seen.add(v)) bals.put(v) } }
                o.put("bals", bals)
                cb(o.toString())
            }
            .addOnFailureListener { e ->
                cb(errJson(e.message ?: "识别失败"))
            }
    }

    private fun errJson(msg: String): String = JSONObject().apply {
        put("ok", false)
        put("err", msg)
        put("count", 0)
        put("entries", JSONArray())
    }.toString()

    /** 从整页文字里判断这张截图是微信还是支付宝的明细 */
    private fun chanOf(lines: ArrayList<Ln>): String {
        val all = lines.joinToString(" ") { it.text }
        if (all.contains("零钱明细") || all.contains("零钱余额")) return "wechat"
        if (all.contains("微信")) return "wechat"
        if (all.contains("余额变动") || all.contains("收支明细")) return "alipay"
        if (all.contains("支付宝") || all.contains("余额宝") || all.contains("花呗")) return "alipay"
        return ""
    }

    private fun decode(dataUrl: String): Bitmap? {
        return try {
            val cut = dataUrl.indexOf(",")
            val b64 = if (dataUrl.startsWith("data:") && cut > 0) dataUrl.substring(cut + 1) else dataUrl
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            null
        }
    }

    private fun shrink(src: Bitmap): Bitmap {
        val maxSide = 2000f
        val w = src.width
        val h = src.height
        val m = maxOf(w, h)
        if (m <= maxSide) return src
        val k = maxSide / m
        return Bitmap.createScaledBitmap(src, (w * k).toInt(), (h * k).toInt(), true)
    }

    private fun dateStr(y: Int, m: Int, d: Int) = "%04d-%02d-%02d".format(y, m, d)

    /* ---------------- 一、按横线切块 ---------------- */

    /** 一行是不是「夹在两片白底中间的浅灰细线」——卡片之间的那条分隔线 */
    private fun isDividerRow(bmp: Bitmap, y: Int, w: Int): Boolean {
        var gray = 0
        var other = 0
        var n = 0
        var x = 0
        while (x < w) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val avg = (r + g + b) / 3
            val d = maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))
            when {
                avg in 205..247 && d <= 16 -> gray++
                avg >= 250 && d <= 10 -> { }
                else -> other++
            }
            n++
            x += 6
        }
        if (n == 0) return false
        return gray >= maxOf(8, (n * 0.36).toInt()) && other <= (n * 0.10).toInt()
    }

    /** 这一行是不是大片白（用来确认分隔线上下都是白底，避开顶部灰底导航条） */
    private fun isWhiteRow(bmp: Bitmap, y: Int, w: Int): Boolean {
        var white = 0
        var n = 0
        var x = 0
        while (x < w) {
            val c = bmp.getPixel(x, y)
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            if ((r + g + b) / 3 >= 248) white++
            n++
            x += 20
        }
        return n > 0 && white >= n * 0.8
    }

    /** 找出整页所有横向分隔线的 y（以缩放后的图为准，和 OCR 坐标同一套） */
    private fun findDividers(bmp: Bitmap): List<Float> {
        val w = bmp.width
        val h = bmp.height
        val res = ArrayList<Float>()
        var y = 2
        while (y < h - 2) {
            if (isDividerRow(bmp, y, w) &&
                isWhiteRow(bmp, maxOf(0, y - 3), w) &&
                isWhiteRow(bmp, minOf(h - 1, y + 3), w)
            ) {
                res.add(y.toFloat())
                y += 5
            } else {
                y += 1
            }
        }
        return res
    }

    /** 整页出现最多的那个亮度——就是页面/卡片的底色（浅色模式接近 255，深色模式很暗） */
    private fun pageBg(bmp: Bitmap): Int {
        val hist = IntArray(256)
        var y = 0
        var x = 0
        while (y < bmp.height) {
            x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                hist[(r + g + b) / 3]++
                x += 24
            }
            y += 12
        }
        var best = 0
        for (i in 1..255) if (hist[i] > hist[best]) best = i
        return best
    }

    /** 兜底：分隔线在深色主题下不再是「灰线夹白底」，改成「整行颜色均匀、又和底色明显不同」 */
    private fun findDividersGeneric(bmp: Bitmap): List<Float> {
        val w = bmp.width
        val h = bmp.height
        val bg = pageBg(bmp)
        val res = ArrayList<Float>()
        var y = 2
        while (y < h - 2) {
            var minL = 255
            var maxL = 0
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val l = (r + g + b) / 3
                if (l < minL) minL = l
                if (l > maxL) maxL = l
                x += 8
            }
            val mid = (minL + maxL) / 2
            if (maxL - minL <= 8 && kotlin.math.abs(mid - bg) >= 6) {
                res.add(y.toFloat())
                y += 4
            } else {
                y += 1
            }
        }
        return res
    }

    /* ---------------- 二、颜色判方向 ---------------- */
    /**
     * 一小块文字里暖色像素多还是黑色像素多。
     * 只看右侧（x > 55% 宽），避免把左边黑色摘要算进来。
     * 返回 "in"（暖色＝收入）/ "out"（黑色加粗＝支出）/ null（认不出，交给符号）
     */
        private fun colorKind(bmp: Bitmap, box: Ln, darkPage: Boolean): String? {
        val w = bmp.width
        val h = bmp.height
        // 只取「最右边那截」（金额宽约 4~5 倍行高）：摘要和金额被 OCR 粘成一块时，
        // 采到的也只有数字本身，不会被左边一大片黑字带偏。
        val right = maxOf(w * 0.55f, box.x1 - box.h * 5.5f)
        val x0 = maxOf(box.x0, right).toInt().coerceIn(0, w - 1)
        val x1 = box.x1.toInt().coerceIn(0, w - 1)
        val y0 = box.y0.toInt().coerceIn(0, h - 1)
        val y1 = box.y1.toInt().coerceIn(0, h - 1)
        if (x1 <= x0 || y1 <= y0) return null
        var warm = 0
        var ink = 0
        var light = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r >= 150 && r - b >= 70 && g in 70..215) warm++
                else if (r <= 120 && g <= 120 && b <= 120) ink++
                else if (r >= 200 && g >= 200 && b >= 200) light++
                x += 2
            }
            y += 2
        }
        // 暖色（微信黄 / 支付宝橙）＝收入
        if (warm >= 6 && warm * 2 >= ink) return "in"
        if (darkPage) {
            // 深色主题：余额与时间是灰的，只有近白的数字算数
            if (light >= 8 && light * 2 >= warm) return "dark"
        } else {
            // 浅色主题：余额与时间是灰的（140 上下），只有加粗的近黑数字算支出
            if (ink >= 8 && warm <= 2) return "out"
        }
        return null
    }

/* ---------------- 三、文字清洗 ---------------- */

    /** 减号经常被 OCR 成各种符号，先统一 */
    private fun norm(s: String): String {
        var t = s.replace('\u00A0', ' ').replace('\u3000', ' ')
        listOf('\u2212', '\u2013', '\u2014', '\uFF0D', '\uFE63', '\u2015').forEach { t = t.replace(it, '-') }
        t = t.replace('\uFF0B', '+').replace('\uFF0E', '.').trim()
        // 全角数字转半角；OCR 也常把小点认成间隔号／项目符号，统一成小数点
        val sb = StringBuilder(t.length)
        for (c in t) {
            sb.append(
                when {
                    c in '\uFF10'..'\uFF19' -> '0' + (c - '\uFF10')
                    c == '\u00B7' || c == '\u2022' || c == '\u30FB' -> '.'
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    /** 「128,50」这种把小数点认成逗号的，按「逗号 + 1~2 位且后面不是数字」改成小数点 */
    private val commaDot = Regex("""(\d),(\d{1,2})(?![\d])""")
    private fun fixDot(s: String): String = commaDot.replace(s, "$1.$2")

    /** 余额 / 可用额度 那一列，连同标签和数字一起切掉 */
    private val balRe = Regex("""(?:零\s*钱\s*余\s*额|账\s*户\s*余\s*额|帐\s*户\s*余\s*额|可\s*用\s*余\s*额|当\s*前\s*余\s*额|历\s*史\s*余\s*额|结\s*余|余\s*款|[余佘]\s*额|可\s*用\s*额\s*度|总\s*额\s*度|额\s*度)\s*[:：]?\s*[¥￥]?\s*[\d]""")

    private val balNum = Regex("""(?:零钱余额|账户余额|帐户余额|可用余额|当前余额|历史余额|结余|余款|余\s*额)\s*[:：]?\s*[¥￥]?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")

    private fun balanceVals(s: String): List<Double> =
        balNum.findAll(s).mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }.toList()

    private fun cutBalance(s: String): String {
        val m = balRe.find(s) ?: return s.trim()
        return s.substring(0, m.range.first).trim()
    }

    private val dtFull = Regex("""\d{4}\s*[-/\.]\s*\d{1,2}\s*[-/\.]\s*\d{1,2}""")
    private val dtCn = Regex("""\d{1,2}\s*月\s*\d{1,2}\s*日""")
    private val dtTime = Regex("""\d{1,2}\s*[:：]\s*\d{2}(?:\s*[:：]\s*\d{2})?""")

    /** 抠掉日期与时间，只留摘要和金额 */
    private fun stripWhen(s: String): String = s
        .replace(dtFull, " ")
        .replace(dtCn, " ")
        .replace(dtTime, " ")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    /** 摘要行：切掉余额、去掉日期时间后的干净文本 */
    private fun coreText(s: String): String = stripWhen(cutBalance(fixDot(norm(s))))

    private data class DHit(val y: Int, val m: Int, val d: Int) // d==0 表示只有年月，没有日

    /** 从一行里认出日期：完整日期 / 年月头 / 只带"日"的 */
    private fun dateHit(s: String, fallbackYear: Int): DHit? {
        if (s.contains("今天")) {
            val c = Calendar.getInstance()
            return DHit(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        }
        if (s.contains("昨天")) {
            val c = Calendar.getInstance()
            c.add(Calendar.DAY_OF_YEAR, -1)
            return DHit(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        }
        Regex("""(\d{4})[年\-/\.](\d{1,2})[月\-/\.](\d{1,2})""").find(s)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) return DHit(y, mo, d)
        }
        Regex("""(\d{1,2})月(\d{1,2})日""").find(s)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            val d = m.groupValues[2].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) {
                var y = fallbackYear
                if (mo > Calendar.getInstance().get(Calendar.MONTH) + 3) y -= 1
                return DHit(y, mo, d)
            }
        }
        Regex("""(\d{4})\s*[年\-/]\s*(\d{1,2})\s*月?""").find(s)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            if (mo in 1..12) return DHit(y, mo, 0)
        }
        Regex("""(?<![\d:])(\d{1,2})\s*月(?!\s*\d{1,2}\s*日)""").find(s)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            if (mo in 1..12) return DHit(fallbackYear, mo, 0)
        }
        Regex("""^(\d{1,2})\s*日$""").find(s.trim())?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return@let
            if (d in 1..31) return DHit(fallbackYear, 0, d)
        }
        return null
    }

    /* ---------------- 四、块内取金额 ---------------- */

    private data class Amt(val v: Double, val sign: String, val idx: Int, val prefix: String)

    /** 从一块文字里取行尾金额；不是金额则返回 null */
    private fun tailAmount(t: String): Amt? {
        val m = amtTail.find(t) ?: return null
        val g = m.groups
        val sign = g[1]?.value ?: ""
        val intPart = g[2]?.value?.replace(",", "") ?: return null
        val dec = g[3]?.value ?: ""
        val qualified = dec.isNotBlank() || t.contains("¥") || t.contains("￥") ||
            t.contains("元") || sign.isNotBlank()
        if (!qualified) return null
        val v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: return null
        if (v <= 0.0 || v > 10_000_000.0) return null
        val prefix = t.substring(0, m.range.first).trim()
        if (prefix.isBlank() && sign.isBlank() && dec.isBlank()) return null
        // 块尾跟着的是"余额 / 可用额度"这种数字，不是这笔的钱
        val pf = prefix.replace(Regex("""\s+"""), "")
        if (pf.contains("余额") || pf.contains("额度") || pf.contains("积分") || pf.contains("结余")) return null
        if (balanceVals(t).any { kotlin.math.abs(it - v) < 0.005 }) return null
        return Amt(v, sign, -1, prefix)
    }

        private class Hit(val v: Double, val sign: String, val kind: String, val box: Ln?, val prefix: String)

    /**
     * 在这一块里找金额。规矩按你说的来：
     *   ① 只有「暖色（收入）」或「近黑/近白（支出）」的数字才算数，灰色数字（时间、余额）整块跳过；
     *   ② 块里带「余额 / 额度 / 结余」字样的一律不看；
     *   ③ 数值和本块里的余额一样，也不算流水。
     */
    private fun cellAmount(bmp: Bitmap, cellLines: List<Ln>, darkPage: Boolean): Hit? {
        var best: Hit? = null
        val bals = ArrayList<Double>()
        cellLines.forEach { l -> bals.addAll(balanceVals(l.text)) }
        cellLines.forEach { l ->
            val raw = fixDot(norm(l.text))
            if (raw.contains("余额") || raw.contains("额度") || raw.contains("结余") || raw.contains("佘额")) return@forEach
            val core = coreText(l.text)
            if (core.isEmpty()) return@forEach
            val kind = colorKind(bmp, l, darkPage) ?: return@forEach
            var v = 0.0
            var sign = ""
            var prefix = ""
            val st = amtStrict.find(core)
            if (st != null && st.range.first == 0 && st.range.last == core.length - 1) {
                sign = st.groupValues[1]
                val dec = st.groupValues[3]
                val qualified = dec.isNotBlank() || sign.isNotBlank() ||
                    core.contains("¥") || core.contains("￥") || core.contains("元")
                if (!qualified) return@forEach
                val intPart = st.groupValues[2].replace(",", "")
                v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: return@forEach
            } else {
                val t = tailAmount(core) ?: return@forEach
                v = t.v
                sign = t.sign
                prefix = t.prefix
            }
            if (v <= 0.0 || v > 10_000_000.0) return@forEach
            if (bals.any { kotlin.math.abs(it - v) < 0.005 }) return@forEach
            val prev = best
            if (prev == null || l.x1 > (prev.box?.x1 ?: -1f)) best = Hit(v, sign, kind, l, prefix)
        }
        return best
    }

/* ---------------- 五、组装 ---------------- */

    private class Card(val date: String, val time: String, val note: String, val type: String, val amount: Double)

    private fun round2(v: Double): Double = Math.round(v * 100) / 100.0

    /** 摘要：把金额那一块剔掉；带「余额 / 额度」字样的行整行不要（灰色余额不进备注） */
    private fun noteOf(hit: Hit, ownLines: List<Ln>): String {
        val parts = ArrayList<String>()
        if (hit.prefix.isNotBlank()) parts.add(hit.prefix)
        ownLines.forEach { l ->
            if (l !== hit.box) {
                val raw = fixDot(norm(l.text))
                val isBal = raw.contains("余额") || raw.contains("额度") ||
                    raw.contains("结余") || raw.contains("佘额")
                if (!isBal) parts.add(l.text)
            }
        }
        var s = coreText(parts.joinToString(" "))
        s = s.replace(amtTail, " ")
        s = s.replace(Regex("""(已全额退款|全额退款|退款成功|已退款|交易关闭|已收款|待收款|对方已收款|过期已退还)"""), " ")
        s = s.replace(Regex("""(零钱余额|账户余额|帐户余额|可用余额|当前余额|历史余额|结余|余款|余额|额度|佘额)\s*[:：]?"""), " ")
        s = s.replace(Regex("""\s{2,}"""), " ")
        return s.trim(' ', '-', '|', '，', ',', '+', '¥', '￥')
    }

    private fun buildEntries(lines: List<Ln>, bmp: Bitmap): JSONArray {
        // 浅色主题用「灰线夹白底」那套；深色主题线条颜色变了，改用「整行均匀且和底色不同」兜底
        var cuts = findDividers(bmp)
        if (cuts.size < 2) cuts = findDividersGeneric(bmp)
        val h = bmp.height.toFloat()
        val spans = ArrayList<FloatArray>()
        var top = 0f
        cuts.forEach { c ->
            if (c > top) spans.add(floatArrayOf(top, c))
            top = c
        }
        if (h > top) spans.add(floatArrayOf(top, h))

        // 深色主题下「深色像素」是背景，只有近白数字才算数
        val darkPage = pageBg(bmp) < 128

        val cal = Calendar.getInstance()
        var cy = cal.get(Calendar.YEAR)
        var cm = cal.get(Calendar.MONTH) + 1
        var curDate = dateStr(cy, cm, cal.get(Calendar.DAY_OF_MONTH))

        val cards = ArrayList<Card>()
        spans.forEach { sp ->
            val cellLines = lines.filter { l -> l.cy > sp[0] + 1f && l.cy < sp[1] - 1f }
            if (cellLines.isEmpty()) return@forEach
            val joined = cellLines.sortedBy { it.cy }.joinToString(" ") { it.text }

            // 月份头（2026年12月）只更新年月，不出流水
            Regex("""(\d{4})\s*年\s*(\d{1,2})\s*月""").find(joined)?.let { m ->
                val yy = m.groupValues[1].toIntOrNull()
                val mm = m.groupValues[2].toIntOrNull()
                if (yy != null && mm != null && mm in 1..12) { cy = yy; cm = mm }
            }

            val hit = cellAmount(bmp, cellLines, darkPage) ?: return@forEach

            // 这一笔自己的那几行：以金额所在行为中心，上下各 2.6 个行高。
            // 万一分隔线没切准（顶栏和第一笔粘成一块），也不会把页面标题算进摘要。
            val box = hit.box
            val ownLines = if (box != null) {
                val hh = maxOf(box.h, 12f)
                cellLines.filter { it.cy >= box.y0 - hh * 2.6f && it.cy <= box.y1 + hh * 2.6f }
            } else cellLines
            val own = ownLines.sortedBy { it.cy }.joinToString(" ") { it.text }

            // 日期：块里写全了就按块里的，否则沿用上一块的（分组头给的月份）
            val dh = dateHit(own, cy)
            var d = curDate
            if (dh != null) {
                if (dh.m > 0) { cy = dh.y; cm = dh.m }
                if (dh.d > 0) {
                    d = dateStr(if (dh.m > 0) dh.y else cy, if (dh.m > 0) dh.m else cm, dh.d)
                    curDate = d
                }
            }
            var time = ""
            timeAny.find(own)?.let { m ->
                time = "%02d:%02d".format(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
            }

            // 方向：颜色说了算（深色主题里「近白数字」再由正负号定方向）
            val type = when {
                hit.kind == "in" -> "in"
                hit.kind == "out" -> "out"
                hit.kind == "dark" -> if (hit.sign == "+") "in" else "out"
                hit.sign == "+" -> "in"
                hit.sign == "-" -> "out"
                inWords.any { own.contains(it) } && !outWords.any { own.contains(it) } -> "in"
                outWords.any { own.contains(it) } && !inWords.any { own.contains(it) } -> "out"
                else -> "out"
            }

            val note = noteOf(hit, ownLines)
            cards.add(
                Card(
                    d, time,
                    note.ifBlank { if (type == "in") "转入" else "支出" },
                    type, round2(hit.v)
                )
            )
        }

        val out = JSONArray()
        cards.forEach { c ->
            out.put(
                JSONObject().apply {
                    put("date", c.date)
                    put("time", c.time)
                    put("note", c.note)
                    put("amount", c.amount)
                    put("type", c.type)
                }
            )
        }
        return sortEntries(out)
    }

    /** 按日期+时间排一下，页面上按日期分组才好对齐 */
    private fun sortEntries(arr: JSONArray): JSONArray {
        val list = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        list.sortWith(compareBy({ it.optString("date") }, { it.optString("time") }))
        return JSONArray().also { a -> list.forEach { a.put(it) } }
    }
}
