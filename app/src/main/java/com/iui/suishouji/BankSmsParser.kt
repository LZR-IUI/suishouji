package com.iui.suishouji

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 解析银行短信里的收支。
 * 短信里金额、方向、卡尾号基本都是明文，比 App 通知可靠得多，所以自动记账只走这条路。
 * 认不出就丢，原文留在诊断面板里方便人工核对。
 *
 * 设计要点（改过多轮，踩过的坑都写在这儿）：
 * ① 金额先收集所有候选再择优，不做「第一个匹配就返回」—— 工行常见
 *    「本次消费128.50元，可用余额12345.67元」，先出现的未必是交易额。
 * ② 方向按「离金额最近的方向词」判，不按包含。否则「收到转账」会被
 *    「转账」这个弱词拉成支出。
 * ③ 屏蔽词只留真正的验证码/营销话术，绝不放「办理 / 活动 / 贷款」这种
 *    会出现在正经交易短信里的词。
 * ④ 银行名同时认全称、简称、英文代码，号码一律先剥掉国家码再判。
 */
object BankSmsParser {

    private const val AMT = """([0-9][0-9,]*(?:\.[0-9]{1,2})?)"""
    private const val CUR = """(?:人民币|CNY|RMB|CN¥|¥|￥)"""
    private const val CTX = """(?:交易金额|消费金额|支付金额|付款金额|还款金额|取款金额|转账金额|收款金额|发生金额|金额|交易|消费|支付|付款|支出|收入|存入|转入|转出|扣款|取款|还款|入账|到账|收到|收款|退款|汇入|代发|工资|利息|结息)"""

    /** 金额：先认带语境的，再认带货币前缀的，最后认「xx元」 */
    private val amountPatterns = listOf(
        Regex("$CTX[:：为]?\\s*[（(]?\\s*(?:人民币|CNY|RMB)?\\s*[）)]?\\s*$CUR\\s*$AMT"),
        Regex("$CUR\\s*$AMT"),
        Regex("$AMT\\s*元")
    )

    /** 这些词后面的数字不是这笔交易的钱 */
    private val residualWords = listOf(
        "余额", "额度", "限额", "积分", "可用", "剩余", "账单", "优惠", "立减",
        "折扣", "折后", "原价", "满减", "返现比例", "预计", "最高", "最低", "平均"
    )

    /** 强方向词：出现即说明这笔钱往哪走 */
    private val inWords = listOf(
        "转入", "收入", "存入", "入账", "到账", "退款", "退货", "汇入", "代发",
        "工资", "利息", "结息", "收款", "收到", "补贴", "报销", "红包", "返现"
    )
    private val outWords = listOf(
        "支出", "消费", "付款", "支付", "扣款", "代扣", "取款", "转出", "缴费",
        "还款", "手续费", "提现", "购买", "透支", "转给", "付给", "汇款"
    )
    /** 只在没别的方向词时才用的弱词 */
    private val weakOutWords = listOf("转账", "转帐")

    /** 这些词出现就别记：验证码、营销、额度提醒 */
    private val ignoreWords = listOf(
        "验证码", "动态码", "校验码", "动态密码", "登录密码", "修改密码", "交易密码",
        "额度提醒", "账单日", "到期还款日", "请勿泄露", "谨防", "诈骗", "中奖",
        "理财推荐", "回馈", "优惠券", "退订", "回复TD", "回复Q"
    )

    /** 银行：全称 + 简称 + 英文代码 + 港澳台常见行，统一按小写包含判 */
    private val bankNames = listOf(
        "工商银行", "中国工商", "工行", "icbc",
        "建设银行", "中国建设", "建行", "ccb",
        "农业银行", "中国农业", "农行", "abchina",
        "中国银行", "中行", "boc",
        "交通银行", "交行", "bankcomm",
        "招商银行", "招行", "cmb",
        "邮储银行", "邮政储蓄", "邮储", "psbc",
        "中信银行", "中信", "citic",
        "民生银行", "民生", "cmbc",
        "兴业银行", "兴业", "cib",
        "光大银行", "光大", "cebbank",
        "华夏银行", "华夏", "hxb",
        "广发银行", "广发", "cgb",
        "平安银行", "平安", "pab",
        "浦发银行", "浦发", "spdb",
        "上海银行", "北京银行", "宁波银行", "江苏银行", "南京银行", "杭州银行",
        "浙商银行", "恒丰银行", "渤海银行", "徽商银行", "长沙银行", "成都银行",
        "重庆银行", "青岛银行", "西安银行", "大连银行", "天津银行", "广州银行",
        "郑州银行", "苏州银行", "贵阳银行", "兰州银行", "哈尔滨银行", "锦州银行",
        "盛京银行", "龙江银行", "吉林银行", "内蒙古银行", "宁夏银行", "青海银行",
        "桂林银行", "北部湾银行", "汉口银行", "东莞银行", "温州银行", "台州银行",
        "农商银行", "农村商业银行", "农村信用社", "农信", "村镇银行", "信用联社",
        "汇丰", "hsbc", "渣打", "scb", "花旗", "citi", "东亚银行", "星展", "dbs",
        "恒生银行", "大华银行", "华侨永亨", "南洋商业银行", "中银香港", "澳门国际银行"
    )

    /** 卡/账户的隐含说法，很多小银行的短信正文里不写"银行"两个字 */
    private val cardHints = listOf(
        "银行", "信用卡", "储蓄卡", "借记卡", "贷记卡", "一卡通", "账户", "帐户",
        "账号", "卡号", "尾号", "储蓄账户", "活期", "借记账户", "信用卡中心"
    )

    /**
     * 各家银行的客服 / 短信服务号。发件人出现这串数字就不用看正文，
     * 直接知道是哪家银行 —— 号码比正文里的签名更不容易被改写。
     * 只收确认过的号段，拿不准的不写进来，免得把别家的短信记成这家。
     */
    private val bankHotlines = listOf(
        "95588" to "工行",
        "95599" to "农行",
        "95566" to "中行",
        "95533" to "建行",
        "95559" to "交行",
        "95555" to "招行",
        "95580" to "邮储",
        "95558" to "中信",
        "95568" to "民生",
        "95595" to "光大",
        "95577" to "华夏",
        "95508" to "广发",
        "95511" to "平安",
        "95561" to "兴业",
        "95528" to "浦发",
        "95594" to "上海",
        "95526" to "北京",
        "95574" to "宁波",
        "95302" to "江苏",
        "95527" to "浙商",
        "95395" to "恒丰",
        "95541" to "渤海",
        "96588" to "徽商",
        "95537" to "哈尔滨",
        "95516" to "银联"
    )

    /**
     * 发件人号码清洗：只留数字，剥掉 0086 / +86 国家码，
     * 再剥掉 106 这类通道前缀（10695588 其实是工行）。
     */
    private fun senderDigits(sender: String): String {
        var s = sender.filter { it.isDigit() }
        if (s.startsWith("0086")) s = s.removePrefix("0086")
        else if (s.startsWith("86") && s.length > 7) s = s.removePrefix("86")
        if (s.startsWith("106")) {
            val tail = s.removePrefix("106").trimStart('0')
            if (tail.length >= 5 && tail.startsWith("9")) s = tail
        }
        return s
    }

    /** 按发件人号码认银行；认不出来返回空串 */
    fun bankOfSender(sender: String): String {
        val s = senderDigits(sender)
        if (s.isEmpty()) return ""
        bankHotlines.firstOrNull { it.first == s }?.let { return it.second }
        if (s.length > 6) {
            bankHotlines.firstOrNull { it.first == s.takeLast(6) }?.let { return it.second }
            bankHotlines.firstOrNull { it.first == s.takeLast(5) }?.let { return it.second }
        }
        bankHotlines.firstOrNull { s.contains(it.first) }?.let { return it.second }
        return ""
    }

    /** 银行服务号：认得的 955xx/953xx 号段，或 95/96 开头的短号，正文不写银行名也能认 */
    fun senderLooksBank(sender: String): Boolean {
        if (bankOfSender(sender).isNotEmpty()) return true
        val s = senderDigits(sender)
        if (s.isEmpty()) return false
        val core = if (s.length > 6) s.takeLast(6) else s
        if (core.length < 5) return false
        return core.startsWith("95") || core.startsWith("96")
    }

    /** 是不是一条和钱有关的银行短信（用来区分营销/验证码短信） */
    fun looksLikeBank(raw: String, sender: String = ""): Boolean {
        if (ignoreWords.any { raw.contains(it, ignoreCase = true) }) return false
        if (!hasMoney(raw)) return false
        if (hasBankWord(raw)) return true
        // 正文没点名，但来自银行服务号，且出现了收支字眼，也算
        return senderLooksBank(sender) &&
            (inWords.any { raw.contains(it) } || outWords.any { raw.contains(it) } ||
                weakOutWords.any { raw.contains(it) })
    }

    fun hasMoney(raw: String): Boolean = extractAmount(raw) != null

    private fun hasBankWord(raw: String): Boolean {
        val low = raw.lowercase()
        if (bankNames.any { low.contains(it) }) return true
        return cardHints.any { raw.contains(it) }
    }

    fun parse(sender: String, rawIn: String, ts: Long): PayItem? {
        val raw = rawIn.replace('\n', ' ').replace('\u00A0', ' ').trim()
        if (raw.length < 8) return null
        if (ignoreWords.any { raw.contains(it, ignoreCase = true) }) return null
        if (!hasBankWord(raw) && !senderLooksBank(sender)) return null

        val amountHit = extractAmount(raw) ?: return null
        val amount = amountHit.first
        val amountIdx = amountHit.second
        if (amount <= 0.0 || amount > 10_000_000.0) return null

        val type = directionOf(raw, amountIdx) ?: return null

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

    /** 方向：哪个方向词离金额最近就按哪个；强词都没有时再看「转账」这种弱词 */
    private fun directionOf(raw: String, amountIdx: Int): String? {
        fun nearest(words: List<String>): Int {
            var best = Int.MAX_VALUE
            words.forEach { w ->
                var from = 0
                while (true) {
                    val i = raw.indexOf(w, from)
                    if (i < 0) break
                    val d = if (i >= amountIdx) i - amountIdx else amountIdx - i
                    if (d < best) best = d
                    from = i + w.length
                }
            }
            return best
        }

        val dIn = nearest(inWords)
        val dOut = nearest(outWords)
        if (dIn == Int.MAX_VALUE && dOut == Int.MAX_VALUE) {
            return if (weakOutWords.any { raw.contains(it) }) "out" else null
        }
        if (dIn == Int.MAX_VALUE) return "out"
        if (dOut == Int.MAX_VALUE) return "in"
        // 平手时按「先出现的那个」定，跟银行短信语序一致
        if (dIn < dOut) return "in"
        if (dOut < dIn) return "out"
        val iIn = inWords.filter { raw.contains(it) }.map { raw.indexOf(it) }.minOrNull() ?: Int.MAX_VALUE
        val iOut = outWords.filter { raw.contains(it) }.map { raw.indexOf(it) }.minOrNull() ?: Int.MAX_VALUE
        return if (iIn <= iOut) "in" else "out"
    }

    /** 金额候选：值、位置、是否带货币符号、离方向词的距离 */
    private data class Cand(val v: Double, val idx: Int, val strong: Boolean, val dist: Int)

    /** 从短信里挑出真正的交易金额：收集全部候选后择优，跳过余额/额度/优惠那类数字 */
    private fun extractAmount(raw: String): Pair<Double, Int>? {
        val bals = balanceValues(raw)

        val cands = ArrayList<Cand>()
        for (re in amountPatterns) {
            for (m in re.findAll(raw)) {
                val g = m.groups[1] ?: continue
                val start = g.range.first
                val end = g.range.last
                val before = raw.substring(maxOf(0, start - 12), start)
                if (residualWords.any { before.contains(it) }) continue
                val a0 = minOf(raw.length, end + 1)
                val tailRaw = raw.substring(a0, minOf(raw.length, a0 + 4)).trimStart()
                // 金额后面直接粘着「余额/额度/积分」才算抓错了列；带「元」的就是金额本身
                if (!tailRaw.startsWith("元") &&
                    (tailRaw.startsWith("余额") || tailRaw.startsWith("额度") || tailRaw.startsWith("积分")
                        || tailRaw.startsWith("可用"))
                ) continue
                val v = g.value.replace(",", "").toDoubleOrNull() ?: continue
                if (v <= 0.0) continue
                if (bals.any { Math.abs(it - v) < 0.005 }) continue
                val window = raw.substring(maxOf(0, start - 8), minOf(raw.length, end + 3))
                val strong = window.contains("¥") || window.contains("￥") ||
                    window.contains("人民币") || window.contains("CNY") || window.contains("RMB") ||
                    tailRaw.trimStart().startsWith("元")
                val dist = nearestDir(raw, start)
                cands.add(Cand(v, start, strong, dist))
            }
            if (cands.isNotEmpty()) break
        }
        if (cands.isEmpty()) return null
        // 带货币/带「元」的优先，其次离方向词最近的
        val best = cands.sortedWith(compareBy({ if (it.strong) 0 else 1 }, { it.dist }, { it.idx })).first()
        return Pair(best.v, best.idx)
    }

    private fun nearestDir(raw: String, at: Int): Int {
        var best = Int.MAX_VALUE
        (inWords + outWords).forEach { w ->
            val i = raw.indexOf(w)
            if (i >= 0) {
                val d = if (i >= at) i - at else at - i
                if (d < best) best = d
            }
        }
        return best
    }

    /** 短信里明写的余额数值（余额/可用余额/账户余额…），OCR 或排版换行都不影响 */
    private val balValueRe = Regex(
        """(?:余额|可用余额|账户余额|帐户余额|当前余额|结余|可用额度|信用额度)\s*[:：]?\s*$CUR\s*$AMT"""
    )

    private fun balanceValues(raw: String): List<Double> =
        balValueRe.findAll(raw).mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }.toList()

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
        Regex("""【([^】]{2,14})】""").find(raw)?.groupValues?.getOrNull(1)?.let { tag ->
            val hit = bankNames.firstOrNull { tag.lowercase().contains(it) }
            if (hit != null) return shortName(hit)
            if (tag.contains("银行")) return shortName(tag)
        }
        val low = raw.lowercase()
        val hit = bankNames.firstOrNull { low.contains(it) } ?: return ""
        return shortName(hit)
    }

    private fun shortName(full: String): String = when {
        full.contains("工商") || full.contains("工行") || full.contains("icbc") -> "工行"
        full.contains("建设") || full.contains("建行") || full.contains("ccb") -> "建行"
        full.contains("农业") || full.contains("农行") || full.contains("abchina") -> "农行"
        full.contains("中国银行") || full.contains("中行") || full.contains("boc") -> "中行"
        full.contains("交通") || full.contains("交行") || full.contains("bankcomm") -> "交行"
        full.contains("招商") || full.contains("招行") || full.contains("cmb") -> "招行"
        full.contains("邮储") || full.contains("邮政") -> "邮储"
        full.contains("中信") || full.contains("citic") -> "中信"
        full.contains("民生") -> "民生"
        full.contains("兴业") -> "兴业"
        full.contains("光大") -> "光大"
        full.contains("华夏") -> "华夏"
        full.contains("广发") -> "广发"
        full.contains("平安") -> "平安"
        full.contains("浦发") -> "浦发"
        full.contains("上海") -> "上海"
        full.contains("北京") -> "北京"
        full.contains("汇丰") || full.contains("hsbc") -> "汇丰"
        full.contains("渣打") || full.contains("scb") -> "渣打"
        full.contains("花旗") || full.contains("citi") -> "花旗"
        else -> full.removeSuffix("银行")
    }

    private fun noteOf(raw: String, sender: String, type: String): String {
        // 先看发件人号码（最可靠），再看正文签名，最后才是兜底
        val bank = bankOfSender(sender).ifBlank { bankOf(raw) }
            .ifBlank { if (raw.contains("信用卡")) "信用卡" else "银行" }
        val tail = Regex("""(?:尾号|末四位|卡号后四位|尾数)\s*(\d{4})""").find(raw)?.groupValues?.getOrNull(1)
        val prefix = if (tail != null) "$bank($tail)" else bank

        val merchant = Regex("""(?:向|付给|转给)([^\s，,。；;]{2,16}?)(?:转账|付款|支付|转)""")
            .find(raw)?.groupValues?.getOrNull(1)
            ?: Regex("""在\s*([^\s，,。；;]{2,16}?)\s*(?:消费|支付|购物|刷卡)""")
                .find(raw)?.groupValues?.getOrNull(1)
            ?: Regex("""(?:商户|收款方|对方户名|摘要|附言)\s*[:：]?\s*([^\s，,。；;]{2,16})""")
                .find(raw)?.groupValues?.getOrNull(1)

        val body = merchant?.trim()?.trimEnd('，', ',', '。', '.') ?: when (type) {
            "in" -> "转入"
            else -> "支出"
        }
        return "$prefix $body"
    }
}
