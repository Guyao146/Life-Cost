package com.lifecost.app.ui

import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemWithInfo
import com.lifecost.app.data.SummaryRow
import com.lifecost.app.data.TxWithInfo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.StringWriter

internal val sampleBill = TxWithInfo(
    localId = 17, id = 42, syncId = "private-bill-id", accountId = 8, categoryId = 3,
    type = "expense", amount = 1234.5, description = "Coffee", date = "2024-02-29",
    createdAt = "", updatedAt = "", isDeleted = 0, pendingSync = 1,
    categoryName = "餐饮", categoryColor = null, accountName = "零钱",
)

internal val sampleItem = ItemWithInfo(
    localId = 11, id = 0, syncId = "milk", categoryId = -2, name = "牛奶", quantity = 0.125,
    unit = "升", location = "冰箱", expireDate = "2026-12-20", threshold = 0.5, note = "已开封",
    createdAt = "", updatedAt = "", isDeleted = 0, pendingSync = 1,
    categoryName = "食品", categoryIcon = null, categoryColor = null,
)

internal val sampleAccounts = listOf(AccountEntity(id = 8, name = "零钱", createdAt = "", updatedAt = "", syncId = "wallet"))
internal val sampleCategories = listOf(
    CategoryEntity(3, "餐饮", "expense", createdAt = "", updatedAt = "", syncId = "food"),
    CategoryEntity(4, "奖金", "income", createdAt = "", updatedAt = "", syncId = "bonus"),
)
internal val sampleItemCategories = listOf(ItemCategoryEntity(-2, "食品", createdAt = "", updatedAt = "", syncId = "grocery"))

class LedgerUiTest {
    @Test
    fun moneyRequiresExactPositiveCents() {
        assertEquals(0.01, parseAmount("0.01"))
        assertEquals(0.29, parseAmount(" 0.29 "))
        assertEquals(1234.5, parseAmount("1234.50"))
        listOf("", " ", "0", "-1", ".5", "1.", "1.005", "NaN", "Infinity", "1e2", "1,000", "1f",
            "90071992547409.92", "9".repeat(400)).forEach { assertNull(it, parseAmount(it)) }
    }

    @Test
    fun calendarInputRejectsImpossibleOrNonCanonicalDates() {
        assertEquals("2024-02-29", parseMonth("2024-02")?.atEndOfMonth()?.toString())
        assertEquals("2024-02-29", parseDay(" 2024-02-29 ")?.toString())
        listOf("2023-02-29", "2024-04-31", "2024-2-01", "0000-01-01", "+10000-01-01", "").forEach {
            assertNull(it, parseDay(it))
        }
        listOf("2024-13", "2024-00", "2024-1", "0000-12").forEach { assertNull(it, parseMonth(it)) }
    }

    @Test
    fun editingPreservesLocalIdAndCopyingOnlyChangesIdentityAndDate() {
        val accounts = sampleAccounts
        val categories = sampleCategories
        val edit = sampleBill.toBillDraft()
        val copy = sampleBill.toBillDraft(copyDate = "2026-12-12")
        assertEquals(17L, edit.localId)
        assertEquals("2024-02-29", edit.date)
        assertEquals("1234.5", edit.amount)
        assertEquals(edit.copy(localId = null, isCopy = true, date = "2026-12-12"), copy)
        assertNull(copy.error(accounts, categories))
        assertNotNull(edit.copy(type = "income").error(accounts, categories))
        assertNull(edit.copy(type = "income", categoryId = 4).error(accounts, categories))
        assertNotNull(edit.copy(accountId = 99).error(accounts, categories))
        assertNotNull(edit.copy(date = "2025-02-29").error(accounts, categories))
        assertNotNull(edit.copy(amount = "0").error(accounts, categories))
        assertNotNull(edit.error(emptyList(), categories))
        assertNotNull(edit.error(accounts, emptyList()))
    }

    @Test
    fun searchAndSummaryUseTheSameVisibleRows() {
        val income = sampleBill.copy(localId = 18, categoryName = null, accountName = null,
            type = "income", amount = 20.0, description = "奖金", date = "2024-02-28")
        val rows = listOf(sampleBill, income)
        fun results(keyword: String) = BillResults(BillFilter("2024-02", keyword = keyword), rows)
        for (keyword in listOf("  cOFfEe ", "饮", "零钱", "02-29", "1234.5")) {
            assertEquals(listOf(sampleBill), results(keyword).rows)
            assertEquals(SummaryRow(0.0, 1234.5, 1), results(keyword).summary)
        }
        assertEquals(SummaryRow(20.0, 1234.5, 2), results("  ").summary)
        assertFalse(results("  ").filter.hasFilters)
        assertEquals(SummaryRow(0.0, 0.0, 0), results("不存在").summary)
        assertTrue(BillFilter("2024-02", type = "expense").hasFilters)
        assertTrue(BillFilter("2024-02", accountId = -1).hasFilters)
    }

    @Test
    fun csvIsReadableAndPreservesQuotesLinesAndSyncState() {
        val writer = StringWriter()
        writeBillsCsv(writer, listOf(
            sampleBill.copy(description = "双份,\"咖啡\"\r\n第二行"),
            sampleBill.copy(type = "income", amount = 2.0, categoryName = null, accountName = null, pendingSync = 0),
        ))
        assertEquals(
            "\uFEFF日期,类型,金额（元）,分类,账户,备注,同步状态\r\n" +
                "\"2024-02-29\",支出,1234.50,\"餐饮\",\"零钱\",\"双份,\"\"咖啡\"\"\r\n第二行\",未同步\r\n" +
                "\"2024-02-29\",收入,2.00,\"未分类\",\"未知账户\",\"Coffee\",已同步\r\n",
            writer.toString(),
        )
    }

    @Test
    fun csvNeutralizesSpreadsheetFormulasInAllTextColumns() {
        for (dangerous in listOf("=1+1", " +10", "-2", "@SUM(A1)", "\tdata", "\r=3", "\n-1", "\uFEFF =2", "　＋5")) {
            val writer = StringWriter()
            writeBillsCsv(writer, listOf(sampleBill.copy(
                date = dangerous, categoryName = dangerous, accountName = dangerous, description = dangerous,
            )))
            assertEquals(dangerous, 4, writer.toString().split("\"'$dangerous\"").size - 1)
        }
    }

    @Test
    fun exportKeepsScopesSeparateAndHandlesOnlyOneSelection() = runBlocking {
        withTimeout(5000) {
            var allRequests = 0
            val messages = mutableListOf<String>()
            val other = sampleBill.copy(localId = 20, date = "2025-06-30", description = "Taxi", pendingSync = 0)
            val export = BillExport(this, loadAll = {
                allRequests++
                listOf(other, sampleBill)
            }, onMessage = { messages.add(it) })
            val current = BillResults(BillFilter("2024-02", keyword = "coffee"), listOf(sampleBill))
            val names = mutableListOf<String>()
            val filtered = ByteArrayOutputStream()
            export.current(current)
            export.all()
            export.fileName.first { it != null }
            export.chooseFile { names.add(it) }
            export.chooseFile { names.add(it) }
            export.finish { filtered }
            export.finish { error("文件回调只能处理一次") }
            export.busy.first { !it }
            assertEquals(0, allRequests)
            assertEquals(listOf("LifeCost-2024-02-当前结果.csv"), names)
            assertTrue(filtered.toString("UTF-8").startsWith("\uFEFF日期"))
            assertTrue(filtered.toString("UTF-8").contains("Coffee"))
            assertFalse(filtered.toString("UTF-8").contains("Taxi"))

            val all = ByteArrayOutputStream()
            export.all()
            export.fileName.first { it != null }
            export.chooseFile { names.add(it) }
            export.finish { all }
            export.busy.first { !it }
            assertEquals(1, allRequests)
            assertTrue(all.toString("UTF-8").contains("Taxi"))
            assertTrue(all.toString("UTF-8").contains("Coffee"))
            assertEquals(listOf("已导出 1 笔账单", "已导出 2 笔账单"), messages)
        }
    }

    @Test
    fun emptyCancelledAndFailedExportsAllowRetry() = runBlocking {
        withTimeout(5000) {
            val messages = mutableListOf<String>()
            val export = BillExport(this, loadAll = { listOf(sampleBill) }, onMessage = { messages.add(it) })
            export.current(BillResults(BillFilter("2024-02", keyword = "unknown"), listOf(sampleBill)))
            export.busy.first { !it }
            assertNull(export.fileName.value)
            assertEquals(listOf("没有可导出的账单"), messages)
            export.all()
            export.fileName.first { it != null }
            export.chooseFile { export.finish(null) }
            export.busy.first { !it }
            assertEquals(1, messages.size)
            export.all()
            export.fileName.first { it != null }
            export.chooseFile { throw IllegalStateException() }
            export.busy.first { !it }
            assertTrue(messages.last().contains("文件选择器"))
            export.all()
            export.fileName.first { it != null }
            export.chooseFile { export.finish { null } }
            export.busy.first { !it }
            assertTrue(messages.last().contains("写入 CSV 失败"))
        }
    }

    @Test
    fun itemEditsPreservePrecisionAndHistoryUsesTheRightParent() {
        val itemCategories = sampleItemCategories
        val edit = sampleItem.toItemDraft()
        assertEquals(ItemDraft(11, -2, "牛奶", "0.125", "升", "冰箱", "2026-12-20", "0.5", "已开封"), edit)
        assertNull(edit.error(itemCategories))
        assertEquals(-11, sampleItem.historyItemId)
        assertEquals(87, sampleItem.copy(id = 87).historyItemId)
        assertEquals("0.000001", decimalText(0.000001))
        assertEquals(0.0, edit.copy(threshold = " ").thresholdValue)
        assertNull(edit.copy(expireDate = "", quantity = "0").error(itemCategories))
        assertNotNull(edit.copy(expireDate = "2026-11-31").error(itemCategories))
        assertNotNull(edit.copy(name = "   ").error(itemCategories))
        assertNotNull(edit.copy(categoryId = 99).error(itemCategories))
        assertNotNull(edit.error(emptyList()))
    }

    @Test
    fun itemAndCheckQuantitiesRejectNonDecimalAndOutOfRangeInput() {
        val itemCategories = sampleItemCategories
        assertNull(parseQuantity(" "))
        assertEquals(0.0, parseQuantity("0.00"))
        assertEquals(2.125, parseQuantity("2.125"))
        val edit = sampleItem.toItemDraft()
        for (invalid in listOf("-1", "NaN", "Infinity", "1e3", "0x1.0p1", "9".repeat(400), "0." + "0".repeat(400) + "1")) {
            assertNull(invalid, parseQuantity(invalid))
            assertNotNull(edit.copy(quantity = invalid).error(itemCategories))
            assertNotNull(edit.copy(threshold = invalid).error(itemCategories))
        }
    }
}
