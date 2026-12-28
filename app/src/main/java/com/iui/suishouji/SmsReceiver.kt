package com.iui.suishouji

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject

/**
 * 银行短信中转站。
 *
 * 应用没开着也照样能收到短信（静态广播），所以先原样攒在 SharedPreferences 里，
 * 等页面起来再一次性交给 JS 去解析入账。攒的内容只在本机，不往外发。
 */
object SmsSpool {
    private const val SP = "sj_sms_spool"
    private const val KEY = "pending"
    private const val MAX = 40

    fun add(ctx: Context, sender: String, body: String, ts: Long) {
        try {
            val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            val arr = try {
                JSONArray(sp.getString(KEY, "[]") ?: "[]")
            } catch (e: Exception) {
                JSONArray()
            }
            // 同一条（发送方 + 内容一致）只留一份，长短信分片拼完也只算一条
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("s") == sender && o.optString("b") == body) return
            }
            val o = JSONObject()
            o.put("s", sender)
            o.put("b", body)
            o.put("t", ts)
            arr.put(o)
            while (arr.length() > MAX) arr.remove(0)
            sp.edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) {
        }
    }

    /** 取走全部待处理短信（取完即清空，保证不会重复入账） */
    fun drain(ctx: Context): String {
        return try {
            val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            val s = sp.getString(KEY, "[]") ?: "[]"
            sp.edit().putString(KEY, "[]").apply()
            s
        } catch (e: Exception) {
            "[]"
        }
    }
}

/** 收到短信（SMS_RECEIVED）就攒起来，应用活着顺手叫页面来取 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        try {
            val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
            if (msgs.isEmpty()) return
            val from = msgs[0].originatingAddress ?: ""
            val sb = StringBuilder()
            var ts = System.currentTimeMillis()
            for (m in msgs) {
                sb.append(m.messageBody ?: "")
                if (m.timestampMillis > 0) ts = m.timestampMillis
            }
            val body = sb.toString()
            if (body.isEmpty()) return
            SmsSpool.add(context, from, body, ts)
            val i = Intent(ACTION_SMS_IN)
            i.setPackage(context.packageName)
            context.sendBroadcast(i)
        } catch (e: Exception) {
        }
    }

    companion object {
        const val ACTION_SMS_IN = "com.iui.suishouji.SMS_IN"
    }
}
