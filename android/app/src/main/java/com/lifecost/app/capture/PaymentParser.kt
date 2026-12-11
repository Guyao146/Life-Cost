package com.lifecost.app.capture

/**
 * 支付通知解析：从通知文本提取金额与收支方向。
 * 仅做保守解析——拿不准就不返回，绝不猜错（宁漏记不错记）。
 */
object PaymentParser {

    data class Parsed(
        val amount: Double,
        val type: String, // "expense" | "income"
        val description: String,
    )

    // 金额：￥ ¥ RMB 前缀或 xx.xx元 / xx元 结尾
    private val AMOUNT = Regex("""[￥¥]\s*([0-9]+(?:\.[0-9]{1,2})?)|([0-9]+(?:\.[0-9]{1,2})?)\s*元""")

    // 收入信号词（优先判定，避免"收款方"误伤）
    private val INCOME_WORDS = listOf("收款", "入账", "到账", "已收钱", "转账给你", "红包入账", "退回", "退款")
    // 支出信号词
    private val EXPENSE_WORDS = listOf("支付", "付款", "消费", "扣款", "成功付款", "向商家付款")

    /**
     * @param title 通知标题（如"微信支付"）
     * @param text 通知正文
     * @return 解析失败返回 null（静默跳过）
     */
    fun parse(title: String?, text: String?): Parsed? {
        val full = ((title ?: "") + " " + (text ?: "")).trim()
        if (full.length < 4) return null

        // 必须来自支付场景的上下文（防止聊天消息里的金额误入账）
        val fromPaymentContext = listOf("微信支付", "支付宝", "收款码", "付款成功", "支付成功", "账单", "收款")
            .any { full.contains(it) }
        if (!fromPaymentContext) return null

        // 金额：取第一个匹配（通知正文第一个金额通常是交易额）
        val m = AMOUNT.find(full) ?: return null
        val amountStr = m.groupValues[1].ifEmpty { m.groupValues[2] }
        val amount = amountStr.toDoubleOrNull() ?: return null
        if (amount <= 0.0 || amount > 1_000_000.0) return null

        // 方向：先看收入词，再看支出词；两者都不含 → 跳过
        val type = when {
            INCOME_WORDS.any { full.contains(it) } -> "income"
            EXPENSE_WORDS.any { full.contains(it) } -> "expense"
            else -> return null
        }

        // 描述：截掉金额部分后的短描述，便于人工核对
        val description = full
            .replace(m.value, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(24)
            .ifEmpty { "自动记账" }

        return Parsed(amount, type, description)
    }
}
