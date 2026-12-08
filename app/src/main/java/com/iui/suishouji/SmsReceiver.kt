package com.iui.suishouji

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * 收银行短信就记一笔。
 * 只在本机解析，不外传；非银行短信（验证码、营销）直接跳过。
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context?, intent: Intent?) {
        val c = ctx ?: return
        val i = intent ?: return
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val msgs = try {
            Telephony.Sms.Intents.getMessagesFromIntent(i)
        } catch (e: Exception) {
            null
        } ?: return
        if (msgs.isEmpty()) return

        val body = msgs.joinToString("") { it.displayMessageBody ?: "" }
        if (body.isBlank()) return
        val sender = msgs.firstOrNull()?.displayOriginatingAddress ?: "SMS"
        val ts = msgs.firstOrNull()?.timestampMillis?.takeIf { it > 0 } ?: System.currentTimeMillis()

        // 带钱但没判成银行短信的也留痕，否则面板上看不出"短信到底收没收到"
        if (!BankSmsParser.looksLikeBank(body, sender)) {
            if (BankSmsParser.hasMoney(body)) {
                PayDiag.seen(c, "SMS:$sender", body, false, "有金额但没判成银行短信")
            } else {
                PayDiag.noise(c, "SMS:$sender", body)
            }
            return
        }

        val item = BankSmsParser.parse(sender, body, ts)
        if (item == null) {
            PayDiag.seen(c, "SMS:$sender", body, false, "银行短信没认出金额或方向")
            return
        }
        if (PayQueue.hasFingerprint(c, item.fingerprint) || PayQueue.similarExists(c, item)) {
            PayDiag.seen(c, "SMS:$sender", body, false, "重复短信，已跳过")
            return
        }

        PayQueue.add(c, item)
        PayDiag.seen(c, "SMS:$sender", body, true, "短信已记一笔 ${item.amount}")
        c.sendBroadcast(Intent(PayListenerService.ACTION_NEW_PAY).setPackage(c.packageName))
    }
}