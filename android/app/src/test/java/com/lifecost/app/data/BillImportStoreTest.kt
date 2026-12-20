package com.lifecost.app.data

import androidx.room.Room
import com.lifecost.app.billimport.BillEntry
import com.lifecost.app.billimport.BillPreview
import com.lifecost.app.billimport.ImportPeriod
import com.lifecost.app.billimport.ImportResult
import com.lifecost.app.billimport.ImportTarget
import com.lifecost.app.billimport.ParsedBill
import com.lifecost.app.billimport.PaymentSource
import com.lifecost.app.billimport.SkipReason
import com.lifecost.app.billimport.SkippedBill
import com.lifecost.app.billimport.prepare
import com.lifecost.app.capture.PaymentParser
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BillImportStoreTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    private val dao = db.transactionDao()
    private val owner = 7L
    private val session = object : SyncSession {
        override val token = "test-session"
        override var userId = owner
        override var lastSyncTime = ""
    }
    private val store = BillImportStore(db, session, owner)
    private val target = ImportTarget("wallet", "out", "in")
    private val now = "2026-02-03T00:00:00.000Z"
    private val day = LocalDate.of(2026, 1, 31)
    private val singleDay = ImportPeriod(day, day)
    private val expense = BillEntry(day.atTime(12, 0), "expense", 123L, "测试商户", "茶", "TEST000000000001")
    private val income = expense.copy(time = expense.time.minusSeconds(1), type = "income", tradeNo = "TEST000000000002")
    private val manual = TransactionEntity(syncId = "manual", accountId = -1, categoryId = -2, type = "expense",
        amount = 1.23, description = "手记", date = day.toString(), createdAt = now, updatedAt = now)

    @Before
    fun seed() = runBlocking {
        db.accountDao().insert(AccountEntity(-1, "测试账户", createdAt = now, updatedAt = now, syncId = "wallet"))
        db.categoryDao().upsertAll(listOf(
            CategoryEntity(-2, "支出", "expense", createdAt = now, updatedAt = now, syncId = "out"),
            CategoryEntity(-3, "收入", "income", createdAt = now, updatedAt = now, syncId = "in"),
        ))
    }

    @After
    fun close() = db.close()

    private fun document(vararg rows: BillEntry, user: Long = owner) =
        ParsedBill(PaymentSource.WECHAT, rows.toList(), emptyList()).prepare(user)

    private suspend fun commit(preview: BillPreview) =
        store.commit(preview, preview.safeIds("expense") + preview.safeIds("income"), target)

    @Test
    fun singleDayAndCrossMonthIncludeBothEndpoints() = runBlocking {
        val start = day.atStartOfDay()
        val end = day.plusDays(1).atTime(23, 59, 59)
        val doc = document(expense.copy(time = start.minusSeconds(1), tradeNo = "before"), expense.copy(time = start),
            income.copy(time = end), income.copy(time = end.plusSeconds(1), tradeNo = "after"))
            .copy(skipped = listOf(SkippedBill(day, SkipReason.REFUND), SkippedBill(end.toLocalDate(), SkipReason.INVALID)))
        val one = store.preview(doc, singleDay)
        assertEquals(listOf(start), one.lines.map { it.record.time })
        assertEquals(mapOf(SkipReason.REFUND to 1), one.skipped)
        assertEquals(4, one.outside)

        val both = store.preview(doc, ImportPeriod(day, end.toLocalDate()))
        assertEquals(listOf(end, start), both.lines.map { it.record.time })
        assertEquals(2, both.outside)
        assertEquals(ImportResult(2, 0, end.toLocalDate()), commit(both))
        val rows = dao.getPending().associateBy { it.type }
        val row = rows.getValue("expense")
        assertEquals(-1, row.accountId)
        assertEquals(-2, row.categoryId)
        assertEquals(-3, rows.getValue("income").categoryId)
        assertEquals(day.toString(), row.date)
        assertEquals("2026-01-30T16:00:00.000Z", row.createdAt)
        assertEquals(1.23, row.amount, 0.0)
        assertEquals("微信支付 · 测试商户 · 茶", row.description)
        assertFalse(expense.tradeNo!! in row.syncId || "1.23" in row.syncId)
    }

    @Test
    fun idsAreOwnerScopedAndSwitchingUsersInvalidatesPreview() = runBlocking {
        val anonymous = expense.copy(tradeNo = null)
        val mine = document(expense, anonymous)
        val other = document(expense, anonymous, user = 8L)
        assertTrue(mine.records.none { a -> other.records.any { b -> a.syncId == b.syncId } })
        assertNotEquals(mine.records.mapNotNull { it.captureId }, other.records.mapNotNull { it.captureId })
        assertTrue(runCatching { store.preview(other, singleDay) }.exceptionOrNull() is IllegalStateException)
        val preview = store.preview(mine, singleDay)
        session.userId = 8L
        assertTrue(runCatching { commit(preview) }.exceptionOrNull() is IllegalStateException)
        assertTrue(dao.getAllActive().isEmpty())
    }

    @Test
    fun manualMatchRequiresConfirmationEvenWhenAddedAfterPreview() = runBlocking {
        val doc = document(expense, income)
        val stale = store.preview(doc, singleDay)
        dao.insert(manual)
        assertEquals(ImportResult(1, 1, day), commit(stale))
        assertEquals("income", dao.getPending().single().type)
        val fresh = store.preview(doc, singleDay)
        val line = fresh.lines.single()
        assertTrue(line.warning != null && fresh.safeIds("expense").isEmpty())
        assertEquals(1, store.commit(fresh, setOf(line.record.syncId), target).inserted)
        assertEquals(3, dao.getAllActive().size)
    }

    @Test
    fun notificationTradeNumberMatchesAcrossSourcesEvenOutsideThePeriod() = runBlocking {
        val doc = document(expense)
        val preview = store.preview(doc, singleDay)
        val payment = PaymentParser.Parsed(1.23, "expense", "测试通知", PaymentParser.digest(expense.tradeNo!!))
        assertEquals(payment.importedId(owner, "wechat"), preview.lines.single().record.syncId)
        val id = payment.syncId(owner, "com.unionpay", "event", 1L)
        dao.insert(manual.copy(syncId = id, date = day.minusDays(1).toString()))
        assertEquals(ImportResult(0, 1, null), commit(preview))
        val fresh = store.preview(doc, singleDay)
        assertEquals(1, fresh.duplicates)
        assertTrue(fresh.lines.isEmpty())
    }

    @Test
    fun repeatedTradeNumbersCollapseAndReplayPreservesEditsAndDeletions() = runBlocking {
        val doc = document(expense, expense, income)
        val preview = store.preview(doc, singleDay)
        assertEquals(1, preview.duplicates)
        assertEquals(2, commit(preview).inserted)
        val rows = dao.getAllActive().associateBy { it.type }
        val edited = rows.getValue("expense").copy(date = "2026-02-02", description = "已修改", updatedAt = now)
        val deleted = rows.getValue("income")
        dao.upsertAll(listOf(edited))
        dao.softDelete(deleted.localId, now)
        assertEquals(3, store.preview(doc, singleDay).duplicates)
        assertEquals(ImportResult(0, 2, null), commit(preview))
        assertEquals(edited, dao.getBySyncId(edited.syncId))
        assertEquals(1, dao.getBySyncId(deleted.syncId)?.isDeleted)
    }

    @Test
    fun identicalUnnumberedPaymentsInOneSecondKeepSeparateStableIds() = runBlocking {
        val row = expense.copy(tradeNo = null)
        val doc = document(row, row, row.copy(time = row.time.plusSeconds(1)))
        val preview = store.preview(doc, singleDay)
        assertEquals(0, preview.duplicates)
        val repeated = preview.lines.single { it.warning != null }.record
        assertTrue(repeated.sameFingerprint)
        assertEquals(2, commit(preview).inserted)
        val fresh = store.preview(doc, singleDay)
        assertEquals(2, fresh.duplicates)
        assertEquals(repeated.syncId, fresh.lines.single().record.syncId)
        assertEquals(1, store.commit(fresh, setOf(repeated.syncId), target).inserted)
    }

    @Test
    fun deletedCategoryOnSecondRowRollsBackFirstRow() = runBlocking {
        val preview = store.preview(document(expense, income), singleDay)
        assertEquals(listOf("expense", "income"), preview.lines.map { it.record.type })
        db.categoryDao().softDelete(-3, now)
        assertTrue(runCatching { commit(preview) }.exceptionOrNull() is IllegalStateException)
        assertTrue(dao.getAllActive().isEmpty())
    }
}
