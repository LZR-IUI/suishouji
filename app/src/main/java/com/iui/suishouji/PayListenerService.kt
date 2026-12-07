package com.iui.suishouji

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 备用通道：很多机型（尤其国产 ROM）给短信开通知时会带全文，
 * 系统级短信广播被拦时，这条还能补上。
 * 只认短信类 App，微信、支付宝通知一律不管。
 */
class PayListenerService : NotificationListenerService() {

    companion object {
        const val ACTION_NEW_PAY = "com.iui.suishouji.NEW_PAY"
        private const val TAG = "PayListener"

        private fun isSmsApp(pkg: String): Boolean {
            val p = pkg.lowercase()
            return p.contains("mms") || p.contains("messaging") || p.contains("sms") ||
                p.contains("telephony")
        }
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

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (!isSmsApp(n.packageName)) return

        val extras = n.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val parts = ArrayList<String>(3)
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }

        // 短信通知常把正文拆成多行 EXTRA_TEXT_LINES
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach {
            val s = it?.toString() ?: return@forEach
            if (s.isNotBlank() && !parts.contains(s)) parts.add(s)
        }

        val body = parts.joinToString(" ")
        val raw = if (title.isBlank()) body else "$title | $body"
        if (raw.isBlank()) return
        if (!BankSmsParser.looksLikeBank(raw)) {
            PayDiag.silent(this)
            return
        }

        val item = BankSmsParser.parse(title, body, n.postTime)
        if (item == null) {
            PayDiag.seen(this, n.packageName, raw, false, "短信通知没认出金额或方向")
            return
        }
        if (PayQueue.hasFingerprint(this, item.fingerprint)) return

        PayQueue.add(this, item)
        PayDiag.seen(this, n.packageName, raw, true, "短信通知已记一笔 ${item.amount}")
        Log.i(TAG, "captured ${item.type} ${item.amount} ${item.note}")

        sendBroadcast(Intent(ACTION_NEW_PAY).setPackage(packageName))
    }
}