package com.iui.suishouji

import android.app.Notification
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 备用通道：短信广播被国产 ROM 拦掉、或者这条根本不是普通短信（走的是 5G 消息 / RCS）时，
 * 通知栏里那份正文还能补上。
 *
 * 以前这里只认「短信类」包名，而且正文只从 EXTRA_TEXT / EXTRA_BIG_TEXT 里取。
 * 安卓「信息」App 和不少 5G 消息 App 用的是 MessagingStyle，正文全塞在 android.messages
 * 这个 Bundle 数组里，结果取出来只剩一个标题，工行 95588 就是这么漏掉的。现在：
 * ① 只排除微信、支付宝（用户明确不要这两个），其余 App 的通知都过一遍解析器
 * ② 正文按 title / text / bigText / subText / textLines / android.messages / historicMessages 全捞
 * ③ 每条通知都写进诊断记录，认没认出来、卡在哪一步都留痕，方便一眼定位
 */
class PayListenerService : NotificationListenerService() {

    companion object {
        const val ACTION_NEW_PAY = "com.iui.suishouji.NEW_PAY"
        private const val TAG = "PayListener"

        /** 用户明确不要的：微信、支付宝、QQ 的通知一律不记 */
        private val denyPkgs = listOf(
            "com.tencent.mm",
            "com.eg.android.alipaygphone",
            "com.tencent.mobileqq"
        )

        private fun isDenied(pkg: String): Boolean {
            val p = pkg.lowercase()
            return denyPkgs.any { p == it || p.startsWith("$it.") }
        }

        /** 通知正文里文字的存放位置，MessagingStyle 那两处最容易漏 */
        private val msgKeys = listOf("android.messages", "android.historicMessages")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        PayDiag.connected(this)
        Log.i(TAG, "listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        PayDiag.disconnected(this)
        Log.i(TAG, "listener disconnected")
    }

    /** 把一条通知里所有能取到的文字拼起来，取不到就返回空串 */
    @Suppress("DEPRECATION")
    private fun collectText(n: Notification): String {
        val ex = n.extras ?: return ""
        val sb = StringBuilder()
        fun add(cs: CharSequence?) {
            val s = cs?.toString()?.trim() ?: return
            if (s.isEmpty() || sb.contains(s)) return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(s)
        }
        add(ex.getCharSequence(Notification.EXTRA_TITLE))
        add(ex.getCharSequence(Notification.EXTRA_TEXT))
        add(ex.getCharSequence(Notification.EXTRA_BIG_TEXT))
        add(ex.getCharSequence(Notification.EXTRA_SUB_TEXT))
        ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { add(it) }
        // MessagingStyle：每条消息是一个 Bundle，正文在 "text" 里
        msgKeys.forEach { key ->
            val arr = try { ex.getParcelableArray(key) } catch (e: Exception) { null }
            arr?.forEach { p ->
                val b = p as? Bundle ?: return@forEach
                add(b.getCharSequence("text"))
            }
        }
        return sb.toString()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn2 = sbn ?: return
        if (isDenied(sbn2.packageName)) return
        val n = sbn2.notification ?: return
        val text = collectText(n)
        if (text.isBlank()) {
            PayDiag.noise(this, sbn2.packageName, "（这条通知取不到文字）")
            return
        }
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        // 通知没有发件号码，标题往往就是银行名（"工商银行"），当发件人喂给解析器
        val raw = if (title.isBlank() || text.startsWith(title)) text else "$title | $text"

        if (!BankSmsParser.looksLikeBank(raw, title)) {
            PayDiag.noise(this, sbn2.packageName, raw)
            return
        }

        val item = BankSmsParser.parse(title, raw, sbn2.postTime)
        if (item == null) {
            PayDiag.note(this, sbn2.packageName, raw, false, "通知里没认出金额或方向")
            return
        }
        if (PayQueue.hasFingerprint(this, item.fingerprint) || PayQueue.similarExists(this, item)) {
            PayDiag.note(this, sbn2.packageName, raw, false, "重复：这一笔已经记过")
            return
        }

        PayQueue.add(this, item)
        PayDiag.note(this, sbn2.packageName, raw, true, "已记一笔 %.2f 元".format(item.amount))
        Log.i(TAG, "captured ${item.type} ${item.amount} ${item.note}")

        sendBroadcast(Intent(ACTION_NEW_PAY).setPackage(packageName))
    }
}
