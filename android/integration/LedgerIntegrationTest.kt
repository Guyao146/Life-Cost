package com.lifecost.app

import androidx.room.Room
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.LedgerSession
import com.lifecost.app.data.Repository
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.ApiService
import com.lifecost.app.net.AuthData
import com.lifecost.app.net.AuthRequest
import com.lifecost.app.net.BudgetUpdate
import com.lifecost.app.sync.SyncEngine
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerIntegrationTest {
    private class Device(login: AuthData) : LedgerSession {
        override var userId = login.userId
        override var token = login.token
        override var lastSyncTime = "1970-01-01T00:00:00.000Z"
        private val cache = mutableMapOf<String, Double?>()
        override fun cachedBudget(owner: Long, month: String) = cache[month]
        override fun saveBudget(owner: Long, month: String, amount: Double?) { cache[month] = amount }
        override fun clear() { token = ""; userId = 0L }
    }

    private fun ledger() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()

    private suspend fun Repository.sync() {
        val result = incrementalSync()
        assertTrue(result.toString(), result is SyncEngine.SyncResult.Success)
        assertEquals(0, pendingCount())
    }

    @Test(timeout = 90000)
    fun twoDevicesCanExchangeOfflineRecordsAndRestoreThem() = runBlocking {
        val fixture = ProcessBuilder("node", requireNotNull(System.getProperty("lifecost.fixture")))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val firstDb = ledger()
        val secondDb = ledger()
        try {
            val origin = fixture.inputStream.bufferedReader().readLine()
            require(origin?.matches(Regex("""http://127\.0\.0\.1:\d+""")) == true) { "请先在 backend 运行 npm ci" }
            val api = Retrofit.Builder().baseUrl("$origin/")
                .addConverterFactory(ApiFactory.json.asConverterFactory("application/json".toMediaType()))
                .build().create(ApiService::class.java)
            val request = AuthRequest("integration@example.test", "local-integration")
            val firstSession = Device(api.register(request).data!!)
            val secondSession = Device(api.login(request).data!!)
            val first = Repository(api, firstDb, firstSession, firstSession.userId)
            val second = Repository(api, secondDb, secondSession, secondSession.userId)
            first.sync()
            second.sync()
            first.addAccount("差旅卡", "card", 300.0)
            assertTrue(first.addCategory("出差", "expense", "#336699"))
            assertTrue(first.addItemCategory("试用品", "📦", "#ff8844"))
            val account = first.observeAccounts().first().single { it.name == "差旅卡" }
            val category = first.observeCategories().first().single { it.name == "出差" }
            val group = first.observeItemCategories().first().single { it.name == "试用品" }
            first.addTransaction(account.id, category.id, "expense", 29.55, "#项目 火车票", "2026-12-01")
            first.addItem(group.id, "牛奶", 3.0, "瓶", "冰箱", null, 1.0, "")
            first.checkItem(first.observeItems().first().single().localId, 2.0, "2026-12-01")
            assertEquals(6, first.pendingCount())
            first.sync()
            second.sync()
            val bill = second.observeTransactions(null, null, 0, 0, null).first().single()
            assertEquals("差旅卡", bill.accountName)
            assertEquals("出差", bill.categoryName)
            assertEquals(270.45, second.observeAccounts().first().single { it.id == bill.accountId }.balance, 0.0)
            val item = second.observeItems().first().single()
            assertEquals("试用品", item.categoryName)
            assertEquals(2.0, second.itemCheckHistory(item.id).single().quantity, 0.0)
            second.deleteTransaction(bill.localId)
            second.deleteItem(item.localId)
            second.sync()
            first.sync()
            val trash = first.observeDeleted().first()
            assertEquals(2, trash.size)
            trash.forEach { assertTrue(first.restore(it)) }
            first.sync()
            second.sync()
            assertTrue(second.observeDeleted().first().isEmpty())
            assertEquals(1, second.itemCheckHistory(item.id).size)
            first.addItem(item.categoryId, "苹果", 5.0, "个", "", null, 1.0, "")
            val offline = first.observeItems().first().single { it.name == "苹果" }
            first.checkItem(offline.localId, 4.0, "2026-12-02")
            first.deleteItem(offline.localId)
            first.sync()
            second.sync()
            assertTrue(second.restore(second.observeDeleted().first().single()))
            second.sync()
            first.sync()
            for (device in listOf(first, second)) {
                val restored = device.observeItems().first().single { it.name == "苹果" }
                assertEquals(4.0, restored.quantity, 0.0)
                assertEquals(4.0, device.itemCheckHistory(restored.id).single().quantity, 0.0)
            }
            assertEquals(120.25, first.budget("2026-12", BudgetUpdate(120.25)))
            assertEquals(120.25, second.budget("2026-12"))
            assertNull(second.budget("2026-12", BudgetUpdate(null)))
            assertNull(first.budget("2026-12"))
            first.changePassword(request.password, "new-integration")
            assertEquals("", firstSession.token)
            assertTrue(second.incrementalSync() is SyncEngine.SyncResult.Failure)
            val changed = api.login(request.copy(password = "new-integration")).data!!
            val logout = api.logout("Bearer ${changed.token}")
            assertEquals(200, logout.code())
        } finally {
            firstDb.close()
            secondDb.close()
            fixture.outputStream.close()
            if (!fixture.waitFor(10, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }
}
