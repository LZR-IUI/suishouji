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
    private val amtLoose = Regex("""([+\-])\s*[¥￥]\s*(\d[\d,]*(?:\.\d{1,2})?)""")
    private val timeRe = Regex("""^(\d{1,2})[:：](\d{2})$""")

    private val skipWords = listOf(
        "合计", "总计", "小计", "本月", "上月", "账单", "筛选", "更多", "加载",
        "没有更多", "查看全部", "收支分析", "统计", "余额", "全部", "全部账单"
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

    private fun buildEntries(lines: List<Ln>): JSONArray {
        val out = JSONArray()
        val rows = toRows(lines)
        val cal = Calendar.getInstance()
        var curDate = fmt(cal.time)

        rows.forEach { row ->
            val rowText = row.joinToString(" ") { it.text }.trim()
            if (rowText.isEmpty()) return@forEach

            // 日期分组头
            parseDate(rowText, cal)?.let { d ->
                val hasAmount = row.any { amtStrict.matches(it.text.trim()) }
                if (!hasAmount) {
                    curDate = d
                    return@forEach
                }
            }

            if (skipWords.any { rowText.contains(it) }) return@forEach

            // 金额：从右往左找最靠右的纯金额块
            var amount = 0.0
            var sign = ""
            var amtIdx = -1
            for (i in row.indices.reversed()) {
                val t = row[i].text.trim()
                if (timeRe.matches(t)) continue
                val m = amtStrict.find(t)
                if (m != null && m.range.first == 0 && m.range.last == t.length - 1) {
                    val intPart = m.groupValues[2].replace(",", "")
                    val dec = m.groupValues[3]
                    val v = (if (dec.isBlank()) intPart else "$intPart.$dec").toDoubleOrNull() ?: continue
                    if (v <= 0.0 || v > 10_000_000.0) continue
                    amount = v
                    sign = m.groupValues[1]
                    amtIdx = i
                    break
                }
            }
            if (amount <= 0.0) {
                val m = amtLoose.find(rowText) ?: return@forEach
                amount = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: return@forEach
                sign = m.groupValues[1]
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
                if (i == amtIdx) null
                else {
                    val t = l.text.trim()
                    if (t.isEmpty() || timeRe.matches(t) || t == time) null
                    else if (parseDate(t, cal) != null && t.length <= 12) null
                    else t
                }
            }
            var note = noteParts.joinToString(" ").trim()
            note = note.replace(Regex("""\s{2,}"""), " ").trim(' ', '-', '|')

            val type = when {
                sign == "-" -> "out"
                sign == "+" -> "in"
                inWords.any { rowText.contains(it) } && !outWords.any { rowText.contains(it) } -> "in"
                outWords.any { rowText.contains(it) } && !inWords.any { rowText.contains(it) } -> "out"
                else -> "out"
            }

            out.put(
                JSONObject().apply {
                    put("date", curDate)
                    put("time", time)
                    put("note", note.ifBlank { if (type == "in") "转入" else "支出" })
                    put("amount", Math.round(amount * 100) / 100.0)
                    put("type", type)
                }
            )
        }
        return out
    }

    private fun fmt(d: Date): String = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(d)

    private fun parseDate(s: String, cal: Calendar): String? {
        Regex("""(\d{4})[年\-/\.](\d{1,2})[月\-/\.](\d{1,2})""").find(s)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) return "%04d-%02d-%02d".format(y, mo, d)
        }
        Regex("""(\d{1,2})月(\d{1,2})日""").find(s)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            val d = m.groupValues[2].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) {
                var y = cal.get(Calendar.YEAR)
                if (mo > cal.get(Calendar.MONTH) + 3) y -= 1
                return "%04d-%02d-%02d".format(y, mo, d)
            }
        }
        if (s.contains("今天")) return fmt(cal.time)
        if (s.contains("昨天")) {
            val c = cal.clone() as Calendar
            c.add(Calendar.DAY_OF_YEAR, -1)
            return fmt(c.time)
        }
        return null
    }
}