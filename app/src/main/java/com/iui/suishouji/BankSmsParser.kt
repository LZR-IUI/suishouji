package com.iui.suishouji

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 解析银行短信里的收支。
 * 短信里金额、方向、卡尾号基本都是明文，比 App 通知可靠得多，所以自动记账只走这条路。
 * 认不出就丢，原文留在 src 里方便人工核对。
 */
object BankSmsParser {

    private val amountPatterns = listOf(
        Regex("""(?:人民币|RMB|CNY|¥|￥)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)"""),
        Regex("""([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*元"""),
        Regex("""金额\s*[:：]?\s*(?:人民币|CNY|RMB)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    )

    private val inWords = listOf(
        "收入", "存入", "转入", "入账", "到账", "退款", "退货", "汇入",
        "代发", "工资", "利息", "结息", "回单", "收款"
    )

    private val outWords = listOf(
        "支出", "消费", "支付", "付款", "扣款", "代扣", "取款", "转出",
        "转账", "缴费", "还款", "手续费", "提现", "购买"
    )

    private val ignoreWords = listOf(
        "验证码", "动态码", "校验码", "登录", "密码", "额度提醒",
        "账单日", "到期还款日", "请勿泄露", "谨防", "诈骗", "中奖", "贷款", "理财推荐"
    )

    private val bankNames = listOf(
        "工商银行", "建设银行", "农业银行", "中国银行", "交通银行", "招商银行",
        "邮储银行", "邮政储蓄", "中信银行", "民生银行", "兴业银行", "光大银行",
        "华夏银行", "广发银行", "平安银行", "浦发银行", "上海银行", "北京银行",
        "宁波银行", "江苏银行", "南京银行", "杭州银行", "浙商银行", "恒丰银行",
        "渤海银行", "徽商银行", "长沙银行", "成都银行", "重庆银行", "青岛银行",
        "农商银行", "农村商业银行", "农村信用社", "农信", "村镇银行",
        "汇丰", "渣打", "花旗", "东亚银行", "星展"
    )

    /** 是不是一条和钱有关的银行短信（用来区分营销/验证码短信） */
    fun looksLikeBank(raw: String): Boolean {
        if (ignoreWords.any { raw.contains(it) }) return false
        val hasBank = bankNames.any { raw.contains(it) } || raw.contains("银行") ||
            raw.contains("信用卡") || raw.contains("储蓄卡") || raw.contains("借记卡")
        val hasMoney = amountPatterns.any { it.containsMatchIn(raw) }
        return hasBank && hasMoney
    }

    fun parse(sender: String, rawIn: String, ts: Long): PayItem? {
        val raw = rawIn.replace('\n', ' ').replace('\u00A0', ' ').trim()
        if (raw.length < 8) return null
        if (ignoreWords.any { raw.contains(it) }) return null

        val hasBank = bankNames.any { raw.contains(it) } || raw.contains("银行") ||
            raw.contains("信用卡") || raw.contains("储蓄卡") || raw.contains("借记卡")
        if (!hasBank) return null

        val amount = amountPatterns.firstNotNullOfOrNull { r ->
            r.find(raw)?.groupValues?.getOrNull(1)?.replace(",", "")?.toDoubleOrNull()
        } ?: return null
        if (amount <= 0.0 || amount > 10_000_000.0) return null

        val hitIn = inWords.filter { raw.contains(it) }
        val hitOut = outWords.filter { raw.contains(it) }
        if (hitIn.isEmpty() && hitOut.isEmpty()) return null

        val type = when {
            hitIn.isNotEmpty() && hitOut.isEmpty() -> "in"
            hitOut.isNotEmpty() && hitIn.isEmpty() -> "out"
            else -> {
                val iIn = hitIn.minOf { raw.indexOf(it) }
                val iOut = hitOut.minOf { raw.indexOf(it) }
                if (iIn < iOut) "in" else "out"
            }
        }

        // 短信里的日期可能和系统时间差一天（跨零点），以短信正文日期为准
        val date = smsDate(raw, ts)
        val note = noteOf(raw, sender, type)
        val fp = "SMS|$type|$amount|${date}|${raw.hashCode()}"

        return PayItem(
            id = UUID.randomUUID().toString(),
            type = type,
            amount = Math.round(amount * 100) / 100.0,
            note = note,
            date = date,
            ts = ts,
            src = raw.take(200),
            fingerprint = fp
        )
    }

    private fun smsDate(raw: String, ts: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val cal = Calendar.getInstance().apply { timeInMillis = ts }

        Regex("""(\d{4})[年\-/](\d{1,2})[月\-/](\d{1,2})""").find(raw)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) return "%04d-%02d-%02d".format(y, mo, d)
        }
        Regex("""(\d{1,2})月(\d{1,2})日""").find(raw)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            val d = m.groupValues[2].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) {
                var y = cal.get(Calendar.YEAR)
                // 12月收到1月的短信（跨年）要往前退一年
                if (mo > cal.get(Calendar.MONTH) + 3) y -= 1
                return "%04d-%02d-%02d".format(y, mo, d)
            }
        }
        return fmt.format(Date(ts))
    }

    private fun bankOf(raw: String): String {
        Regex("""【([^】]{2,12})】""").find(raw)?.groupValues?.getOrNull(1)?.let { tag ->
            val hit = bankNames.firstOrNull { tag.contains(it) }
            if (hit != null) return shortName(hit)
            if (tag.contains("银行")) return shortName(tag)
        }
        val hit = bankNames.firstOrNull { raw.contains(it) } ?: return ""
        return shortName(hit)
    }

    private fun shortName(full: String): String = when {
        full.contains("工商") -> "工行"
        full.contains("建设") -> "建行"
        full.contains("农业") -> "农行"
        full.contains("中国银行") -> "中行"
        full.contains("交通") -> "交行"
        full.contains("招商") -> "招行"
        full.contains("邮储") || full.contains("邮政") -> "邮储"
        full.contains("中信") -> "中信"
        full.contains("民生") -> "民生"
        full.contains("兴业") -> "兴业"
        full.contains("光大") -> "光大"
        full.contains("华夏") -> "华夏"
        full.contains("广发") -> "广发"
        full.contains("平安") -> "平安"
        full.contains("浦发") -> "浦发"
        full.contains("上海") -> "上海"
        full.contains("北京") -> "北京"
        else -> full.removeSuffix("银行")
    }

    private fun noteOf(raw: String, sender: String, type: String): String {
        val bank = bankOf(raw).ifBlank { if (raw.contains("信用卡")) "信用卡" else "银行" }
        val tail = Regex("""(?:尾号|末四位|卡号后四位)\s*(\d{4})""").find(raw)?.groupValues?.getOrNull(1)
        val prefix = if (tail != null) "$bank($tail)" else bank

        val merchant = Regex("""(?:向|付给|转给)([^\s，,。；;]{2,16}?)(?:转账|付款|支付|转)""")
            .find(raw)?.groupValues?.getOrNull(1)
            ?: Regex("""在\s*([^\s，,。；;]{2,16}?)\s*(?:消费|支付|购物)""")
                .find(raw)?.groupValues?.getOrNull(1)
            ?: Regex("""(?:商户|收款方|对方户名|摘要)\s*[:：]?\s*([^\s，,。；;]{2,16})""")
                .find(raw)?.groupValues?.getOrNull(1)

        val body = merchant?.trim()?.trimEnd('，', ',', '。', '.') ?: when (type) {
            "in" -> "转入"
            else -> "支出"
        }
        return "$prefix $body"
    }
}