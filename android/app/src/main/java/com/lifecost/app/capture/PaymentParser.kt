package com.lifecost.app.capture

import java.security.MessageDigest
import java.util.Base64

/**
 * 支付通知解析：从通知文本提取金额与收支方向。
 * 仅做保守解析——拿不准就不返回，绝不猜错（宁漏记不错记）。
 * 来源适配：每个 App 一组「支付上下文词 + 收入词 + 排除词」，见 SOURCES。
 */
object PaymentParser {

    internal fun digest(value: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
    }

    // 通知与历史账单双向核对，原始单号不进入备注或同步请求。
    internal fun importId(owner: Long, group: String, tradeDigest: String) =
        "bill-$group-" + digest("$owner|trade|$tradeDigest")

    internal fun captureId(owner: Long, key: String, amount: Double, type: String) =
        "capture-" + digest("$owner|$key|$amount|$type")

    data class Parsed(
        val amount: Double,
        val type: String, // "expense" | "income"
        val description: String,
        private val tradeDigest: String? = null,
    ) {
        fun syncId(owner: Long, source: String, eventKey: String, timestamp: Long): String {
            // 仅明确的交易号可跨来源。其余保持旧事件键，交给 Room 唯一索引原子防重。
            val key = if (tradeDigest != null) "trade|$tradeDigest" else "$source|$eventKey|$timestamp"
            return captureId(owner, key, amount, type)
        }

        internal fun importedId(owner: Long, group: String) = tradeDigest?.let { importId(owner, group, it) }
    }

    /** 单个支付 App 的解析规则 */
    data class SourceRule(
        val contextWords: List<String>,  // 必须命中其一，确认是支付场景
        val incomeWords: List<String>,   // 命中 → income
        val expenseWords: List<String>,  // 命中 → expense
        val excludeWords: List<String> = emptyList(), // 命中任一 → 跳过（营销/验证码等）
    )

    // ==================== 来源适配 ====================
    // 文案基于常见通知格式；真机文案有出入时回来改这里即可。
    private val SOURCES = mapOf(
        // 微信：标题多为"微信支付"
        "com.tencent.mm" to SourceRule(
            contextWords = listOf("微信支付", "收款码", "支付成功", "付款成功", "账单", "收款"),
            incomeWords = listOf("收款", "入账", "到账", "已收钱", "转账给你", "红包入账", "退回", "退款"),
            expenseWords = listOf("支付", "付款", "消费", "扣款"),
        ),
        // 支付宝
        "com.eg.android.AlipayGphone" to SourceRule(
            contextWords = listOf("支付宝", "付款成功", "支付成功", "收款", "账单"),
            incomeWords = listOf("收款", "入账", "到账", "已收钱", "转账给你", "退回", "退款"),
            expenseWords = listOf("支付", "付款", "消费", "扣款", "花呗还款成功"),
        ),
        // 云闪付（银联）
        "com.unionpay" to SourceRule(
            contextWords = listOf("云闪付", "银联", "交易", "消费", "收款"),
            incomeWords = listOf("入账", "到账", "退款", "退回", "收款"),
            expenseWords = listOf("消费", "支付", "付款", "扣款"),
        ),
        // 小米钱包（含 Mi Pay / 公交卡充值）
        "com.mipay.wallet" to SourceRule(
            contextWords = listOf("小米钱包", "Mi Pay", "支付", "充值", "交易"),
            incomeWords = listOf("退款", "退回", "到账", "入账"),
            expenseWords = listOf("支付", "消费", "扣款", "充值成功"),
        ),
        // 美团
        "com.sankuai.meituan" to SourceRule(
            contextWords = listOf("美团", "支付成功", "付款成功", "订单", "退款"),
            incomeWords = listOf("退款成功", "退款", "到账", "提现成功"),
            expenseWords = listOf("支付成功", "付款成功", "消费"),
            excludeWords = listOf("领券", "优惠券到账", "红包已到账", "砍价", "签到"),
        ),
        // 京东（主 App；京东金融另列）
        "com.jingdong.app.mall" to SourceRule(
            contextWords = listOf("京东", "支付成功", "付款成功", "订单", "白条"),
            incomeWords = listOf("退款成功", "退款", "到账", "返现"),
            expenseWords = listOf("支付成功", "付款成功", "消费", "白条支付"),
            excludeWords = listOf("领券", "优惠券", "红包", "签到", "京豆"),
        ),
        // 京东金融
        "com.jd.jrapp" to SourceRule(
            contextWords = listOf("京东金融", "白条", "金条", "支付", "入账"),
            incomeWords = listOf("入账", "到账", "退款", "返现", "收益发放"),
            expenseWords = listOf("支付", "消费", "还款成功", "扣款"),
            excludeWords = listOf("领券", "签到", "活动"),
        ),
        // 手机银行通用规则（包名按行注册，文案大都是「消费/支出 尾号xxxx」）
        // 收入词覆盖：工资入账/转入/退款；排除词挡掉营销推送
        "BANK_GENERIC" to SourceRule(
            contextWords = listOf("消费", "支出", "入账", "转账", "交易", "动账", "账户", "收款", "支付"),
            incomeWords = listOf("入账", "到账", "转入", "收款", "退回", "退款", "利息", "工资", "活期结算"),
            expenseWords = listOf("消费", "支出", "转出", "支付", "扣款", "快捷支付"),
            excludeWords = listOf("验证码", "动态码", "积分", "推荐", "活动", "领取", "优惠", "贷款", "额度"),
        ),
    )

    // 主流手机银行包名 → 走 BANK_GENERIC 规则
    private val BANK_PACKAGES = setOf(
        "com.chinamworld.main",        // 中国银行
        "com.icbc",                    // 工商银行
        "com.android.bankabc",         // 农业银行
        "com.chinamworld.bocmbci",     // 中国银行(旧)
        "com.ccb.ccbnetpay",           // 建设银行
        "cmb.pb",                      // 招商银行
        "com.cmb.pb",                  // 招商银行(兼容)
        "com.chinamworld.ccbmbci",     // 建设银行(旧)
        "com.psbc",                    // 邮储银行
        "com.cmbc.ccbmain",            // 民生银行
        "com.unicom.pay",              // 联通支付（小概率）
        "com.spdbccc.app",             // 浦发信用卡
        "com.citicbank.card",          // 中信银行
        "com.ebank.cgbchina",          // 广发银行
    )

    private fun ruleFor(pkg: String): SourceRule? = when {
        SOURCES.containsKey(pkg) -> SOURCES[pkg]
        pkg in BANK_PACKAGES -> SOURCES["BANK_GENERIC"]
        else -> null
    }

    // 同一交易的多条通知只有在明确给出唯一、完整的交易号时才共用标识。
    private val TRADE_LABEL = Regex("""交易(?:单|流水)?号""")
    private val TRADE_NUMBER = Regex(
        """(?:^|[\s，,。;；])交易(?:单|流水)?号\s*[:：]\s*([A-Za-z0-9]{12,64})(?=$|[，,。;；]|\s+[\u4E00-\u9FFF])""",
    )
    private val PRIVATE_FIELD = Regex("""(?:交易(?:单|流水)?号|订单号|流水号)\s*[:：]?\s*[^，,。;；\n]*""")
    private val PARTY_OR_LABEL = Regex("""(?:收款|付款|支付)(?:方式|金额|账户|帐号|账号|方|人|码|商户|渠道|时间|工具|卡|单号)""")
    private val INCOMING_PAYMENT = Regex(
        """(?:对方(?:向(?:你|您)|给(?:你|您))|向(?:你|您)(?:成功)?|收到(?:了)?(?:对方|他人)?(?:的)?)(?:付款|支付)""",
    )
    private val PAYMENT_REFUND = Regex("""(?:支付|消费|付款|扣款)(?=退款|已退回)""")
    private val UNCONFIRMED = Regex(
        """请求(?:付款|支付)|请(?:您|你)?(?:向[^，。\n]{1,30})?(?:付款|支付)|(?:对方|商家|商户)已?收款|(?:待|未)(?:到账|退款|扣款)|(?:收款|退款|支付|付款|扣款)中|即将扣款|向(?:你|您)收款""",
    )

    // 金额：￥ ¥ 前缀或 xx.xx元 / xx元 结尾
    private val AMOUNT = Regex("""(?:[￥¥]\s*|(?<![\d.,])(?=[\d,.]+\s*元))(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?(?![\d.,])\s*元?""")

    /**
     * 按来源包名解析。
     * @param pkg 通知来源包名
     * @param title 通知标题（如"微信支付"）
     * @param text 通知正文
     * @return 解析失败返回 null（静默跳过）
     */
    fun parse(pkg: String, title: String?, text: String?): Parsed? {
        val rule = ruleFor(pkg) ?: return null
        val full = ((title ?: "") + " " + (text ?: "")).trim()
        if (full.length < 4) return null

        // 营销/验证码等排除词优先
        if (rule.excludeWords.any { full.contains(it) } ||
            listOf("验证码", "动态码", "待支付", "待付款", "失败", "取消", "优惠券", "支付提醒", "预计到账",
                "待确认", "待收款", "收款请求", "申请退款", "退款申请", "退款中", "处理中", "未支付", "未付款",
                "待入账", "尚未到账", "正在支付", "免密支付已开通", "预授权").any { it in full }) return null

        // 必须命中支付场景上下文
        if (!rule.contextWords.any { full.contains(it) }) return null

        val m = AMOUNT.findAll(full).singleOrNull() ?: return null
        val amountStr = m.groupValues[1].replace(",", "") + "." + m.groupValues[2].ifEmpty { "0" }
        val amount = amountStr.toDoubleOrNull() ?: return null
        if (amount <= 0.0 || amount > 1_000_000.0) return null

        // 收付款对象是标签，不是资金方向。先把对方付款、消费退款当成完整语义处理。
        if (UNCONFIRMED.containsMatchIn(full)) return null
        val action = full.replace("微信支付成功", "支付成功").replace("微信支付", "").replace("支付宝", "")
            .replace(PARTY_OR_LABEL, " ")
            .replace(INCOMING_PAYMENT, "收款")
            .replace(PAYMENT_REFUND, "")
        val income = rule.incomeWords.any { it in action }
        val expense = rule.expenseWords.any { it in action }
        if (income == expense) return null
        val type = if (income) "income" else "expense"

        val number = if (TRADE_LABEL.findAll(full).singleOrNull() != null) {
            TRADE_NUMBER.find(full)?.groupValues?.get(1)?.takeIf { id -> id.any { it.isDigit() } }
        } else null
        // 不把单号写入账单摘要，即使其格式不适合去重。
        val description = full
            .replace(PRIVATE_FIELD, " ")
            .replace(m.value, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(24)
            .ifEmpty { "自动记账" }

        return Parsed(amount, type, description, number?.let { digest(it) })
    }
}
