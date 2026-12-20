package com.lifecost.app.ui

import android.app.DatePickerDialog
import android.content.DialogInterface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import com.lifecost.app.billimport.ImportPeriod
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.LedgerSession
import com.lifecost.app.data.Repository
import com.lifecost.app.net.ApiFactory
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h760dp-xxhdpi")
class BillImportScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val login = object : LedgerSession {
        override val userId = 84L
        override val token = "test-session"
        override var lastSyncTime = ""
        override fun cachedBudget(owner: Long, month: String): Double? = null
        override fun saveBudget(owner: Long, month: String, amount: Double?) = Unit
        override fun clear() = Unit
    }
    private var opened = 0
    private var synced = 0
    private var viewed: YearMonth? = null
    private val session = BillImportSession(scope, Repository(ApiFactory.service, db, login, login.userId)) { synced++ }
    private val day = LocalDate.of(2026, 1, 31)
    private val sample = """
        支付宝交易明细
        交易时间,交易分类,交易对方,商品说明,收/支,金额,交易状态,交易订单号
        2026-01-31 09:05:00,餐饮美食,早餐店,面包,支出,9.80,交易成功,order-01
        2026-01-31 12:00:00,转账,朋友,聚餐,收入,5.20,交易成功,order-02
        2026-01-31 22:00:00,交通,地铁,车费,支出,3.00,交易关闭,order-03
        2026-02-01 10:00:00,购物,书店,笔记本,支出,12.00,交易成功,order-04
    """.trimIndent()

    @Before fun setup() {
        val now = "2026-01-01T00:00:00.000Z"
        val accounts = listOf(AccountEntity(2, "支付宝", "alipay", createdAt = now, updatedAt = now, syncId = "wallet"))
        val categories = listOf(
            CategoryEntity(1, "其他支出", "expense", createdAt = now, updatedAt = now, syncId = "expense"),
            CategoryEntity(2, "其他收入", "income", createdAt = now, updatedAt = now, syncId = "income"),
        )
        runBlocking {
            db.accountDao().upsertAll(accounts)
            db.categoryDao().upsertAll(categories)
        }
        session.open(YearMonth.from(day))
        session.changePeriod(ImportPeriod(day, day))
        compose.setContent {
            LifeCostTheme {
                if (session.visible) ImportContent(session, accounts, categories, { viewed = it }) {
                    session.choose { opened++; sample.byteInputStream() }
                }
            }
        }
    }

    @After fun close() {
        scope.cancel()
        db.close()
    }

    private fun load() {
        compose.onNodeWithText("单日").assertIsSelected()
        compose.onNodeWithText("选择微信或支付宝账单").performScrollTo().performClick()
        compose.waitUntil(10000) { !session.reading && session.preview != null }
        compose.onNodeWithText("确认导入 1 笔").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("支出 ¥9.80").assertIsDisplayed()
        compose.onNodeWithText("收入 ¥0.00").assertIsDisplayed()
    }

    @Test fun chooseDayChangeRangeWithoutReopeningFileThenCancel() {
        load()
        compose.onNodeWithText("日期范围").performClick().assertIsSelected()
        compose.runOnIdle { session.changePeriod(ImportPeriod(day, day.plusDays(1))) }
        compose.waitUntil(10000) { !session.reading && session.preview?.lines?.size == 3 }
        compose.onNodeWithText("支出 ¥21.80").assertIsDisplayed()
        assertEquals(1, opened)
        compose.onNodeWithContentDescription("关闭导入").performClick()
        assertFalse(session.visible)
        assertTrue(runBlocking { db.transactionDao().getPending().isEmpty() })
    }

    @Test fun calendarChangesDayAndOnlyImportsTheNewDay() {
        load()
        compose.onNodeWithText("2026-01-31").performClick()
        compose.runOnIdle {
            val calendar = ShadowDialog.getLatestDialog() as DatePickerDialog
            calendar.updateDate(2026, 1, 1) // Android 月份从 0 开始
            assertEquals(1, calendar.datePicker.month)
            assertEquals(1, calendar.datePicker.dayOfMonth)
            assertTrue(calendar.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
        }
        // 系统弹窗通过主线程消息队列分发确认结果。
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.runOnIdle { assertEquals(ImportPeriod(day.plusDays(1), day.plusDays(1)), session.period) }
        compose.waitUntil(10000) { !session.reading && session.preview?.period?.start == day.plusDays(1) }
        compose.onNodeWithText("支出 ¥12.00").assertIsDisplayed()
        compose.onNodeWithText("确认导入 1 笔").performClick()
        compose.waitUntil(10000) { session.result != null && !session.saving }
        val tx = runBlocking { db.transactionDao().getPending().single() }
        assertEquals("2026-02-01", tx.date)
        assertEquals(12.0, tx.amount, 0.0)
        assertEquals(1, opened)
    }

    @Test fun explicitConfirmationWritesOnlySelectedPaymentsAndOffersTheRightMonth() {
        load()
        assertEquals(0, synced)
        compose.onNodeWithText("确认导入 1 笔").performClick()
        compose.waitUntil(10000) { session.result != null && !session.saving }
        compose.onNodeWithText("已导入 1 笔").assertIsDisplayed()
        compose.onNodeWithText("查看 2026 年 1 月账单").performClick()
        assertEquals(YearMonth.from(day), viewed)
        val tx = runBlocking { db.transactionDao().getPending().single() }
        assertEquals(9.80, tx.amount, 0.0)
        assertEquals(2, tx.accountId)
        assertEquals(1, synced)
    }
}
