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

    fun recognize(ctx: Context, dataUrl: String, cb: (String) -> Unit) {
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
                o.put("chan", chanOf(lines))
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
        return t.replace('\uFF0B', '+').replace('\uFF0E', '.').trim()
    }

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
        val s = norm(t).replace(Regex("""[\s¥￥元]"""), "")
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
    private fun coreText(s: String): String = stripWhen(cutBalance(norm(s)))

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

    private fun buildEntries(lines: List<Ln>): JSONArray {
        val out = JSONArray()
        val rows = toRows(lines)
        val cal = Calendar.getInstance()
        var cy = cal.get(Calendar.YEAR)
        var cm = cal.get(Calendar.MONTH) + 1
        var curD = cal.get(Calendar.DAY_OF_MONTH)
        var curDate = dateStr(cy, cm, curD)

        // 余额列的锚点：凡是写着「余额 / 零钱余额 / 额度」的那几行
        val labels = lines.filter { isBalLabel(it.text) }
        val labRowIdx = HashSet<Int>()
        rows.forEachIndexed { i, row -> if (row.any { isBalLabel(it.text) }) labRowIdx.add(i) }

        // 余额列上的数字，收进一个集合，最后统一兜底
        val balNums = HashSet<Double>()
        rows.forEachIndexed { i, row ->
            if (i !in labRowIdx) return@forEachIndexed
            row.forEach { l -> amountValue(l.text)?.let { balNums.add(it) } }
            // 标签单独一行、数字被 OCR 挤到相邻行的情况
            for (j in intArrayOf(i - 1, i + 1)) {
                if (j < 0 || j >= rows.size || rows[j].size != 1) continue
                val l = rows[j][0]
                val v = amountValue(l.text) ?: continue
                if (row.any { vNear(l, it) }) balNums.add(v)
            }
        }

        // 预扫描：每行的日期 & 这一行是不是"纯日期行（不带金额）"
        val texts = rows.map { cutBalance(it.joinToString(" ") { l -> norm(l.text) }) }
        val hits = texts.map { dateHit(it, cy) }
        val moneyRow = texts.map { rowHasMoney(it) }

        rows.forEachIndexed { idx, row ->
            val rowText = texts[idx]
            if (rowText.isEmpty()) return@forEachIndexed

            // ① 先看是不是日期分组头
            val hit = hits[idx]
            if (hit != null) {
                if (hit.m > 0) { cy = hit.y; cm = hit.m }
                if (hit.d > 0) curD = hit.d else if (hit.m > 0) curD = 1
                curDate = dateStr(cy, cm, curD)
            }
            // 摘要在上、日期在下：这行自己没有日期时，往后看一行（只认"不带金额"的日期行）
            var useDate = curDate
            if ((hit == null || hit.d == 0)) {
                val until = minOf(idx + 2, rows.size - 1)
                for (j in (idx + 1)..until) {
                    val hj = hits[j] ?: continue
                    if (hj.d > 0 && !moneyRow[j]) {
                        cy = hj.y; cm = hj.m; curD = hj.d
                        useDate = dateStr(cy, cm, curD)
                        break
                    }
                }
            }

            // 汇总行（"合计 1234.00"、"本月支出 …"）只在开头命中时跳过，别误伤长名称的商户
            if (skipWords.any { rowText.trim().startsWith(it) }) return@forEachIndexed
            // 同时出现"支出"和"收入"的是月度汇总，不是一笔流水
            if (rowText.contains("支出") && rowText.contains("收入")) return@forEachIndexed

            // ② 找金额：右往左，先认整块纯金额，再认块尾金额。
            //    每块先切掉余额列、再抠掉日期时间，手机号和订单号就不会冒充金额。
            var amtTry: Amt? = null
            for (i in row.indices.reversed()) {
                // 同一条水平线上写着「余额 / 额度」的纯数字块 → 余额列，永不当流水
                if (isBalValueBlock(row[i], labels)) continue
                val core = coreText(row[i].text)
                if (core.isEmpty()) continue
                val strict = amtStrict.find(core)
                if (strict != null && strict.range.first == 0 && strict.range.last == core.length - 1) {
                    val intPart = strict.groupValues[2].replace(",", "")
                    val dec = strict.groupValues[3]
                    val v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: continue
                    if (v <= 0.0 || v > 10_000_000.0) continue
                    amtTry = Amt(v, strict.groupValues[1], i, "")
                    break
                }
                val tail = tailAmount(core)
                if (tail != null) { amtTry = tail.copy(idx = i); break }
            }
            // ③ 同一行被 OCR 粘成一整块时，整行（已切余额、去时间）尾部再找一次
            if (amtTry == null) {
                amtTry = tailAmount(coreText(row.joinToString(" ") { it.text }))
            }
            if (amtTry == null) {
                val core = coreText(row.joinToString(" ") { it.text })
                val m = amtLoose.find(core) ?: return@forEachIndexed
                val v = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: return@forEachIndexed
                amtTry = Amt(v, m.groupValues[1], -1, "")
            }
            val amt = amtTry ?: return@forEachIndexed
            // 最后一道闸：挑中的金额正好等于本行余额/额度，一律当余额行丢掉
            val rowRaw = row.joinToString(" ") { it.text }
            if (balanceVals(rowRaw).any { kotlin.math.abs(it - amt.v) < 0.005 }) return@forEachIndexed
            // 光秃秃一个数字、又没有半个文字，且这个数值属于余额列 → 丢掉
            val hasWords = row.any { l ->
                coreText(l.text).any { c -> c.isLetter() && c != '元' }
            }
            if (!hasWords && balNums.any { kotlin.math.abs(it - amt.v) < 0.005 }) return@forEachIndexed

            var time = ""
            row.forEach { l ->
                val t = norm(l.text)
                val tm = Regex("""(\d{1,2})[:：](\d{2})""").find(t)
                if (tm != null && !t.contains("余额") && time.isEmpty()) {
                    time = "%02d:%02d".format(tm.groupValues[1].toIntOrNull() ?: 0, tm.groupValues[2].toIntOrNull() ?: 0)
                }
            }
            // 时间也在下面那一行（和日期一起），同样往后看
            if (time.isEmpty()) {
                val until = minOf(idx + 2, rows.size - 1)
                for (j in (idx + 1)..until) {
                    val tm = Regex("""(\d{1,2})[:：](\d{2})""").find(texts[j]) ?: continue
                    time = "%02d:%02d".format(tm.groupValues[1].toIntOrNull() ?: 0, tm.groupValues[2].toIntOrNull() ?: 0)
                    break
                }
            }

            val noteParts = row.mapIndexedNotNull { i, l ->
                when {
                    i == amt.idx -> if (amt.prefix.isNotBlank()) amt.prefix else null
                    else -> {
                        val c = coreText(l.text)
                        if (c.isEmpty() || dateHit(c, cy) != null && c.length <= 12) null else c
                    }
                }
            }
            var note = noteParts.joinToString(" ").replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '|', '，', ',')
            note = note.replace(Regex("""^[¥￥+\-]\s*"""), "").trim()

            val type = when {
                amt.sign == "-" -> "out"
                amt.sign == "+" -> "in"
                inWords.any { rowText.contains(it) } && !outWords.any { rowText.contains(it) } -> "in"
                outWords.any { rowText.contains(it) } && !inWords.any { rowText.contains(it) } -> "out"
                else -> "out"
            }

            out.put(
                JSONObject().apply {
                    put("date", useDate)
                    put("time", time)
                    put("note", note.ifBlank { if (type == "in") "转入" else "支出" })
                    put("amount", Math.round(amt.v * 100) / 100.0)
                    put("type", type)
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


