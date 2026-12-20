package com.lifecost.app.billimport

import java.time.LocalDate
import java.time.LocalDateTime

internal enum class PaymentSource(val groupId: String, val label: String) {
    WECHAT("wechat", "微信支付"), ALIPAY("alipay", "支付宝"),
}

internal data class BillEntry(
    val time: LocalDateTime,
    val type: String,
    val cents: Long,
    val merchant: String,
    val product: String,
    val tradeNo: String?,
    val category: String = "",
)

internal enum class SkipReason(val label: String) {
    INVALID("格式或金额异常"), NOT_COMPLETED("未完成"), NEUTRAL("不计收支"),
    REFUND("退款相关"), UNKNOWN("状态待核对"),
}

internal data class SkippedBill(val date: LocalDate?, val reason: SkipReason)

internal data class ParsedBill(
    val source: PaymentSource,
    val entries: List<BillEntry>,
    val skipped: List<SkippedBill>,
)
