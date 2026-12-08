package com.iui.suishouji

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 兜底通道：直接读手机短信收件箱里最近的银行短信补记。
 * 有些机型（尤其国产 ROM）根本不把短信广播发给第三方应用，
 * 靠这个接口在每次打开 App 时补一遍，短信不会白收。
 */
object SmsInbox {

    private const val URI_INBOX = "content://sms/inbox"

    fun scan(ctx: Context, days: Int): String {
        val out = JSONObject()
        val added = ArrayList<String>()
        var scanned = 0
        var matched = 0
        var failed = 0
        val skipped = ArrayList<String>()
        val now = System.currentTimeMillis()
        val since = now - days.toLong() * 24 * 3600 * 1000
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)

        try {
            val cursor = ctx.contentResolver.query(
                Uri.parse(URI_INBOX),
                arrayOf("address", "body", "date"),
                "date > ?",
                arrayOf(since.toString()),
                "date DESC"
            )
            cursor?.use { c ->
                val iAddr = c.getColumnIndex("address")
                val iBody = c.getColumnIndex("body")
                val iDate = c.getColumnIndex("date")
                var guard = 0
                while (c.moveToNext() && guard++ < 400) {
                    scanned++
                    val addr = if (iAddr >= 0) c.getString(iAddr) ?: "" else ""
                    val body = if (iBody >= 0) c.getString(iBody) ?: "" else ""
                    val ts = if (iDate >= 0) c.getLong(iDate) else now
                    if (body.isBlank()) continue
                    if (!BankSmsParser.looksLikeBank(body, addr)) { skipped.add(addr.take(24) + "｜" + body.take(46)); continue }
                    matched++
                    val item = BankSmsParser.parse(addr, body, ts)
                    if (item == null) {
                        failed++
                        continue
                    }
                    if (PayQueue.hasFingerprint(ctx, item.fingerprint) || PayQueue.similarExists(ctx, item)) continue
                    // 同一天同金额同方向的，已经在账里的也不再重复写
                    PayQueue.add(ctx, item)
                    added.add("${item.date}|${item.amount}|${item.note}")
                }
            }
        } catch (e: Exception) {
            out.put("err", e.message ?: "读不到短信")
        }

        out.put("ok", true)
        out.put("scanned", scanned)
        out.put("matched", matched)
        out.put("failed", failed)
        out.put("added", added.size)
        out.put("skipped", JSONArray(skipped.take(8)))
        out.put("titles", JSONArray(added))
        out.put("today", fmt.format(Date(now)))
        return out.toString()
    }
}