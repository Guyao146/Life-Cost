package com.lifecost.app.billimport

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

/** 输入是已经分列的原始文本。只认明确的收支方向和完成状态，不从商品名猜测资金流向。 */
internal object BillParser {
    private val placeholders = setOf("/", "／", "-", "--", "—", "无", "暂无", "无商品说明", "N/A", "null")
    private val neutral = setOf("/", "／", "-", "--", "中性", "中性交易", "不计收支", "不计入收支", "不计收/支")
    private val incomplete = Regex("失败|关闭|取消|撤销|超时|过期|拒绝|未完成|未支付|未付款|未收款|待|中$")
    private val refund = Regex("退款|退回|退还|已退|部分退|冲正")
    private val refundProduct = Regex("^(?:部分退款|退款|退回)(?:$|[-—:：\\s])")
    private val summary = Regex("^(?:[-=]{3,}|共计?\\s*\\d+\\s*笔|合计|总计|统计|汇总|说明|注[：:]|(?:已?[收支]入?|已?支出|不计收支|中性交易)[：:])")
    private val wechatPayments = setOf("支付成功", "付款成功", "已支付", "已转账", "对方已收钱", "对方已收款")
    private val wechatReceipts = setOf("收款成功", "已收钱", "已收款", "已存入零钱", "已到账")
    private val alipaySuccess = setOf("交易成功", "支付成功", "交易完成", "转账成功")
    private val scientific = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)[eE][+-]?\d+""")
    private val money = Regex("""(?:[¥￥]\s*)?(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?(?:\s*元)?""")
    private val serial = Regex("""\d{1,7}(?:\.\d{1,20})?""")
    private val excelEpoch = LocalDate.of(1899, 12, 30)
    private val textTime = DateTimeFormatter.ofPattern("uuuu-MM-dd[ HH:mm:ss]", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val slashTime = DateTimeFormatter.ofPattern("uuuu/M/d[ H:mm:ss]", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    fun parse(rows: List<List<String>>): ParsedBill {
        val iterator = rows.iterator()
        val header = findHeader(iterator)
        val entries = mutableListOf<BillEntry>()
        val skipped = mutableListOf<SkippedBill>()
        for (row in iterator) {
            val direction = row.cell(header.direction)
            val status = row.cell(header.status)
            val amount = row.cell(header.amount)
            val rawTime = header.times.firstNotNullOfOrNull { row.cell(it).content().ifEmpty { null } }.orEmpty()
            val time = parseTime(rawTime)
            if (time == null) {
                // 说明、分隔行、分页重复表头和统计不算交易。保留有交易字段的坏日期行。
                if (direction.isEmpty() && status.isEmpty() && amount.isEmpty() && rawTime.firstOrNull()?.isDigit() != true) continue
                if (direction in directionLabels && status in statusLabels) continue
                if (row.firstOrNull { it.isNotBlank() }?.clean()?.let { summary.containsMatchIn(it) } == true) continue
                skipped += SkippedBill(null, SkipReason.INVALID)
                continue
            }

            val category = row.cell(header.category).content()
            val product = row.cell(header.product).content()
            val reason = header.skipReason(row, direction, status, category, product)
            val cents = parseCents(amount)
            // 单号可能超过 Long，保留全部数字和前导零。不能从科学计数法恢复原始标识。
            val tradeNo = row.cell(header.tradeNo).removeSurrounding("=\"", "\"").removePrefix("'")
                .clean().content().ifEmpty { null }
            when {
                reason != null -> skipped += SkippedBill(time.toLocalDate(), reason)
                cents == null || cents == 0L || (tradeNo != null && scientific.matches(tradeNo)) ->
                    skipped += SkippedBill(time.toLocalDate(), SkipReason.INVALID)
                else -> entries += BillEntry(
                    time = time,
                    type = if (direction == "支出") "expense" else "income",
                    cents = cents,
                    merchant = row.cell(header.merchant).content(),
                    product = product,
                    tradeNo = tradeNo,
                    category = category,
                )
            }
        }
        return ParsedBill(header.source, entries, skipped)
    }

    private val directionLabels = setOf("收/支", "收支", "收支类型")
    private val statusLabels = setOf("当前状态", "交易状态", "状态")

    private class Header(
        val source: PaymentSource,
        val times: List<Int>,
        val direction: Int,
        val amount: Int,
        val status: Int,
        val category: Int,
        val merchant: Int,
        val product: Int,
        val tradeNo: Int,
        val refunded: Int,
        val funds: Int,
    )

    private fun findHeader(rows: Iterator<List<String>>): Header {
        var title: PaymentSource? = null
        for (row in rows) {
            val names = row.map { cell ->
                cell.clean().filterNot { it.isWhitespace() }.replace('（', '(').replace('）', ')').replace('／', '/')
            }
            val first = names.firstOrNull { it.isNotEmpty() } ?: continue
            if (first.contains("微信支付")) title = PaymentSource.WECHAT
            if (first.contains("支付宝")) title = PaymentSource.ALIPAY
            val direction = names.indexOfFirst { it in directionLabels }
            val status = names.indexOfFirst { it in statusLabels }
            if (direction < 0 || status < 0) continue
            fun column(vararg labels: String) = labels.firstNotNullOfOrNull { label ->
                names.indexOf(label).takeIf { it >= 0 }
            } ?: -1

            // 旧版支付宝可跨日付款，只有付款时间缺失时才使用创建时间。
            val times = listOf("付款时间", "交易时间", "交易创建时间").map { names.indexOf(it) }.filter { it >= 0 }
            val amount = column("金额(元)", "金额", "交易金额(元)", "交易金额")
            if (times.isEmpty() || amount < 0) continue
            val source = when {
                column("交易分类", "收/付款方式", "交易创建时间", "交易订单号", "商家订单号") >= 0 -> PaymentSource.ALIPAY
                column("当前状态", "商户单号", "交易单号") >= 0 -> PaymentSource.WECHAT
                column("交易号", "商品说明", "商品名称", "付款时间") >= 0 -> PaymentSource.ALIPAY
                title != null -> title
                column("交易类型", "商品") >= 0 -> PaymentSource.WECHAT
                else -> continue
            }
            return Header(
                source = source,
                times = times,
                direction = direction,
                amount = amount,
                status = status,
                category = column("交易分类", "交易类型", "类型"),
                merchant = column("交易对方", "对方名称", "商家名称", "商户名称"),
                product = column("商品说明", "商品名称", "商品"),
                tradeNo = column("交易订单号", "交易单号", "交易号"),
                refunded = column("成功退款(元)", "退款金额(元)", "成功退款", "退款金额"),
                funds = column("资金状态"),
            )
        }
        throw IllegalArgumentException("未识别到微信支付或支付宝账单表头，请使用原始账单文件")
    }

    private fun Header.skipReason(
        row: List<String>, direction: String, status: String, category: String, product: String,
    ): SkipReason? {
        // 部分退款时原交易仍可显示“交易成功”。退款行和原交易都只提示复核，不抵扣。
        if (refund.containsMatchIn(status) || refund.containsMatchIn(category) ||
            refund.containsMatchIn(row.cell(funds)) || refundProduct.containsMatchIn(product)) return SkipReason.REFUND
        val returned = row.cell(refunded).content()
        if (returned.isNotEmpty()) {
            val amount = parseCents(returned) ?: return SkipReason.INVALID
            if (amount > 0) return SkipReason.REFUND
        }
        if (incomplete.containsMatchIn(status)) return SkipReason.NOT_COMPLETED
        if (direction in neutral) return SkipReason.NEUTRAL
        if (direction != "支出" && direction != "收入") return SkipReason.UNKNOWN
        // 个人转账中“对方已收钱”和“已收钱”方向相反，待收款或方向冲突时不猜。
        val completed = when (source) {
            PaymentSource.WECHAT -> status == "交易成功" || status == "转账成功" ||
                if (direction == "支出") status in wechatPayments else status in wechatReceipts
            PaymentSource.ALIPAY -> status in alipaySuccess ||
                if (direction == "支出") status == "付款成功" else status == "收款成功"
        }
        return if (completed) null else SkipReason.UNKNOWN
    }

    private fun parseCents(value: String): Long? {
        val parts = money.matchEntire(value)?.groupValues ?: return null
        val cents = (parts[1].replace(",", "") + parts[2].padEnd(2, '0')).toLongOrNull() ?: return null
        // 和手工记账、云端校验保持一致，不能往待同步队列写入会丢分的金额。
        val amount = cents / 100.0
        return cents.takeIf { it <= 9_007_199_254_740_991L && Math.round(amount * 100) == it &&
            BigDecimal.valueOf(amount).compareTo(BigDecimal.valueOf(it, 2)) == 0 }
    }

    private fun parseTime(value: String): LocalDateTime? {
        if (serial.matches(value)) {
            // Excel 的 1900 日期系统虚构了第 60 天（1900-02-29）。小数部分按秒四舍五入。
            val number = BigDecimal(value)
            val day = number.toLong()
            if (day !in 1L..2958465L || day == 60L) return null
            val seconds = number.remainder(BigDecimal.ONE).multiply(BigDecimal.valueOf(86400))
                .setScale(0, RoundingMode.HALF_UP).toLong()
            return excelEpoch.plusDays(if (day < 60) day + 1 else day).atStartOfDay().plusSeconds(seconds)
                .takeIf { it.year <= 9999 }
        }
        return try {
            val parsed = (if ('/' in value) slashTime else textTime).parse(value)
            val day = LocalDate.from(parsed)
            if (day.year !in 1..9999) return null
            if (parsed.isSupported(ChronoField.HOUR_OF_DAY)) LocalDateTime.from(parsed) else day.atStartOfDay()
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun String.clean() = trim { it.isWhitespace() || it == '\uFEFF' || it == '\u200B' }
    private fun String.content() = if (this in placeholders) "" else this
    private fun List<String>.cell(index: Int) = getOrNull(index)?.clean().orEmpty()
}
