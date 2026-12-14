package com.lifecost.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PaymentParserTest {
    @Test
    fun supportsGroupedAmountsAndRefunds() {
        val payment = PaymentParser.parse("com.tencent.mm", "微信支付", "付款成功 ¥1,200.50")
        assertEquals(1200.50, payment?.amount)
        assertEquals("expense", payment?.type)
        val refund = PaymentParser.parse("com.eg.android.AlipayGphone", "支付宝", "退款到账 9.80元")
        assertEquals(9.80, refund?.amount)
        assertEquals("income", refund?.type)
    }

    @Test
    fun skipsUnconfirmedOrUnrelatedAmounts() {
        for (text in listOf("订单待支付 200元", "支付失败 ¥40", "体验新功能 20元", "付款验证码 123456 金额 10元",
            "退款申请 15.00元", "退款失败 12元", "付款处理中 23元", "余额 300元，付款 15元")) {
            assertNull(PaymentParser.parse("com.tencent.mm", "微信支付", text))
        }
        assertNull(PaymentParser.parse("other.app", "微信支付", "支付成功 12.30元"))
    }

    @Test
    fun payeeLabelsDoNotTurnPaymentsIntoIncome() {
        for (text in listOf("付款成功38元 收款方：示例店", "向对方付款 38元", "你已向收款人付款 ¥38",
            "向示例店支付38元", "已支付38元 收款账户：示例", "向收款码付款38元")) {
            assertEquals(text, "expense", PaymentParser.parse("com.tencent.mm", "微信支付", text)?.type)
        }
        assertEquals("expense", PaymentParser.parse("com.eg.android.AlipayGphone", "支付宝", "支付成功38元 收款人：示例")?.type)
        assertEquals("expense", PaymentParser.parse("com.icbc", "账户动账", "快捷支付支出38元 收款方：示例")?.type)
    }

    @Test
    fun actualReceiptsAndRefundsAreIncome() {
        for (text in listOf("收款成功38元 付款方：示例", "收款到账 38元", "已收款38元", "对方向你付款38元",
            "收到对方付款38元", "转账给你 38元", "退款成功38元", "支付退款已到账 38元", "已退回38元")) {
            assertEquals(text, "income", PaymentParser.parse("com.tencent.mm", "微信支付", text)?.type)
        }
        assertEquals("income", PaymentParser.parse("com.icbc", "账户动账", "消费退款入账38元")?.type)
        assertEquals("income", PaymentParser.parse("com.sankuai.meituan", "美团订单", "退款到账38元")?.type)
    }

    @Test
    fun labelsPendingActionsAndConflictingDirectionsAreNotEvidence() {
        for (text in listOf("收款方：示例 38元", "收款码 38元", "付款方式 38元", "付款方 38元", "支付金额38元",
            "向对方请求付款38元", "请向对方付款38元", "对方已收款38元", "付款成功 收款成功38元",
            "付款成功 退款到账38元", "退款待到账38元", "退款处理中38元", "收款未到账38元")) {
            assertNull(text, PaymentParser.parse("com.tencent.mm", "微信支付", text))
        }
        assertNull(PaymentParser.parse("com.unionpay", "云闪付", "交易成功 38元"))
    }

    @Test
    fun onlyAnExplicitCompleteTradeNumberLinksDifferentEvents() {
        val number = "TX202612140001"
        fun payment(extra: String) = requireNotNull(PaymentParser.parse("com.tencent.mm", "微信支付", "付款成功38元 $extra"))
        val first = payment("交易单号：$number")
        val second = requireNotNull(PaymentParser.parse("com.icbc", "账户动账", "支出38.00元，交易单号: $number"))
        val id = first.syncId(1L, "com.tencent.mm", "one", 10L)
        assertEquals(id, second.syncId(1L, "com.icbc", "two", 20L))
        assertNotEquals(id, second.syncId(2L, "com.icbc", "two", 20L))
        assertNotEquals(id, second.copy(type = "income").syncId(1L, "com.icbc", "two", 20L))
        assertNotEquals(id, second.copy(amount = 39.0).syncId(1L, "com.icbc", "two", 20L))
        assertNotEquals(id, payment("交易单号：TX202612140002").syncId(1L, "com.tencent.mm", "one", 10L))
        for (extra in listOf("", "收款方：示例店", "商户订单号：$number", "原交易单号：$number", "交易单号：1234",
            "交易单号：${number}***", "交易单号：${number}…", "交易单号：$number 交易单号：TX202612140002")) {
            val parsed = payment(extra)
            assertNotEquals(extra, parsed.syncId(1L, "com.tencent.mm", "one", 10L), parsed.syncId(1L, "com.icbc", "two", 10L))
        }
    }

    @Test
    fun hidesReferencesAndDoesNotMergeTruncatedOrUnclearNumbers() {
        val number = "TX202612140001"
        for (field in listOf("交易单号：$number", "交易流水号：$number", "原交易号：$number", "商户订单号：$number")) {
            val result = requireNotNull(PaymentParser.parse("com.tencent.mm", "微信支付", "付款成功38元 $field"))
            assertFalse(field, result.description.contains("TX2026"))
            assertFalse(field, result.syncId(1, "app", "event", 1).contains(number))
        }
        for (extra in listOf("$number-1", "$number 1234", "$number...", "ABCDEFGHIJKLM", "$number，原交易号：$number")) {
            val result = requireNotNull(PaymentParser.parse("com.tencent.mm", "微信支付", "付款成功38元 交易号：$extra"))
            assertNotEquals(extra, result.syncId(1, "app1", "event", 1), result.syncId(1, "app2", "event", 1))
        }
    }

    @Test
    fun duplicateEventsHaveStableOpaqueIdsIsolatedByOwnerAndEvent() {
        val parsed = PaymentParser.Parsed(28.8, "expense", "午饭")
        val id = parsed.syncId(1L, "source", "event-1", 1234L)
        assertEquals(id, parsed.copy(description = "午饭已支付").syncId(1L, "source", "event-1", 1234L))
        assertNotEquals(id, parsed.syncId(1L, "source", "event-2", 1234L))
        assertNotEquals(id, parsed.syncId(2L, "source", "event-1", 1234L))
        assertNotEquals(id, parsed.syncId(1L, "source", "event-1", 1235L))
    }
}
