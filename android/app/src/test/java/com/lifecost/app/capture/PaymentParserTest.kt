package com.lifecost.app.capture

import org.junit.Assert.assertEquals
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
    fun duplicateEventsHaveStableOpaqueIdsIsolatedByOwnerAndEvent() {
        val parsed = PaymentParser.Parsed(28.8, "expense", "午饭")
        val id = parsed.syncId(1L, "source", "event-1", 1234L)
        assertEquals(id, parsed.copy(description = "午饭已支付").syncId(1L, "source", "event-1", 1234L))
        assertNotEquals(id, parsed.syncId(1L, "source", "event-2", 1234L))
        assertNotEquals(id, parsed.syncId(2L, "source", "event-1", 1234L))
        assertNotEquals(id, parsed.syncId(1L, "source", "event-1", 1235L))
    }
}
