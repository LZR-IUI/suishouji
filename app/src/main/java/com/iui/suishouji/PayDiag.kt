package com.iui.suishouji

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动记账的运行诊断记录。
 * 通知监听服务把「收到了什么、认出没有」写在这里，页面上的检测按钮读出来给人看。
 */
object PayDiag {

    private const val PREF = "pay_diag"
    private val amountHint = Regex("""[¥￥]\s*\d|\d+(?:\.\d{1,2})?\s*元""")

    private fun p(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun connected(c: Context) {
        p(c).edit().putLong("connected", System.currentTimeMillis()).apply()
    }

    fun disconnected(c: Context) {
        p(c).edit().putLong("disconnected", System.currentTimeMillis()).apply()
    }

    /** 目标 App 来了通知，但完全没带金额字样，只记个数 */
    fun silent(c: Context) {
        val sp = p(c)
        sp.edit()
            .putInt("other", sp.getInt("other", 0) + 1)
            .putLong("lastAny", System.currentTimeMillis())
            .apply()
    }

    fun hasAmountHint(raw: String): Boolean = amountHint.containsMatchIn(raw)

    fun seen(c: Context, pkg: String, raw: String, ok: Boolean, reason: String) {
        val sp = p(c)
        val e = sp.edit()
        e.putInt("posted", sp.getInt("posted", 0) + 1)
        if (ok) {
            e.putInt("parsed", sp.getInt("parsed", 0) + 1)
        } else if (reason.startsWith("重复")) {
            e.putInt("dup", sp.getInt("dup", 0) + 1)
        } else {
            e.putInt("failed", sp.getInt("failed", 0) + 1)
        }
        e.putLong("lastTs", System.currentTimeMillis())
        e.putString("lastPkg", pkg)
        e.putString("lastRaw", raw.take(200))
        e.putString("lastReason", reason)
        e.putBoolean("lastOk", ok)
        e.apply()
    }

    fun reset(c: Context) {
        p(c).edit().clear().apply()
    }

    fun json(c: Context): String {
        val sp = p(c)
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        fun t(key: String): String {
            val v = sp.getLong(key, 0L)
            return if (v <= 0L) "" else fmt.format(Date(v))
        }
        return JSONObject().apply {
            put("connected", t("connected"))
            put("disconnected", t("disconnected"))
            put("lastAny", t("lastAny"))
            put("lastTs", t("lastTs"))
            put("lastPkg", sp.getString("lastPkg", "") ?: "")
            put("lastRaw", sp.getString("lastRaw", "") ?: "")
            put("lastReason", sp.getString("lastReason", "") ?: "")
            put("lastOk", sp.getBoolean("lastOk", false))
            put("posted", sp.getInt("posted", 0))
            put("parsed", sp.getInt("parsed", 0))
            put("dup", sp.getInt("dup", 0))
            put("failed", sp.getInt("failed", 0))
            put("other", sp.getInt("other", 0))
        }.toString()
    }
}