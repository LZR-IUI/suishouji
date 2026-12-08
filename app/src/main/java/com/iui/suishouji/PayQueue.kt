package com.iui.suishouji

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 一条从支付宝/微信通知里解析出来的收支
 */
data class PayItem(
    val id: String,
    val type: String,        // "in" / "out"
    val amount: Double,
    val note: String,
    val date: String,        // yyyy-MM-dd
    val ts: Long,
    val src: String,         // 通知原文，便于核对
    val fingerprint: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("amount", amount)
        put("note", note)
        put("date", date)
        put("ts", ts)
        put("src", src)
        put("fingerprint", fingerprint)
    }

    companion object {
        fun fromJson(o: JSONObject) = PayItem(
            id = o.optString("id", UUID.randomUUID().toString()),
            type = o.optString("type", "out"),
            amount = o.optDouble("amount", 0.0),
            note = o.optString("note", ""),
            date = o.optString("date", ""),
            ts = o.optLong("ts", System.currentTimeMillis()),
            src = o.optString("src", ""),
            fingerprint = o.optString("fingerprint", "")
        )
    }
}

/**
 * 待同步队列：通知监听服务写入，页面打开时取走。
 * 用 SharedPreferences 持久化，WebView 不在后台也不会丢。
 */
object PayQueue {
    private const val PREF = "pay_queue"
    private const val KEY_LIST = "list"
    private const val KEY_FP = "fingerprints"
    private const val MAX_ITEMS = 300
    private const val MAX_FP = 400

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun add(c: Context, item: PayItem) {
        val p = prefs(c)
        val arr = JSONArray(p.getString(KEY_LIST, "[]"))
        arr.put(item.toJson())
        val keep = if (arr.length() > MAX_ITEMS) {
            JSONArray().also { out ->
                for (i in (arr.length() - MAX_ITEMS) until arr.length()) out.put(arr.getJSONObject(i))
            }
        } else arr

        val fset = p.getStringSet(KEY_FP, emptySet())?.toMutableSet() ?: mutableSetOf()
        fset.add(item.fingerprint)
        val trimmed = if (fset.size > MAX_FP) fset.toList().takeLast(MAX_FP).toSet() else fset

        p.edit().putString(KEY_LIST, keep.toString()).putStringSet(KEY_FP, trimmed).apply()
    }

    fun hasFingerprint(c: Context, fp: String): Boolean {
        val fset = prefs(c).getStringSet(KEY_FP, emptySet()) ?: return false
        return fset.contains(fp)
    }

    /**
     * 同一笔钱常被报两次：短信广播一次、通知栏又一次，两者的原文不同、
     * 指纹自然也不同。所以再按「同天 + 同方向 + 同金额 + 5 分钟内」兜一层。
     */
    fun similarExists(c: Context, item: PayItem): Boolean {
        val win = 5L * 60 * 1000
        return all(c).any { it.type == item.type && it.date == item.date && Math.abs(it.amount - item.amount) < 0.005 && Math.abs(it.ts - item.ts) <= win }
    }

    fun all(c: Context): List<PayItem> {
        val arr = JSONArray(prefs(c).getString(KEY_LIST, "[]"))
        val out = ArrayList<PayItem>(arr.length())
        for (i in 0 until arr.length()) out.add(PayItem.fromJson(arr.getJSONObject(i)))
        return out
    }

    fun allJson(c: Context): String = JSONArray().also { a -> all(c).forEach { a.put(it.toJson()) } }.toString()

    fun consume(c: Context, ids: Set<String>) {
        if (ids.isEmpty()) return
        val arr = JSONArray(prefs(c).getString(KEY_LIST, "[]"))
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (!ids.contains(o.optString("id"))) keep.put(o)
        }
        prefs(c).edit().putString(KEY_LIST, keep.toString()).apply()
    }

    fun todayText(c: Context): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val today = fmt.format(Date())
        val list = all(c)
        val todayItems = list.filter { it.date == today }
        fun sum(t: String) = todayItems.filter { it.type == t }.sumOf { it.amount }
        return "今日自动记账 ${todayItems.size} 笔 · 支出 %.2f · 收入 %.2f".format(sum("out"), sum("in"))
    }
}