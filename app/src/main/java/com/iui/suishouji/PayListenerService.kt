package com.iui.suishouji

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 读取支付宝 / 微信的支付、收款通知。
 * 用户需在「设置 → 通知 → 通知使用权」里手动授权一次。
 */
class PayListenerService : NotificationListenerService() {

    companion object {
        const val ACTION_NEW_PAY = "com.iui.suishouji.NEW_PAY"
        private const val TAG = "PayListener"
        private val TARGET_PKGS = setOf(
            "com.tencent.mm",                    // 微信
            "com.eg.android.AlipayGphone"        // 支付宝
        )
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "listener connected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (!TARGET_PKGS.contains(n.packageName)) return

        val extras = n.notification?.extras ?: return
        val parts = ArrayList<String>(4)
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.let { if (it.isNotBlank()) parts.add(it) }

        val raw = parts.joinToString(" | ")
        if (raw.isBlank()) return

        val item = PayParser.parse(n.packageName, raw, n.postTime) ?: return
        if (PayQueue.hasFingerprint(this, item.fingerprint)) return

        PayQueue.add(this, item)
        Log.i(TAG, "captured ${item.type} ${item.amount} ${item.note}")

        // 通知页面刷新（App 在前台时）
        sendBroadcast(Intent(ACTION_NEW_PAY).setPackage(packageName))
    }
}