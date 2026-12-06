package com.iui.suishouji

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 从微信 / 支付宝通知文本里解析收支。
 * 通知格式会随版本变化，识别不到就丢弃，原文始终保留在 src 字段里。
 */
object PayParser {

    private val amountPatterns = listOf(
        Regex("""[¥￥]\s*([0-9]{1,6}(?:\.[0-9]{1,2})?)"""),
        Regex("""([0-9]{1,6}(?:\.[0-9]{1,2})?)\s*元"""),
        Regex("""金额[：:\s]*([0-9]{1,6}(?:\.[0-9]{1,2})?)""")
    )

    private val inWords = listOf(
        "收款到账", "已收款", "收款成功", "收到转账", "已收钱",
        "到账", "入账", "收入", "退款", "已退还", "退款成功"
    )

    private val outWords = listOf(
        "支付成功", "付款成功", "成功付款", "已付款", "支付给",
        "付款给", "消费", "扣款", "支出", "交易成功", "已支付", "转账成功"
    )

    private val ignoreWords = listOf(
        "已存入零钱", "余额提醒", "零钱余额", "请确认", "验证码",
        "登录", "广告", "红包即将"
    )

    fun parse(pkg: String, raw: String, ts: Long): PayItem? {
        val s = raw.replace('\n', ' ').replace('\u00A0', ' ').trim()
        if (s.length < 3) return null
        if (ignoreWords.any { s.contains(it) }) return null

        val amount = amountPatterns.firstNotNullOfOrNull { r ->
            r.find(s)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        } ?: return null
        if (amount <= 0.0 || amount > 1_000_000.0) return null

        val hitIn = inWords.filter { s.contains(it) }
        val hitOut = outWords.filter { s.contains(it) }
        if (hitIn.isEmpty() && hitOut.isEmpty()) return null

        val type = when {
            hitIn.isNotEmpty() && hitOut.isEmpty() -> "in"
            hitOut.isNotEmpty() && hitIn.isEmpty() -> "out"
            else -> {
                // 两边都有：看关键词出现的先后，谁更靠前按谁算
                val iIn = hitIn.minOf { s.indexOf(it) }
                val iOut = hitOut.minOf { s.indexOf(it) }
                if (iIn < iOut) "in" else "out"
            }
        }

        val note = merchantOf(pkg, s, type)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(ts))
        val fp = "$pkg|$type|$amount|${ts / 60000}"

        return PayItem(
            id = UUID.randomUUID().toString(),
            type = type,
            amount = Math.round(amount * 100) / 100.0,
            note = note,
            date = date,
            ts = ts,
            src = s.take(160),
            fingerprint = fp
        )
    }

    private fun merchantOf(pkg: String, s: String, type: String): String {
        val wechat = Regex("""微信支付[\s·\-—:：]*([^\s，,。；;|]{2,18})""")
        val payer = Regex("""(?:收款方|付款给|商户|向)\s*[：:]?\s*([^\s，,。；;|]{2,18})""")
        val hit = wechat.find(s)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: payer.find(s)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

        val fallback = when {
            pkg == "com.tencent.mm" -> "微信支付"
            pkg == "com.eg.android.AlipayGphone" -> "支付宝"
            else -> "自动记账"
        }
        val name = hit?.trim()?.trimEnd('，', ',', '。') ?: fallback
        return if (type == "in") "$name 收款" else name
    }
}