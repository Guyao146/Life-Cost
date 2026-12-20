package com.lifecost.app.sync

import androidx.room.Room
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemCheckEntity
import com.lifecost.app.data.ItemEntity
import com.lifecost.app.data.SyncSession
import com.lifecost.app.data.TransactionEntity
import com.lifecost.app.net.AccountDto
import com.lifecost.app.net.ApiEnvelope
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.ItemCategoryDto
import com.lifecost.app.net.ItemDto
import com.lifecost.app.net.MetadataMapping
import com.lifecost.app.net.PullRequest
import com.lifecost.app.net.PushError
import com.lifecost.app.net.PushRequest
import com.lifecost.app.net.PushResult
import com.lifecost.app.net.SyncApi
import com.lifecost.app.net.SyncData
import com.lifecost.app.net.TransactionDto
import com.lifecost.app.sync.Mappers.toDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncEngineTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()
    private val now = "2026-12-12T09:01:02.123Z"
    private val session = object : SyncSession {
        override val token = "demo"
        override var userId = 1L
        override var lastSyncTime = "2026-12-01T00:00:00.000Z"
    }
    private val tx = TransactionEntity(syncId = "first", accountId = 1, categoryId = 1, amount = 3.0,
        type = "expense", date = "2026-12-12", createdAt = now, updatedAt = now, pendingSync = 1)
    private var onPush: suspend (PushRequest) -> PushResult = { PushResult() }
    private var onPull: suspend (PullRequest) -> SyncData = { SyncData(server_time = now) }
    private val api = object : SyncApi {
        override suspend fun push(auth: String, body: PushRequest) = ApiEnvelope(data = onPush(body))
        override suspend fun pull(auth: String, body: PullRequest) = ApiEnvelope(data = onPull(body))
    }
    private val engine = SyncEngine(api, db, session, 1L)

    @After
    fun close() = db.close()

    @Test
    fun onlyAcknowledgesMatchingRows() = runBlocking {
        val dao = db.transactionDao()
        dao.insert(tx)
        dao.insert(tx.copy(syncId = "rejected"))
        val edited = dao.insert(tx.copy(syncId = "edited"))
        onPush = { batch ->
            dao.insert(tx.copy(syncId = "created-during-push"))
            dao.softDelete(edited, "2026-12-12T09:01:03.123Z")
            onPull = { SyncData(server_time = now, transactions = batch.transactions.map { it.copy(id = 55) }) }
            PushResult(accepted = 2, errors = listOf(PushError("rejected", "保留")))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(55, dao.getBySyncId("first")?.id)
        assertEquals(1, dao.getBySyncId("edited")?.isDeleted)
        assertEquals(setOf("created-during-push", "edited", "rejected"), dao.getPending().map { it.syncId }.toSet())
    }

    @Test
    fun offlineCheckFollowsItsNewItem() = runBlocking {
        val localId = db.itemDao().insert(ItemEntity(syncId = "milk", categoryId = 1, name = "牛奶",
            quantity = 2.0, createdAt = now, updatedAt = now, pendingSync = 1))
        db.itemCheckDao().insert(ItemCheckEntity(syncId = "check", itemId = -localId.toInt(), date = tx.date,
            quantity = 2.0, createdAt = now, pendingSync = 1))
        onPush = { batch ->
            assertEquals("milk", batch.itemChecks.single().item_sync_id)
            onPull = { SyncData(server_time = now, items = listOf(batch.items.single().copy(id = 42)),
                itemChecks = listOf(batch.itemChecks.single().copy(item_id = 42))) }
            PushResult(accepted = 2)
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Success)
        assertEquals(42, db.itemDao().getByLocalId(localId)?.id)
        assertEquals(0, db.itemCheckDao().getByItem(42).single().pendingSync)
        assertTrue(db.itemDao().getPending().isEmpty())
    }

    @Test
    fun failedPullAndAccountSwitchPreservePendingRecords() = runBlocking {
        db.transactionDao().insert(tx)
        val cursor = session.lastSyncTime
        onPull = { throw IOException() }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(cursor, session.lastSyncTime)
        session.userId = 2
        onPush = { throw AssertionError("不得向另一个账号同步") }
        assertTrue(engine.fullSync() is SyncEngine.SyncResult.Failure)
        assertEquals("first", db.transactionDao().getPending().single().syncId)
    }

    private val account = AccountEntity(
        id = 7, name = "旅行", initialBalance = 10.0, createdAt = now, updatedAt = now,
        syncId = "account", pendingSync = 1,
    )
    private val category = CategoryEntity(
        id = -2, name = "餐费", type = "expense", createdAt = now, updatedAt = now,
        syncId = "expense", pendingSync = 1,
    )
    private val stock = ItemCategoryEntity(
        id = 9, name = "饮料", createdAt = now, updatedAt = now, syncId = "stock", pendingSync = 1,
    )

    @Test
    fun legacyIdsAndChildrenSurviveLostReplyAndFollowTheirOwnReceipts() = runBlocking {
        db.accountDao().insert(account)
        db.categoryDao().insert(category.copy(pendingSync = 0))
        db.itemCategoryDao().insert(stock)
        val billId = db.transactionDao().insert(tx.copy(accountId = 7, categoryId = -2, pendingSync = 0))
        db.transactionDao().insert(tx.copy(id = 3, syncId = "prior", accountId = 7, pendingSync = 0))
        db.itemDao().insert(ItemEntity(id = 4, syncId = "earlier", name = "茶", categoryId = 9,
            quantity = 1.0, createdAt = now, updatedAt = now))
        val itemId = db.itemDao().insert(ItemEntity(syncId = "water", name = "水", categoryId = 9,
            quantity = 2.0, createdAt = now, updatedAt = now, pendingSync = 0))
        db.itemCheckDao().insert(ItemCheckEntity(syncId = "count", itemId = -itemId.toInt(),
            date = tx.date, quantity = 2.0, createdAt = now, pendingSync = 1))
        lateinit var sent: PushRequest
        onPush = { batch ->
            sent = batch
            assertTrue(batch.accounts.single().id < 0)
            assertTrue(batch.itemCategories.single().id < 0)
            assertEquals(batch.accounts.single().id, batch.transactions.single().account_id)
            assertEquals("account", batch.transactions.single().account_sync_id)
            assertEquals("expense", batch.transactions.single().category_sync_id)
            assertEquals("stock", batch.items.single().category_sync_id)
            assertEquals("water", batch.itemChecks.single().item_sync_id)
            throw IOException()
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(1, db.accountDao().getPending().size)
        assertEquals(1, db.transactionDao().getPending().size)
        onPush = { batch ->
            assertEquals(sent, batch)
            PushResult(conflicts = 6, receiptCursor = true, mappings = listOf(
                MetadataMapping("accounts", "account", 41),
                MetadataMapping("categories", "expense", 42),
                MetadataMapping("itemCategories", "stock", 43),
            ))
        }
        onPull = { request ->
            assertTrue(request.last_sync_time.startsWith("1970-"))
            SyncData(server_time = now,
                accounts = listOf(AccountDto(id = 7, name = "其他账户"), sent.accounts.single().copy(id = 41)),
                categories = listOf(sent.categories.single().copy(id = 42)),
                itemCategories = listOf(ItemCategoryDto(id = 9, name = "原分类"), sent.itemCategories.single().copy(id = 43)),
                transactions = listOf(sent.transactions.single().copy(id = 44, account_id = 41, category_id = 42)),
                items = listOf(sent.items.single().copy(id = 45, category_id = 43)),
                itemChecks = listOf(sent.itemChecks.single().copy(id = 46, item_id = 45)),
            )
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Success)
        assertEquals("其他账户", db.accountDao().getById(7)?.name)
        assertEquals("account", db.accountDao().getById(41)?.syncId)
        assertEquals(7, db.transactionDao().getBySyncId("prior")?.accountId)
        assertEquals(9, db.itemDao().getBySyncId("earlier")?.categoryId)
        assertEquals(42, db.categoryDao().getAll().single().id)
        assertEquals("stock", db.itemCategoryDao().getById(43)?.syncId)
        assertEquals("原分类", db.itemCategoryDao().getById(9)?.name)
        assertEquals(tx.copy(localId = billId, accountId = 41, categoryId = 42, id = 44, pendingSync = 0),
            db.transactionDao().getByLocalId(billId))
        assertEquals(43, db.itemDao().getByLocalId(itemId)?.categoryId)
        assertEquals(0, db.itemCheckDao().getByItem(45).single().pendingSync)
        onPush = { throw AssertionError("已确认的记录不再发送") }
        assertTrue(engine.fullSync() is SyncEngine.SyncResult.Success)
        assertEquals(2, db.accountDao().getAll().size)
    }

    @Test
    fun preflightRecoversOnlyUnconfirmedLegacyRowsEvenAfterOldQueueWasCleared() = runBlocking {
        val oldKey = "acct-12345678-0000-0000-0000-000000000001"
        val imported = "acct-12345678-0000-0000-0000-000000000002"
        db.accountDao().insert(account.copy(syncId = oldKey, pendingSync = 0))
        db.accountDao().insert(account.copy(id = 8, syncId = imported, pendingSync = 0))
        db.transactionDao().insert(tx.copy(accountId = 7, pendingSync = 0))
        onPull = {
            SyncData(server_time = now, accounts = listOf(
                AccountDto(id = 7, name = "同 ID 的另一个账户", created_at = "2021-01-01T00:00:00.000Z", updated_at = now),
                AccountDto(id = 8, name = "旅行", created_at = now, updated_at = now),
            ))
        }
        onPush = { batch ->
            assertEquals(oldKey, batch.accounts.single().sync_id)
            assertTrue(batch.accounts.single().id < 0)
            assertEquals(oldKey, batch.transactions.single().account_sync_id)
            PushResult(errors = listOf(PushError(oldKey, "同名", "accounts"), PushError("first")))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(3, db.accountDao().getAll().size)
        assertEquals(oldKey, db.accountDao().getPending().single().syncId)
        assertEquals(db.accountDao().getPending().single().id, db.transactionDao().getPending().single().accountId)
        assertEquals("server:accounts:8", db.accountDao().getById(8)?.syncId)
    }

    @Test
    fun onlyMatchingMetadataReceiptsCanMoveReferencesAndAcknowledgeChanges() = runBlocking {
        db.accountDao().insert(account.copy(id = -1))
        val cursor = session.lastSyncTime
        onPush = { batch ->
            onPull = {
                SyncData(server_time = now, accounts = listOf(
                    AccountDto(id = 20, name = "旅行"), batch.accounts.single().copy(id = 21),
                ))
            }
            PushResult(accepted = 1, mappings = listOf(MetadataMapping("categories", "account", 21)))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(cursor, session.lastSyncTime)
        assertEquals(-1, db.accountDao().getPending().single().id)
        assertEquals(2, db.accountDao().getAll().size)
        val ack = PushResult(accepted = 1, mappings = listOf(MetadataMapping("accounts", "account", 21)))
        onPush = { ack }
        onPull = { SyncData(server_time = now, accounts = listOf(AccountDto(id = 21, name = "旅行"))) }
        val incomplete = engine.incrementalSync()
        assertTrue(incomplete is SyncEngine.SyncResult.Failure && incomplete.retryable)
        assertEquals(2, db.accountDao().getAll().size)
        onPush = { ack.copy(errors = listOf(PushError("account", "不同步", "accounts"))) }
        val rejected = engine.incrementalSync()
        assertTrue(rejected is SyncEngine.SyncResult.Failure && !rejected.retryable)
        assertEquals(-1, db.accountDao().getPending().single().id)
        onPush = { ack }
        onPull = { throw IOException() }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(-1, db.accountDao().getPending().single().id)
        onPush = { batch ->
            db.accountDao().upsertAll(listOf(account.copy(id = -1, name = "修改后")))
            onPull = { SyncData(server_time = now, accounts = listOf(batch.accounts.single().copy(id = 21))) }
            ack
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals("修改后", db.accountDao().getPending().single().name)
    }

    @Test
    fun remappingCoversConcurrentWritesButNeverClearsTheirPendingFlags() = runBlocking {
        db.categoryDao().insert(category)
        db.itemCategoryDao().insert(stock.copy(id = -2))
        val first = db.transactionDao().insert(tx.copy(categoryId = -2))
        val item = ItemEntity(syncId = "bottle", categoryId = -2, name = "水", quantity = 2.0,
            createdAt = now, updatedAt = now, pendingSync = 1)
        val localId = db.itemDao().insert(item)
        onPush = { batch ->
            db.transactionDao().softDelete(first, now)
            db.transactionDao().insert(tx.copy(syncId = "later", categoryId = -2))
            db.itemDao().insert(item.copy(localId = localId, name = "新名字"))
            db.itemDao().insert(item.copy(syncId = "later-item"))
            onPull = { SyncData(server_time = now,
                categories = listOf(batch.categories.single().copy(id = 5)),
                itemCategories = listOf(batch.itemCategories.single().copy(id = 6)),
                transactions = listOf(batch.transactions.single().copy(id = 7, category_id = 5)),
                items = listOf(batch.items.single().copy(id = 8, category_id = 6)),
            ) }
            PushResult(accepted = 4, mappings = listOf(
                MetadataMapping("categories", "expense", 5),
                MetadataMapping("itemCategories", "stock", 6),
            ))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertTrue(db.categoryDao().getPending().isEmpty())
        assertTrue(db.itemCategoryDao().getPending().isEmpty())
        assertEquals(listOf(5, 5), db.transactionDao().getPending().map { it.categoryId })
        assertEquals(1, db.transactionDao().getByLocalId(first)?.isDeleted)
        assertEquals(listOf(6, 6), db.itemDao().getPending().map { it.categoryId })
        assertEquals("新名字", db.itemDao().getByLocalId(localId)?.name)
    }

    @Test
    fun ownerChangeDuringPushStopsPullAndLeavesTheOriginalQueue() = runBlocking {
        db.categoryDao().insert(category)
        onPush = {
            session.userId = 2
            PushResult(accepted = 1, mappings = listOf(MetadataMapping("categories", "expense", 8)))
        }
        onPull = { throw AssertionError("切换账号不应继续拉取") }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(category, db.categoryDao().getPending().single())
    }

    private val tradeTime = "2021-05-10T08:00:00.000Z"
    private fun bill(index: Int, note: String = "餐".repeat(120_000)) = tx.copy(
        syncId = "bill-wechat-${index.toString(16).padStart(64, '0')}", description = note,
        date = "2021-05-10", createdAt = tradeTime, updatedAt = tradeTime,
    )

    private fun PushRequest.bytes() = ApiFactory.json.encodeToString(this).toByteArray(Charsets.UTF_8).size

    @Test
    fun thousandsOfBillsFitTheWireLimitIncludingEscapesDelimitersAndOtherRecords() {
        val note = "米饭\"茶\"\\店\n".repeat(12)
        val rows = List(4_500) { bill(it, note).toDto() }
        val pending = PushRequest(transactions = rows, items = listOf(ItemDto(sync_id = "tea", note = "茶".repeat(80_000))))
        val limit = 1024 * 1024
        assertTrue(pending.bytes() > limit)
        val batches = PushBatches(pending)
        val ids = RemappedIds(emptyMap(), emptyMap(), emptyMap())
        val requests = listOf(checkNotNull(batches.next(null))) + generateSequence { batches.next(ids) }.toList()
        assertTrue(requests.size in 2..5)
        assertEquals(rows, requests.flatMap { it.transactions })
        assertEquals(pending.items, requests.flatMap { it.items })
        assertTrue(requests.all { it.bytes() <= limit })
        for ((batch, next) in requests.zipWithNext()) {
            assertTrue(batch.copy(transactions = batch.transactions + next.transactions.first()).bytes() > limit)
        }
    }

    @Test
    fun exactlyOneMiBFitsAndOneExtraByteMovesTheLastBillToTheNextRequest() {
        val limit = 1024 * 1024
        val first = bill(1, "首笔").toDto()
        val last = bill(2, "").toDto()
        val padding = "x".repeat(limit - PushRequest(transactions = listOf(first, last)).bytes())
        val exact = PushRequest(transactions = listOf(first, last.copy(description = padding)))
        assertEquals(limit, exact.bytes())
        assertEquals(exact, PushBatches(exact).next(null))

        val larger = last.copy(description = padding + "x")
        val split = PushBatches(PushRequest(transactions = listOf(first, larger)))
        assertEquals(listOf(first), split.next(null)?.transactions)
        assertEquals(listOf(larger), split.next(RemappedIds(emptyMap(), emptyMap(), emptyMap()))?.transactions)
    }

    @Test
    fun laterBatchesUseVerifiedIdsAndRetryOnlyUnconfirmedBillsAfterLostReply() = runBlocking {
        db.accountDao().insert(account.copy(id = -1))
        db.categoryDao().insert(category)
        val dao = db.transactionDao()
        val bills = List(6) { bill(it).copy(accountId = -1, categoryId = -2) }
        dao.upsertAll(bills)
        val initial = session.lastSyncTime
        val requests = mutableListOf<PushRequest>()
        val server = linkedMapOf<String, TransactionDto>()
        onPush = { batch ->
            requests.add(batch)
            assertEquals(2, batch.transactions.size)
            assertTrue(batch.bytes() <= 1024 * 1024)
            val first = requests.size == 1
            if (first) {
                assertEquals(-1, batch.accounts.single().id)
                assertEquals(-2, batch.categories.single().id)
                assertTrue(batch.transactions.all { it.account_sync_id == "account" && it.category_sync_id == "expense" })
            } else {
                assertTrue(batch.accounts.isEmpty() && batch.categories.isEmpty())
                assertTrue(batch.transactions.all { it.account_id == 41 && it.category_id == 42 &&
                    it.account_sync_id == null && it.category_sync_id == null })
            }
            val keys = batch.transactions.map { it.sync_id }
            val duplicates = keys.count { it in server }
            for (row in batch.transactions) {
                server.getOrPut(row.sync_id) { row.copy(id = 100 + server.size, account_id = 41, category_id = 42,
                    account_sync_id = null, category_sync_id = null) }
            }
            if (requests.size == 2) throw IOException() // 服务端已写入，客户端未收到回执
            onPull = { request ->
                val since = when {
                    duplicates > 0 -> "1970-01-01T00:00:00.000Z"
                    first -> initial
                    else -> now
                }
                assertEquals(since, request.last_sync_time)
                SyncData(server_time = now, accounts = batch.accounts.map { it.copy(id = 41) },
                    categories = batch.categories.map { it.copy(id = 42) },
                    transactions = if (duplicates > 0) server.values.toList() else keys.map { server.getValue(it) })
            }
            PushResult(accepted = batch.recordCount - duplicates, conflicts = duplicates, receiptCursor = true,
                receipts = mapOf("transactions" to keys), mappings = if (first) listOf(
                    MetadataMapping("accounts", "account", 41), MetadataMapping("categories", "expense", 42),
                ) else emptyList())
        }
        val offline = engine.incrementalSync()
        assertTrue(offline is SyncEngine.SyncResult.Failure && offline.retryable)
        assertEquals(initial, session.lastSyncTime)
        assertEquals(4, dao.getPending().size)
        assertTrue(dao.getPending().all { it.accountId == 41 && it.categoryId == 42 })
        assertEquals(SyncEngine.SyncResult.Success(pulled = 6, pushed = 2), engine.incrementalSync())
        assertEquals(4, requests.size)
        assertEquals(requests[1], requests[2])
        assertEquals(bills.map { it.syncId }.toSet(), server.keys)
        assertTrue(dao.getPending().isEmpty())
        assertTrue(dao.getAllActive().all { it.createdAt == tradeTime && it.updatedAt == tradeTime })
        assertEquals(now, session.lastSyncTime)
    }

    @Test
    fun receiptsDoNotCrossBatchBoundariesAndDeletesSurvivePartialSuccess() = runBlocking {
        val dao = db.transactionDao()
        val rows = List(4) { bill(it) }
        val ids = rows.map { dao.insert(it) }
        val initial = session.lastSyncTime
        val remote = mutableListOf<TransactionDto>()
        var calls = 0
        onPush = { batch ->
            calls++
            val keys = batch.transactions.map { it.sync_id }
            if (calls == 1) dao.softDelete(ids[2], now)
            remote.addAll(batch.transactions.mapIndexed { i, row ->
                val saved = row.copy(id = 10 * calls + i)
                if (row.sync_id == rows[3].syncId) saved.copy(is_deleted = 1, updated_at = now) else saved
            })
            onPull = { request ->
                if (calls == 2) assertTrue(request.last_sync_time.startsWith("1970-"))
                SyncData(server_time = now, transactions = remote.toList())
            }
            // 第二批即使带回第一批漏掉的 ID，也不能替第一批确认。
            PushResult(accepted = 1, receiptCursor = calls == 1, receipts = mapOf("transactions" to
                if (calls == 1) keys.take(1) else keys + rows[1].syncId))
        }
        val partial = engine.incrementalSync()
        assertEquals(SyncEngine.SyncResult.Failure("2 条未同步，已保留在本机", retryable = true), partial)
        assertEquals(initial, session.lastSyncTime)
        assertEquals(setOf(rows[1].syncId, rows[2].syncId), dao.getPending().map { it.syncId }.toSet())
        assertEquals(1, dao.getByLocalId(ids[2])?.isDeleted)
        assertEquals(1, dao.getByLocalId(ids[3])?.isDeleted)
        assertEquals(0, dao.getByLocalId(ids[3])?.pendingSync)
    }

    @Test
    fun missingAccountMappingDefersItsRemainingBillsButIndependentTransactionsStillSync() = runBlocking {
        db.accountDao().insert(account.copy(id = -1))
        val dao = db.transactionDao()
        dao.upsertAll(List(4) { bill(it).copy(accountId = -1) } + tx)
        val initial = session.lastSyncTime
        var calls = 0
        onPush = { batch ->
            calls++
            if (calls > 1) assertEquals(listOf(tx.syncId), batch.transactions.map { it.sync_id })
            onPull = { SyncData(server_time = now, accounts = batch.accounts.map { it.copy(id = 41) },
                transactions = batch.transactions.mapIndexed { i, row -> row.copy(id = 10 * calls + i,
                    account_id = if (row.account_id < 0) 41 else row.account_id) }) }
            PushResult(accepted = batch.recordCount, receiptCursor = true,
                receipts = mapOf("transactions" to batch.transactions.map { it.sync_id }))
        }
        val partial = engine.incrementalSync()
        assertTrue(partial is SyncEngine.SyncResult.Failure && partial.retryable)
        assertEquals(initial, session.lastSyncTime)
        assertEquals(2, calls)
        assertEquals(-1, db.accountDao().getPending().single().id)
        assertEquals(4, dao.getPending().size)
        assertTrue(dao.getPending().all { it.accountId == -1 })
        assertEquals(0, dao.getBySyncId(tx.syncId)?.pendingSync)
    }

    @Test
    fun oversizedRowStaysPendingWithoutBlockingOtherTransactions() = runBlocking {
        val dao = db.transactionDao()
        val tooLarge = bill(1, "餐".repeat(350_000))
        dao.insert(tooLarge)
        dao.insert(tx)
        onPush = { batch ->
            assertEquals(listOf(tx.toDto()), batch.transactions)
            onPull = { SyncData(server_time = now, transactions = listOf(tx.toDto().copy(id = 5))) }
            PushResult(accepted = 1)
        }
        val result = engine.incrementalSync()
        assertTrue(result is SyncEngine.SyncResult.Failure && !result.retryable)
        assertEquals(tooLarge.syncId, dao.getPending().single().syncId)
        assertEquals(5, dao.getBySyncId(tx.syncId)?.id)
    }

    @Test
    fun repeatedOfflineImportUsesFirstConfirmedCategoryButNeverChangesAmount() = runBlocking {
        val dao = db.transactionDao()
        val first = bill(1, "同一笔付款").copy(accountId = 1, categoryId = 2)
        val second = first.copy(syncId = "bill-alipay-second")
        dao.upsertAll(listOf(first, second))
        onPush = { batch ->
            onPull = { SyncData(server_time = now, transactions = batch.transactions.map {
                if (it.sync_id == first.syncId) it.copy(id = 19, category_id = 4)
                else it.copy(id = 20, amount = 50.0)
            }) }
            PushResult(conflicts = 2, receipts = mapOf("transactions" to listOf(first.syncId, second.syncId)))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(4, dao.getBySyncId(first.syncId)?.categoryId)
        assertEquals(second.syncId, dao.getPending().single().syncId)
        assertEquals(second.amount, dao.getPending().single().amount, 0.0)
    }

    @Test
    fun missingIndividualReceiptOrEqualVersionWithDifferentPayloadKeepsLocalData() = runBlocking {
        val dao = db.transactionDao()
        dao.insert(tx)
        dao.insert(tx.copy(syncId = "other"))
        dao.insert(tx.copy(syncId = "changed"))
        onPush = { batch ->
            onPull = { SyncData(server_time = now, transactions = batch.transactions.map { row ->
                when (row.sync_id) {
                    "other" -> row.copy(id = 11)
                    "changed" -> row.copy(id = 12, amount = 50.0)
                    else -> row.copy(id = 10)
                }
            }) }
            PushResult(accepted = 2, receipts = mapOf("transactions" to listOf("first", "changed")))
        }
        assertTrue(engine.incrementalSync() is SyncEngine.SyncResult.Failure)
        assertEquals(10, dao.getBySyncId("first")?.id)
        assertEquals(setOf("other", "changed"), dao.getPending().map { it.syncId }.toSet())
        assertEquals(3.0, dao.getBySyncId("changed")!!.amount, 0.0)
    }
}
