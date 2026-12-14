package com.lifecost.app.data

import androidx.room.Room
import com.lifecost.app.capture.CapturePrefs
import com.lifecost.app.net.ApiEnvelope
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.ApiService
import com.lifecost.app.net.BudgetUpdate
import com.lifecost.app.net.MonthlyBudget
import com.lifecost.app.net.PasswordChange
import com.lifecost.app.net.PasswordResult
import com.lifecost.app.net.PullRequest
import com.lifecost.app.net.PushRequest
import com.lifecost.app.net.PushResult
import com.lifecost.app.net.SyncData
import com.lifecost.app.sync.SyncEngine
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val saved = mutableMapOf<Pair<Long, String>, Double?>()
    private val retry = mutableListOf<Long>()
    private val session = object : LedgerSession {
        override var userId = 1L
        override var token = "test-session"
        override var lastSyncTime = "2026-01-01T00:00:00.000Z"
        override fun cachedBudget(owner: Long, month: String) = saved[owner to month]
        override fun saveBudget(owner: Long, month: String, amount: Double?) { saved[owner to month] = amount }
        override fun clear() { token = ""; userId = 0 }
    }
    private val offline = object : ApiService by ApiFactory.service {
        override suspend fun pull(auth: String, body: PullRequest): ApiEnvelope<SyncData> = throw IOException()
        override suspend fun push(auth: String, body: PushRequest): ApiEnvelope<PushResult> = throw IOException()
        override suspend fun budget(auth: String, month: String) = ApiEnvelope(data = MonthlyBudget(month, 125.55))
        override suspend fun setBudget(auth: String, month: String, body: BudgetUpdate) =
            ApiEnvelope(data = MonthlyBudget(month, body.amount))
        override suspend fun changePassword(auth: String, body: PasswordChange) = ApiEnvelope(data = PasswordResult(true))
        override suspend fun logout(auth: String): retrofit2.Response<Void> {
            assertEquals("Bearer test-session", auth)
            assertEquals("", session.token)
            throw IOException()
        }
    }
    private val repo = Repository(offline, db, session, 1L) { retry.add(it) }

    @After
    fun close() = db.close()

    @Test
    fun replayCannotOverwriteEditedOrDeletedBillsAndRestoreIsIdempotent() = runBlocking {
        repo.addAccount("零钱", "cash", 20.0)
        assertTrue(repo.addCategory("餐饮", "expense", "#ff0000"))
        val account = repo.observeAccounts().first().single()
        val category = repo.observeCategories().first().single()
        suspend fun capture() = repo.addTransaction(account.id, category.id, "expense", 5.0, "付款", "2026-12-12", "trace")
        assertTrue(capture())
        val row = db.transactionDao().getBySyncId("trace")!!
        repo.updateTransaction(row.localId, account.id, category.id, "expense", 6.0, "午饭", row.date)
        assertFalse(capture())
        assertEquals(14.0, repo.observeAccounts().first().single().balance, 0.0)
        repo.deleteTransaction(row.localId)
        assertFalse(capture())
        assertEquals(20.0, repo.observeAccounts().first().single().balance, 0.0)
        val deleted = repo.observeDeleted().first().single()
        assertEquals("午饭", deleted.note)
        assertTrue(repo.restore(deleted))
        assertFalse(repo.restore(deleted))
        assertEquals(14.0, repo.observeAccounts().first().single().balance, 0.0)
        assertEquals(3, repo.pendingCount())
        assertTrue(repo.observeDeleted().first().isEmpty())
        repo.deleteTransaction(row.localId)
        repo.deleteAccount(account.id)
        assertFalse(repo.restore(repo.observeDeleted().first().single()))
    }

    @Test
    fun restoringOfflineItemKeepsLastQuantityAndHistory() = runBlocking {
        assertTrue(repo.addItemCategory("食品", "📦", "#aaaaaa"))
        val category = repo.observeItemCategories().first().single()
        repo.addItem(category.id, "咖啡", 5.0, "包", "储物间", null, 2.0, "")
        val row = repo.observeItems().first().single()
        repo.checkItem(row.localId, 1.0, "2026-12-12")
        repo.deleteItem(row.localId)
        val deleted = repo.observeDeleted().first().single()
        assertEquals("item", deleted.kind)
        assertTrue(repo.restore(deleted))
        assertEquals(1.0, repo.observeItems().first().single().quantity, 0.0)
        assertEquals(1, repo.itemCheckHistory(-row.localId.toInt()).size)
        assertEquals(1, repo.inventoryAlerts().lowStock.size)
    }

    @Test
    fun offlineCheckHistoryIsSortedBeforeTakingFifty() = runBlocking {
        for (minute in 50 downTo 0) {
            db.itemCheckDao().insert(ItemCheckEntity(
                syncId = "check-$minute", itemId = 7, date = "2026-10-10", quantity = minute.toDouble(),
                createdAt = "2026-10-10T02:${minute.toString().padStart(2, '0')}:00.000Z",
            ))
        }
        db.itemCheckDao().insert(ItemCheckEntity(
            syncId = "earlier-day", itemId = 7, date = "2026-10-09", quantity = 8.0,
            createdAt = "2026-10-11T00:00:00.000Z",
        ))
        assertEquals((50 downTo 1).map { "check-$it" }, repo.itemCheckHistory(7).map { it.syncId })
    }

    @Test
    fun networkRetryNeedsPendingDataAndSameOwner() = runBlocking {
        assertTrue((repo.incrementalSync() as SyncEngine.SyncResult.Failure).retryable)
        assertTrue(retry.isEmpty())
        repo.addAccount("备用金", "cash", 0.0)
        assertTrue((repo.incrementalSync() as SyncEngine.SyncResult.Failure).retryable)
        session.userId = 2L
        assertFalse((repo.incrementalSync() as SyncEngine.SyncResult.Failure).retryable)
        assertEquals(listOf(1L), retry)
        assertEquals(1, repo.pendingCount())
    }

    @Test
    fun budgetCacheIsScopedAndCanBeCleared() = runBlocking {
        val month = "2026-12"
        assertEquals(125.55, repo.budget(month))
        assertEquals(125.55, repo.cachedBudget(month))
        assertNull(repo.cachedBudget("2026-11"))
        assertNull(Repository(offline, db, session, 2L).cachedBudget(month))
        assertEquals(80.0, repo.budget(month, BudgetUpdate(80.0)))
        assertNull(repo.budget(month, BudgetUpdate(null)))
        assertNull(repo.cachedBudget(month))
    }

    @Test
    fun reminderOnlyConsidersActiveBillsForTheRequestedDay() = runBlocking {
        val date = "2026-12-12"
        val transactions = db.transactionDao()
        assertFalse(transactions.hasTransactionOn(date))
        repo.addTransaction(1, 1, "expense", 5.0, "午饭", date)
        assertTrue(transactions.hasTransactionOn(date))
        assertFalse(transactions.hasTransactionOn("2026-12-11"))
        repo.deleteTransaction(transactions.getAllActive().single().localId)
        assertFalse(transactions.hasTransactionOn(date))
    }

    @Test
    fun capturePermissionAndSourcesAreIndependentForEachOwner() {
        CapturePrefs.setMaster(context, 1, true)
        CapturePrefs.setGroupEnabled(context, 1, "bank", true)
        assertTrue(CapturePrefs.masterEnabled(context, 1))
        assertFalse(CapturePrefs.masterEnabled(context, 2))
        assertTrue("bank" in CapturePrefs.enabledGroups(context, 1))
        assertFalse("bank" in CapturePrefs.enabledGroups(context, 2))
    }

    @Test
    fun captureBindingFollowsRemappedAccountAndNeverFallsBackAfterDeletion() = runBlocking {
        repo.addAccount("微信", "wechat", 0.0)
        repo.addAccount("旅行卡", "card", 0.0)
        val dao = db.accountDao()
        val card = dao.getAll().single { it.type == "card" }
        CapturePrefs.bindAccount(context, 1, "wechat", card.syncId)
        assertNull(CapturePrefs.boundAccount(context, 2, "wechat"))
        assertNull(CapturePrefs.boundAccount(context, 1, "bank"))
        suspend fun resolve() = CapturePrefs.resolveAccount(
            "wechat", CapturePrefs.boundAccount(context, 1, "wechat"), dao.getAll(),
        )
        assertEquals(card.id, resolve()?.id)
        dao.rekey(card.id, 101)
        assertEquals(101, resolve()?.id)
        dao.softDelete(101, "2026-12-14T01:02:03.000Z")
        assertNull(resolve())
        CapturePrefs.bindAccount(context, 1, "wechat", null)
        assertEquals("wechat", resolve()?.type)
    }

    @Test
    fun offlineLogoutAndOnlinePasswordChangeKeepPendingLedger() = runBlocking {
        repo.addAccount("信用卡", "card", -80.0)
        repo.logout()
        assertEquals(0L, session.userId)
        session.userId = 1L
        session.token = "new-session"
        repo.changePassword("current", "next-password")
        assertEquals(0L, session.userId)
        assertEquals(1, repo.pendingCount())
    }
}
