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

    private val skipWords = listOf(
        "合计", "总计", "小计", "本月", "上月", "筛选", "更多", "加载",
        "没有更多", "查看全部", "收支分析", "统计", "余额", "全部账单", "查看账单"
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
        // 块尾跟着的是"余额 / 可用额度"这种数字，不是这笔的钱
        if (prefix.contains("余额") || prefix.contains("额度") || prefix.contains("积分")) return null
        return Amt(v, sign, -1, prefix)
    }

    private fun buildEntries(lines: List<Ln>): JSONArray {
        val out = JSONArray()
        val rows = toRows(lines)
        val cal = Calendar.getInstance()
        var cy = cal.get(Calendar.YEAR)
        var cm = cal.get(Calendar.MONTH) + 1
        var curD = cal.get(Calendar.DAY_OF_MONTH)
        var curDate = dateStr(cy, cm, curD)

        rows.forEach { row ->
            val rowText = row.joinToString(" ") { it.text }.trim()
            if (rowText.isEmpty()) return@forEach

            // ① 先看是不是日期分组头
            val hit = dateHit(rowText, cy)
            if (hit != null) {
                if (hit.m > 0) { cy = hit.y; cm = hit.m }
                if (hit.d > 0) curD = hit.d else if (hit.m > 0) curD = 1
                curDate = dateStr(cy, cm, curD)
            }

            // 汇总行（"合计 1234.00"、"本月支出 …"）只在开头命中时跳过，别误伤长名称的商户
            if (skipWords.any { rowText.trim().startsWith(it) }) return@forEach
            // 同时出现"支出"和"收入"的是月度汇总，不是一笔流水
            if (rowText.contains("支出") && rowText.contains("收入")) return@forEach

            // ② 找金额：右往左，先认整块纯金额，再认块尾金额
            var amt: Amt? = null
            for (i in row.indices.reversed()) {
                val t = row[i].text.trim()
                if (t.isEmpty() || timeRe.matches(t)) continue
                val strict = amtStrict.find(t)
                if (strict != null && strict.range.first == 0 && strict.range.last == t.length - 1) {
                    val intPart = strict.groupValues[2].replace(",", "")
                    val dec = strict.groupValues[3]
                    val v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: continue
                    if (v <= 0.0 || v > 10_000_000.0) continue
                    amt = Amt(v, strict.groupValues[1], i, "")
                    break
                }
                val tail = tailAmount(t)
                if (tail != null) { amt = tail.copy(idx = i); break }
            }
            // ③ 同一行被 OCR 粘成一整块时，整行尾部找
            if (amt == null && row.size == 1) amt = tailAmount(rowText)
            if (amt == null) {
                val m = amtLoose.find(rowText) ?: return@forEach
                val v = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: return@forEach
                amt = Amt(v, m.groupValues[1], -1, "")
            }

            var time = ""
            row.forEach { l ->
                val t = l.text.trim()
                val tm = timeRe.find(t)
                if (tm != null && time.isEmpty()) {
                    time = "%02d:%02d".format(tm.groupValues[1].toIntOrNull() ?: 0, tm.groupValues[2].toIntOrNull() ?: 0)
                }
            }

            val noteParts = row.mapIndexedNotNull { i, l ->
                val t = l.text.trim()
                when {
                    i == amt.idx -> if (amt.prefix.isNotBlank()) amt.prefix else null
                    t.isEmpty() -> null
                    timeRe.matches(t) || t == time -> null
                    dateHit(t, cy) != null && t.length <= 12 -> null
                    else -> t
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
                    put("date", curDate)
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
