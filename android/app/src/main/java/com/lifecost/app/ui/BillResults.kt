package com.lifecost.app.ui

import com.lifecost.app.data.SummaryRow
import com.lifecost.app.data.TxWithInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.io.Writer
import java.time.LocalDate
import java.util.Locale

internal data class BillFilter(
    val month: String,
    val accountId: Int = 0,
    val type: String? = null,
    val keyword: String = "",
) {
    val hasFilters get() = accountId != 0 || type != null || keyword.isNotBlank()
}

internal class BillResults(val filter: BillFilter, transactions: List<TxWithInfo>) {
    val rows = transactions.searchBills(filter.keyword)
    val summary = SummaryRow(
        income = rows.totalFor("income"),
        expense = rows.totalFor("expense"),
        count = rows.size,
    )
}

private fun List<TxWithInfo>.totalFor(type: String): Double =
    sumOf { if (it.type == type) Math.round(it.amount * 100) else 0L } / 100.0

private fun List<TxWithInfo>.searchBills(input: String): List<TxWithInfo> {
    val keyword = input.trim()
    if (keyword.isEmpty()) return this
    return filter { bill ->
        bill.description.contains(keyword, ignoreCase = true) ||
            bill.categoryName.orEmpty().contains(keyword, ignoreCase = true) ||
            bill.accountName.orEmpty().contains(keyword, ignoreCase = true) ||
            bill.date.contains(keyword) || decimalText(bill.amount).contains(keyword)
    }
}

private fun csvText(value: String): String {
    val first = value.firstOrNull {
        !it.isWhitespace() && !it.isISOControl() && it.category != CharCategory.FORMAT
    }
    val unsafe = (first != null && first in "=+-@＝＋－＠") ||
        value.startsWith('\t') || value.startsWith('\r') || value.startsWith('\n')
    val escaped = value.replace("\"", "\"\"")
    return if (unsafe) "\"'$escaped\"" else "\"$escaped\""
}

internal fun writeBillsCsv(writer: Writer, bills: List<TxWithInfo>) {
    writer.write("\uFEFF日期,类型,金额（元）,分类,账户,备注,同步状态\r\n")
    for (bill in bills) {
        val fields = listOf(
            csvText(bill.date),
            if (bill.type == "income") "收入" else "支出",
            String.format(Locale.ROOT, "%.2f", bill.amount),
            csvText(bill.categoryName?.takeIf { it.isNotBlank() } ?: "未分类"),
            csvText(bill.accountName?.takeIf { it.isNotBlank() } ?: "未知账户"),
            csvText(bill.description),
            if (bill.pendingSync != 0) "未同步" else "已同步",
        )
        writer.write(fields.joinToString(","))
        writer.write("\r\n")
    }
}

internal class BillExport(
    private val scope: CoroutineScope,
    private val loadAll: suspend () -> List<TxWithInfo>,
    private val onMessage: (String) -> Unit,
) {
    val busy = MutableStateFlow(false)
    val fileName = MutableStateFlow<String?>(null)
    private var destination: CompletableDeferred<(() -> OutputStream?)?>? = null

    fun current(results: BillResults) = prepare("LifeCost-${results.filter.month}-当前结果.csv") { results.rows }

    fun all() = prepare("LifeCost-全部账单-${LocalDate.now()}.csv", loadAll)

    private fun prepare(name: String, load: suspend () -> List<TxWithInfo>) {
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                val rows = load()
                if (rows.isEmpty()) {
                    onMessage("没有可导出的账单")
                    return@launch
                }
                val selection = CompletableDeferred<(() -> OutputStream?)?>()
                destination = selection
                fileName.value = name
                val openFile = selection.await() ?: return@launch
                withContext(Dispatchers.IO) {
                    checkNotNull(openFile()).bufferedWriter(Charsets.UTF_8).use { writeBillsCsv(it, rows) }
                }
                onMessage("已导出 ${rows.size} 笔账单")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                onMessage(if (destination == null) "读取账单失败，请重试" else "写入 CSV 失败，请重新选择保存位置")
            } finally {
                destination = null
                fileName.value = null
                busy.value = false
            }
        }
    }

    fun chooseFile(launch: (String) -> Unit) {
        val name = fileName.value ?: return
        fileName.value = null
        try {
            launch(name)
        } catch (_: Exception) {
            finish(null)
            onMessage("无法打开系统文件选择器，请重试")
        }
    }

    fun finish(openFile: (() -> OutputStream?)?) {
        destination?.complete(openFile)
    }
}
