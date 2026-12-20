package com.lifecost.app.billimport

import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BillParserTest {
    private val wechatHeader = listOf(
        "\uFEFF交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注",
    )
    private val day = LocalDate.of(2024, 2, 29)

    private fun wechat(
        time: String = "2024-02-29 08:09:10",
        direction: String = "支出",
        status: String = "支付成功",
        amount: String = "¥12.34",
        tradeNo: String = "00123456789012345678901234567890\t",
        category: String = "商户消费",
    ) = listOf(time, category, " 示例店\t", " 早餐 ", direction, amount, "零钱", status, tradeNo, "商户编号", "/")

    private fun parseWechat(vararg rows: List<String>) = BillParser.parse(listOf(wechatHeader, *rows))

    @Test
    fun wechatFindsHeaderAndIgnoresNotesRepeatedHeadersAndTotals() {
        val bill = BillParser.parse(listOf(
            listOf("微信支付账单明细"), listOf("交易时间", "金额(元)"), emptyList(),
            listOf("收入：0笔 0元"), listOf("--------微信支付账单明细列表--------"), wechatHeader,
            wechat(amount = "￥ 1,234.50"), wechatHeader, listOf("", ""), listOf("----------------"),
            listOf("共1笔记录"), listOf("支出：1笔", "1,234.50元"), listOf("注：统计包含退款"),
        ))
        assertEquals(PaymentSource.WECHAT, bill.source)
        assertEquals(listOf(BillEntry(
            day.atTime(8, 9, 10), "expense", 123450L, "示例店", "早餐", "00123456789012345678901234567890", "商户消费",
        )), bill.entries)
        assertTrue(bill.skipped.isEmpty())
    }

    @Test
    fun wechatTransfersRequireAnExplicitDirectionConsistentWithTheStatus() {
        fun transfer(direction: String, status: String) = wechat(direction = direction, status = status, category = "转账")
        val bill = parseWechat(
            transfer("支出", "已转账"), transfer("收入", "已收钱"), transfer("收入", "已存入零钱"), transfer("支出", "对方已收钱"),
            transfer("收入", "对方已收钱"), transfer("支出", "已收钱"), transfer("支出", "待对方收钱"),
            transfer("/", "已转账"), transfer("未知", "支付成功"), transfer("收入", "转账"),
        )
        assertEquals(listOf("expense", "income", "income", "expense"), bill.entries.map { it.type })
        assertEquals(listOf(
            SkipReason.UNKNOWN, SkipReason.UNKNOWN, SkipReason.NOT_COMPLETED,
            SkipReason.NEUTRAL, SkipReason.UNKNOWN, SkipReason.UNKNOWN,
        ), bill.skipped.map { it.reason })
    }

    @Test
    fun refundsAndUnconfirmedTransactionsDoNotBecomeIncomeOrReduceThePayment() {
        val bill = parseWechat(
            wechat(), wechat(status = "支付成功（已部分退款￥2.00）"), wechat(direction = "收入", status = "退款成功"),
            wechat(direction = "收入", status = "已存入零钱", category = "商户消费-退款"),
            wechat(direction = "/", status = "已退回"), wechat(status = "支付失败"), wechat(status = "交易关闭"),
            wechat(status = "支付中"), wechat(status = ""), wechat(status = "疑似支付成功"),
        )
        assertEquals(1234L, bill.entries.single().cents)
        assertEquals(List(4) { SkipReason.REFUND } + List(3) { SkipReason.NOT_COMPLETED } + List(2) { SkipReason.UNKNOWN },
            bill.skipped.map { it.reason })
        assertTrue(bill.skipped.all { it.date == day })
    }

    @Test
    fun newAlipayUsesNamedColumnsAndTreatsPlaceholdersAndMissingIdsAsEmpty() {
        val header = listOf(
            "交易时间", "交易分类", "交易对方", "对方账号", "商品说明", " 收 ／ 支 ", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号", "备注",
        )
        fun row(direction: String, status: String, product: String, id: String) =
            listOf("2024/2/29 7:08:09", "餐饮美食", " / ", "账号", product, direction, "8.5", "余额", status, id, "不可替代交易号", "")
        val bill = BillParser.parse(listOf(
            listOf("支付宝交易明细下载"), header,
            row("支出", "交易成功", " 面包 ", "ALI_0001-A"), row("收入", "支付成功", "--", "/"),
            row("不计收支", "交易成功", "转账", ""), row("收入", "交易成功", "退款-面包", ""),
            row("支出", "交易关闭", "面包", ""), row("支出", "等待付款", "面包", ""), row("收入", "已转账", "转账", ""),
        ))
        assertEquals(PaymentSource.ALIPAY, bill.source)
        assertEquals(listOf(
            BillEntry(day.atTime(7, 8, 9), "expense", 850L, "", "面包", "ALI_0001-A", "餐饮美食"),
            BillEntry(day.atTime(7, 8, 9), "income", 850L, "", "", null, "餐饮美食"),
        ), bill.entries)
        assertEquals(listOf(SkipReason.NEUTRAL, SkipReason.REFUND, SkipReason.NOT_COMPLETED, SkipReason.NOT_COMPLETED,
            SkipReason.UNKNOWN), bill.skipped.map { it.reason })
    }

    @Test
    fun oldAlipayPrefersActualPaymentDayAndChecksSeparateRefundColumns() {
        val header = listOf(
            "交易号\t", "商家订单号", "交易创建时间", "付款时间", "最近修改时间", "交易来源地", "类型", "交易对方", "商品名称",
            "金额（元）", "收/支", "交易状态", "服务费（元）", "成功退款（元）", "备注", "资金状态",
        )
        fun row(paid: String, refund: String = "0.00", funds: String = "已支出") = listOf(
            "\t00009", "其他编号", "2024-02-28 23:59:59", paid, "2024-03-01", "", "即时到账交易", "茶店", "茶叶",
            "5.60", "支出", "交易成功", "0.00", refund, "", funds,
        )
        val bill = BillParser.parse(listOf(
            header, row("2024-02-29 00:00:01"), row(""), row("2024-02-29", "0.01"), row("2024-02-29", funds = "已退款"),
            row("2024-02-30"), row("2024-02-29", "异常"), listOf("共6笔记录"), listOf("已支出：6笔"),
        ))
        assertEquals(PaymentSource.ALIPAY, bill.source)
        assertEquals(BillEntry(day.atTime(0, 0, 1), "expense", 560L, "茶店", "茶叶", "00009", "即时到账交易"), bill.entries.first())
        assertEquals(day.minusDays(1).atTime(23, 59, 59), bill.entries.last().time)
        assertEquals(2, bill.entries.size)
        assertEquals(listOf(
            SkippedBill(day, SkipReason.REFUND), SkippedBill(day, SkipReason.REFUND),
            SkippedBill(null, SkipReason.INVALID), SkippedBill(day, SkipReason.INVALID),
        ), bill.skipped)
    }

    @Test
    fun excelSerialsUseThe1900CalendarAndRoundFractionalDaysToSeconds() {
        val bill = parseWechat(
            wechat("45351"), wechat("45351.5"), wechat("45351.50001157407"), wechat("59"), wechat("61"),
            wechat("60.5"), wechat("0"), wechat("2958466"), wechat("20240229"),
        )
        assertEquals(listOf(
            day.atStartOfDay(), day.atTime(12, 0), day.atTime(12, 0, 1),
            LocalDateTime.of(1900, 2, 28, 0, 0), LocalDateTime.of(1900, 3, 1, 0, 0),
        ), bill.entries.map { it.time })
        assertEquals(List(4) { SkippedBill(null, SkipReason.INVALID) }, bill.skipped)
    }

    @Test
    fun invalidCalendarDatesTimesAndTrailingTextAreNotNormalized() {
        val bad = listOf("2023-02-29", "2024/04/31", "2024-00-10", "2024-02-29 24:00:00", "2024-02-29 01:02:60",
            "2024-02-29 08:30", "2024-02-29尾注", "0000-01-01", "", "4.5351E4")
        val bill = BillParser.parse(listOf(wechatHeader, wechat("2024-02-29"), wechat("2024/02/29")) + bad.map { wechat(it) })
        assertEquals(List(2) { day.atStartOfDay() }, bill.entries.map { it.time })
        assertEquals(List(bad.size) { SkippedBill(null, SkipReason.INVALID) }, bill.skipped)
    }

    @Test
    fun amountsMustBePositiveWholeCentsWithValidGroupingAndNoOverflow() {
        val valid = listOf("0.01", "1", "¥1,234,567.8", "￥12.30元", "999999.99")
        val bad = listOf("0", "-1", "0.001", "12,34.50", "1,2345", "1.2.3", "￥", "1e2", "NaN", "5元起", "92233720368547758.07", "92233720368547758.08", "")
        val bill = BillParser.parse(listOf(wechatHeader) + (valid + bad).map { wechat(amount = it) })
        assertEquals(listOf(1L, 100L, 123456780L, 1230L, 99999999L), bill.entries.map { it.cents })
        assertEquals(List(bad.size) { SkippedBill(day, SkipReason.INVALID) }, bill.skipped)
    }

    @Test
    fun tradeNumbersRemainTextAndOnlyNumericExponentFormsAreRejected() {
        val bill = parseWechat(
            wechat(tradeNo = "'000012340000"), wechat(tradeNo = "=\"00000001234567890123456789\""),
            wechat(tradeNo = "ORDER-01E22"), wechat(tradeNo = "ELECTRONIC"), wechat(tradeNo = ""),
            wechat(tradeNo = "4.2000123456789E+27\t"), wechat(tradeNo = "12e20"), wechat(tradeNo = "=\"1.01E+19\""),
        )
        assertEquals(listOf("000012340000", "00000001234567890123456789", "ORDER-01E22", "ELECTRONIC", null),
            bill.entries.map { it.tradeNo })
        assertEquals(List(3) { SkippedBill(day, SkipReason.INVALID) }, bill.skipped)
    }

    @Test
    fun unknownOrIncompleteHeadersGiveAGenericChineseErrorWithoutInput() {
        for (rows in listOf(emptyList(), listOf(listOf("私密凭据")), listOf(listOf("交易时间", "收/支", "金额", "交易单号")))) {
            val failure = assertThrows(IllegalArgumentException::class.java) { BillParser.parse(rows) }
            assertTrue(failure.message.orEmpty().contains("账单"))
            assertFalse(failure.message.orEmpty().contains("私密凭据"))
        }
    }
}
