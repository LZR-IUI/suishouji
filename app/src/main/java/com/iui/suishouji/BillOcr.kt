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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 识别「账单 / 收支明细」截图，还原成一笔一笔的流水。
 * 全离线：ML Kit 中文识别 + 本地版式还原，图片不出手机。
 */
object BillOcr {

    private data class Ln(val text: String, val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
        val h: Float get() = y1 - y0
    }

    private val amtStrict = Regex("""^([+\-])?\s*[¥￥]?\s*(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?$""")
    /** 行尾金额：名称很长被 OCR 粘成一整块时，金额在块的末尾 */
    private val amtTail = Regex("""([+\-])?\s*(?:[¥￥]\s*)?(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?\s*(?:元)?\s*$""")
    private val amtLoose = Regex("""([+\-])\s*[¥￥]\s*(\d[\d,]*(?:\.\d{1,2})?)""")
    private val timeRe = Regex("""^(\d{1,2})[:：](\d{2})$""")

    /** 汇总行开头词。"余额"不能放这儿：余额宝收益是正常流水，余额列由 cutBalance 单独切掉 */
    private val skipWords = listOf(
        "合计", "总计", "小计", "本月", "上月", "筛选", "更多", "加载",
        "没有更多", "查看全部", "收支分析", "统计", "全部账单", "查看账单"
    )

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
                val entries = buildEntries(lines)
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

    /** 把散字按纵坐标聚成行 */
    private fun toRows(lines: List<Ln>): List<List<Ln>> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedBy { it.y0 }
        val avgH = sorted.map { it.h }.filter { it > 0 }.let { if (it.isEmpty()) 24f else it.average().toFloat() }
        val gap = maxOf(10f, avgH * 0.62f)

        val rows = ArrayList<MutableList<Ln>>()
        var curY = -1f
        var cur: MutableList<Ln>? = null
        sorted.forEach { l ->
            if (cur == null || abs(l.y0 - curY) > gap) {
                cur = ArrayList()
                rows.add(cur!!)
                curY = l.y0
            }
            cur!!.add(l)
        }
        return rows.map { it.sortedBy { l -> l.x0 } }
    }

    private data class DHit(val y: Int, val m: Int, val d: Int) // d==0 表示只有年月，没有日

    private data class Amt(val v: Double, val sign: String, val idx: Int, val prefix: String)

    private fun pad2(v: Int) = if (v < 10) "0$v" else "$v"

    private fun dateStr(y: Int, m: Int, d: Int) = "%04d-%02d-%02d".format(y, m, d)

    /* ---------- 版式模板 ----------
     * 微信「零钱明细」：
     *   分组头 2026年12月
     *   卡片第一行：图标 + 摘要（微信红包-发给A-EREMA） + 金额（右，-0.01 / +0.10）
     *   卡片第二行：12月6日 22:55 + 零钱余额 1.08
     * 支付宝「余额变动明细」：
     *   分组头 12月
     *   卡片第一行：图标 + 摘要（美团-美团订单-…） + 金额（右，+0.01 / -0.99）
     *   卡片第二行：2026-12-06 22:41:56 + 余额 97.09元
     * 两家都是"摘要行带金额、下一行带余额"，所以规矩只有两条：
     *   ① 余额/额度这一列整段切掉，永远不当流水；
     *   ② 先把日期时间抠掉，再在剩下的文字里找带 + / - 或 ¥ 的金额。
     */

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

    /** 「128,50」这种把小数点认成逗号的，按「逗号 + 1~2 位且后面不是数字」改成小数点；千分位不受影响 */
    private val commaDot = Regex("""(\d),(\d{1,2})(?![\d])""")
    private fun fixDot(s: String): String = commaDot.replace(s, "$1.$2")

    /** 余额 / 可用额度 那一列，连同标签和数字一起切掉。
        OCR 常把「余 额」拆开、或把「余」认成「佘」，所以允许字间空格并兼容常见误识。 */
    private val balRe = Regex("""(?:零\s*钱\s*余\s*额|账\s*户\s*余\s*额|帐\s*户\s*余\s*额|可\s*用\s*余\s*额|当\s*前\s*余\s*额|历\s*史\s*余\s*额|结\s*余|余\s*款|[余佘]\s*额|可\s*用\s*额\s*度|总\s*额\s*度|额\s*度)\s*[:：]?\s*[¥￥]?\s*[\d]""")

    /** 行里出现的余额数值：用来把「余额数字」从候选金额里剔掉 */
    private val balNum = Regex("""(?:零钱余额|账户余额|帐户余额|可用余额|当前余额|历史余额|结余|余款|余\s*额)\s*[:：]?\s*[¥￥]?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")

    private fun balanceVals(s: String): List<Double> =
        balNum.findAll(s).mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }.toList()

    /** 「零钱余额 / 余额 / 可用额度」这类列头或列值标签（不含余额宝，那是正常流水） */
    private val balWords = listOf(
        "零钱余额", "账户余额", "帐户余额", "可用余额", "当前余额", "历史余额",
        "结余", "余款", "余额", "佘额", "可用额度", "总额度", "额度"
    )
    private fun isBalLabel(t: String): Boolean {
        val s = norm(t).replace(Regex("""\s+"""), "")
        if (s.isEmpty() || s.contains("余额宝")) return false
        if (!balWords.any { s.contains(it) }) return false
        return !s.contains("+") && !s.contains("¥") && !s.contains("￥")
    }

    private val pureAmt = Regex("""^[+\-]?\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?$""")

    /** 整块就是一个光秃秃的数字（余额列、金额列都可能长这样） */
    private fun amountValue(t: String): Double? {
        val s = fixDot(norm(t)).replace(Regex("""[\s¥￥元]"""), "")
        if (!pureAmt.matches(s)) return null
        return s.replace(",", "").removePrefix("+").toDoubleOrNull()
    }

    /** 两块文字在同一条水平线上 */
    private fun vNear(a: Ln, b: Ln): Boolean {
        if (a.h <= 0f || b.h <= 0f) return false
        val ov = minOf(a.y1, b.y1) - maxOf(a.y0, b.y0)
        return ov > minOf(a.h, b.h) * 0.35f
    }

    /** 这一块是余额列的数字：同一条水平线上标着「余额 / 额度」 */
    private fun isBalValueBlock(l: Ln, labels: List<Ln>): Boolean {
        if (amountValue(l.text) == null) return false
        return labels.any { vNear(l, it) }
    }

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

    /** 从一行里认出日期：完整日期 / 年月头 / 只带"日"的 */
    private fun dateHit(s: String, fallbackYear: Int): DHit? {
        if (s.contains("今天")) {
            val c = java.util.Calendar.getInstance()
            return DHit(c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
        }
        if (s.contains("昨天")) {
            val c = java.util.Calendar.getInstance()
            c.add(java.util.Calendar.DAY_OF_YEAR, -1)
            return DHit(c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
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
                if (mo > java.util.Calendar.getInstance().get(java.util.Calendar.MONTH) + 3) y -= 1
                return DHit(y, mo, d)
            }
        }
        // 微信/支付宝的月份分组头：2026年12月 或 单写 12月
        Regex("""(\d{4})\s*[年\-/]\s*(\d{1,2})\s*月?""").find(s)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            if (mo in 1..12) return DHit(y, mo, 0)
        }
        Regex("""(?<![\d:])(\d{1,2})\s*月(?!\s*\d{1,2}\s*日)""").find(s)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            if (mo in 1..12) return DHit(fallbackYear, mo, 0)
        }
        // 行里只写了"5日"（前面的月份在分组头里）
        Regex("""^(\d{1,2})\s*日$""").find(s.trim())?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return@let
            if (d in 1..31) return DHit(fallbackYear, 0, d)
        }
        return null
    }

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
        // 块尾跟着的是"余额 / 可用额度"这种数字，不是这笔的钱（OCR 可能在字间多插空格）
        val pf = prefix.replace(Regex("""\s+"""), "")
        if (pf.contains("余额") || pf.contains("额度") || pf.contains("积分") || pf.contains("结余")) return null
        // 这个数字和本行写明的余额一模一样，也是余额列
        if (balanceVals(t).any { kotlin.math.abs(it - v) < 0.005 }) return null
        return Amt(v, sign, -1, prefix)
    }

    /** 这一行里有没有真正的金额（余额行会被 cutBalance 切空，所以不会误判） */
    private fun rowHasMoney(t: String): Boolean {
        val c = coreText(t)
        if (c.isEmpty()) return false
        val st = amtStrict.find(c)
        if (st != null && st.range.first == 0 && st.range.last == c.length - 1) return true
        return tailAmount(c) != null
    }

    /* ---------- 版式：两行一组 ----------
     * 第一行（卡片头）：左边是类型/摘要，右边是金额  → 这笔流水
     * 第二行（卡片尾）：左边是日期时间，右边是余额   → 只取左边日期时间，右边整段丢掉
     * 所以金额只从第一行的右侧取，第二行右侧的余额永远不会被当成流水。
     */
    private class RowSplit(val left: List<Ln>, val right: List<Ln>, val all: List<Ln>)

    /** 一笔流水：两行一组里「头行 = 摘要 + 金额」「尾行 = 日期时间 + 余额」 */
    private class Card(
        val date: String, val time: String, val note: String,
        var type: String, var amount: Double, val bal: Double?
    )

    private val timeAny = Regex("""(\d{1,2})[:：](\d{2})""")

    private fun splitRow(row: List<Ln>): RowSplit {
        if (row.isEmpty()) return RowSplit(emptyList(), emptyList(), emptyList())
        val x0 = row.minOf { it.x0 }
        val x1 = row.maxOf { it.x1 }
        val cut = x0 + (x1 - x0) * 0.60f
        var right = row.filter { (it.x0 + it.x1) / 2f > cut }
        var left = row.filter { (it.x0 + it.x1) / 2f <= cut }
        // 金额列靠左、或者整行只有两块挤在左侧时 right 会是空的，把最右那块划进金额列
        if (right.isEmpty() && row.size > 1) {
            val mr = row.maxByOrNull { it.x1 }!!
            right = listOf(mr)
            left = row.filter { it !== mr }
        }
        return RowSplit(left, right, row)
    }

    /** 左边只剩日期/时间（「12月1日 12:16」「15:59」「2026-12-01」），说明这一行是卡片的第二行 */
    private val dateOnlyRes = listOf(
        Regex("""\d{4}[年\-/.]\d{1,2}[月\-/.]\d{1,2}日?"""),
        Regex("""\d{1,2}\s*月\s*\d{1,2}\s*日""" ),
        Regex("""\d{4}\s*年\s*\d{1,2}\s*月""" ),
        Regex("""\d{1,2}\s*月""" ),
        Regex("""(\d{1,2})[:：](\d{2})(?:[:：]\d{2})?"""),
        Regex("""(今天|昨天|前天)""" )
    )
    private fun isDateOnlyText(t: String): Boolean {
        var s = norm(t).replace(Regex("""\s+"""), "")
        if (s.isEmpty()) return false
        var hit = false
        dateOnlyRes.forEach { r ->
            if (r.containsMatchIn(s)) { hit = true; s = r.replace(s, "") }
        }
        if (!hit) return false
        s = s.replace(Regex("""(星期|周)[一二三四五六日天]?"""), "").replace(Regex("""[|·:]"""), "")
        return s.isEmpty()
    }

    /** 只从这一行的金额列取钱：余额标签右边的数字一律不看 */
    private fun rowAmount(s: RowSplit): Amt? {
        val balLabel = s.right.filter { isBalLabel(it.text) }.minByOrNull { it.x0 }
        val limit = if (balLabel != null) balLabel.x0 + 3f else Float.MAX_VALUE
        val balLabels = s.all.filter { isBalLabel(it.text) }
        for (i in s.right.indices.reversed()) {
            val l = s.right[i]
            if (l.x1 > limit) continue
            if (isBalLabel(l.text)) continue
            // 和「余额 / 额度」标签同一水平线的数字块，是余额不是流水
            if (isBalValueBlock(l, balLabels)) continue
            val core = coreText(l.text)
            if (core.isEmpty()) continue
            val st = amtStrict.find(core)
            if (st != null && st.range.first == 0 && st.range.last == core.length - 1) {
                val sign = st.groupValues[1]
                val dec = st.groupValues[3]
                // 支付宝/微信的金额一定带两位小数或货币符号；光秃秃的整数多半是尾号、订单号
                val qualified = dec.isNotBlank() || sign.isNotBlank() ||
                    core.contains("¥") || core.contains("￥") || core.contains("元")
                if (!qualified) continue
                val intPart = st.groupValues[2].replace(",", "")
                val v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: continue
                if (v <= 0.0 || v > 10_000_000.0) continue
                return Amt(v, sign, s.all.indexOfFirst { it === l }, "")
            }
            val tail = tailAmount(core)
            if (tail != null) return tail.copy(idx = s.all.indexOfFirst { it === l })
        }
        // 整行被 OCR 粘成一块时：先切余额、再抠日期时间，尾部再找一次
        val core = coreText(s.all.joinToString(" ") { it.text })
        return tailAmount(core)
    }

    /** 卡片尾行右侧的「零钱余额 / 账户余额 / 可用额度」数值；取不到返回 null */
    private fun rowBalance(s: RowSplit): Double? {
        val labels = s.all.filter { isBalLabel(it.text) }
        // ① 标签和数字粘在同一块：「零钱余额 1.08」
        labels.forEach { l -> balanceVals(l.text).lastOrNull()?.let { return it } }
        // ② 标签、数字分成两块：取和标签同一水平线、最靠右的那个纯数字
        val cand = s.all.filter { x ->
            !isBalLabel(x.text) && amountValue(x.text) != null && isBalValueBlock(x, labels)
        }
        return cand.maxByOrNull { it.x1 }?.let { amountValue(it.text) }
    }

    private fun buildEntries(lines: List<Ln>): JSONArray {
        val rows = toRows(lines)
        val cal = Calendar.getInstance()
        var cy = cal.get(Calendar.YEAR)
        var cm = cal.get(Calendar.MONTH) + 1
        var curD = cal.get(Calendar.DAY_OF_MONTH)
        var curDate = dateStr(cy, cm, curD)

        val splits = rows.map { splitRow(it) }
        val leftText = splits.map { s -> norm(s.left.joinToString(" ") { it.text }) }
        // 判断每一行是不是「卡片第二行」（日期行）
        val isDateRow = splits.mapIndexed { i, s ->
            if (isDateOnlyText(cutBalance(leftText[i]))) true
            else s.left.isEmpty() && isDateOnlyText(cutBalance(norm(s.all.joinToString(" ") { it.text })))
        }

        val cards = ArrayList<Card>()
        var i = 0
        while (i < rows.size) {
            val lt = cutBalance(leftText[i]).trim()
            // 日期行：只吃左边的日期，右侧余额整段不看，也不出流水
            if (isDateRow[i]) {
                val hit = dateHit(lt, cy)
                if (hit != null) {
                    if (hit.m > 0) { cy = hit.y; cm = hit.m }
                    curD = if (hit.d > 0) hit.d else 1
                    curDate = dateStr(cy, cm, curD)
                }
                i++
                continue
            }
            // 汇总行、月份统计行跳过
            if (skipWords.any { lt.startsWith(it) }) { i++; continue }
            if (lt.contains("支出") && lt.contains("收入")) { i++; continue }

            val amt = rowAmount(splits[i])
            if (amt == null) { i++; continue }

            var useDate = curDate
            var time = ""
            var usedNext = false

            // ① 本行自带日期时间（支付宝单行版式）
            val inline = dateHit(lt, cy)
            if (inline != null && inline.d > 0) {
                useDate = dateStr(if (inline.m > 0) inline.y else cy, if (inline.m > 0) inline.m else cm, inline.d)
            }
            timeAny.find(lt)?.let { m ->
                time = "%02d:%02d".format(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
            }

            // ② 下一行是卡片第二行：左边日期时间补上，右边余额丢掉
            if (i + 1 < rows.size && isDateRow[i + 1]) {
                val nt = cutBalance(leftText[i + 1]).trim()
                val h2 = dateHit(nt, cy)
                if (h2 != null) {
                    val yy = if (h2.m > 0) h2.y else cy
                    val mm = if (h2.m > 0) h2.m else cm
                    val dd = if (h2.d > 0) h2.d else 1
                    if (h2.m > 0) { cy = yy; cm = mm }
                    curD = dd
                    curDate = dateStr(yy, mm, dd)
                    if (h2.d > 0) useDate = curDate
                }
                if (time.isEmpty()) {
                    timeAny.find(nt)?.let { m ->
                        time = "%02d:%02d".format(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
                    }
                }
                usedNext = true
            }

            // 摘要：只用本行，金额那块剔掉，日期时间与余额字样一起清掉
            val rawRow = if (amt.idx >= 0) {
                splits[i].all.filterIndexed { k, _ -> k != amt.idx }.joinToString(" ") { it.text }
            } else {
                amt.prefix.ifBlank { splits[i].all.joinToString(" ") { it.text } }
            }
            var note = coreText(rawRow)
            note = note.replace(amtTail, " ")
            note = note.replace(Regex("""(零钱余额|账户余额|帐户余额|可用余额|当前余额|历史余额|结余|余款|余额|额度|佘额)\s*[:：]?"""), " ")
            note = note.replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '|', '，', ',', '+', '¥', '￥')
            // 整行只有一个光秃秃的数字、又没有文字 → 不是流水
            if (note.isEmpty() && splits[i].all.size <= 1) { i++; continue }

            val rt = norm(splits[i].all.joinToString(" ") { it.text })
            val type = when {
                amt.sign == "-" -> "out"
                amt.sign == "+" -> "in"
                inWords.any { rt.contains(it) } && !outWords.any { rt.contains(it) } -> "in"
                outWords.any { rt.contains(it) } && !inWords.any { rt.contains(it) } -> "out"
                else -> "out"
            }

            val bal = if (usedNext) rowBalance(splits[i + 1]) else null
            cards.add(
                Card(
                    useDate, time,
                    note.ifBlank { if (type == "in") "转入" else "支出" },
                    type, Math.round(amt.v * 100) / 100.0, bal
                )
            )
            i += if (usedNext) 2 else 1
        }
        // 用「余额」对账：明细是从新到旧排的，第 i 笔之后的余额 - 下一笔之后的余额 = 这一笔的变动额。
        // OCR 偶尔会把右侧余额数字当成本笔金额（金额就错成 1.08 这种），对不上就以余额差为准。
        for (k in 0 until cards.size - 1) {
            val b1 = cards[k].bal ?: continue
            val b2 = cards[k + 1].bal ?: continue
            val d = Math.round((b1 - b2) * 100) / 100.0
            if (d == 0.0) continue
            val got = cards[k].amount
            if (abs(abs(d) - got) < 0.005) {
                if (d > 0 && cards[k].type == "out") cards[k].type = "in"
                if (d < 0 && cards[k].type == "in") cards[k].type = "out"
            } else {
                // ① 读到的数比余额差大：多半把右侧余额（1.08 / 3600.99）当成了这笔金额
                // ② 读到的数是余额差的 10 的整数倍（0.99 被认成 99，小数点丢了）
                val ratio = if (abs(d) > 0.0) got / abs(d) else 0.0
                val lg = if (ratio > 0.0) Math.log10(ratio) else -1.0
                val round10 = Math.round(lg)
                val powMiss = lg > 0.6 && abs(lg - round10) < 0.06 && round10 in 1L..4L
                if (powMiss || (abs(d) < got && abs(d) <= 1_000_000.0)) {
                    cards[k].amount = abs(d)
                    cards[k].type = if (d > 0) "in" else "out"
                }
            }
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

    private fun fmt(d: Date): String = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(d)
}


