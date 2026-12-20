package com.lifecost.app.data

import com.lifecost.app.net.ApiService
import com.lifecost.app.net.BudgetUpdate
import com.lifecost.app.net.PasswordChange
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import com.lifecost.app.sync.Mappers.newSyncId
import com.lifecost.app.sync.Mappers.nextUpdate
import com.lifecost.app.sync.Mappers.nowIso
import com.lifecost.app.sync.SyncEngine
import com.lifecost.app.sync.temporaryId
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * 统一仓储：UI 层只调这里。所有写操作先落本地库（离线可用），
 * 标记 pendingSync = 1，之后由 SyncEngine 推送。
 * 账户余额展示 = 本地流水实时汇总 + 初始余额（不依赖服务器下发）。
 */
class Repository(
    private val api: ApiService,
    private val db: AppDatabase,
    private val tokenStore: LedgerSession,
    internal val owner: Long,
    private val retryWhenConnected: (Long) -> Unit = {},
) {
    private val txDao = db.transactionDao()
    private val accountDao = db.accountDao()
    private val categoryDao = db.categoryDao()
    private val itemCategoryDao = db.itemCategoryDao()
    private val itemDao = db.itemDao()
    private val itemCheckDao = db.itemCheckDao()

    private fun auth(): String {
        val token = tokenStore.token
        check(token.isNotEmpty() && tokenStore.userId == owner) { "请重新登录" }
        return "Bearer $token"
    }

    suspend fun inspectQrLogin(id: String): Result<com.lifecost.app.net.QrLoginInfo> = runCatching {
        val response = api.inspectQrLogin(auth(), com.lifecost.app.net.QrLoginRequest(id))
        check(response.code == 0) { response.msg }
        response.data ?: error("扫码授权信息为空")
    }

    suspend fun decideQrLogin(id: String, approve: Boolean): Result<com.lifecost.app.net.QrLoginInfo> = runCatching {
        val response = api.decideQrLogin(auth(), com.lifecost.app.net.QrLoginDecision(id, approve))
        check(response.code == 0) { response.msg }
        response.data ?: error("扫码授权结果为空")
    }

    suspend fun logout() {
        if (tokenStore.userId != owner) return
        val session = tokenStore.token
        tokenStore.clear()
        try {
            api.logout("Bearer $session")
        } catch (_: java.io.IOException) {
            return
        }
    }

    suspend fun changePassword(currentPassword: String, newPassword: String) {
        val session = auth()
        val response = api.changePassword(session, PasswordChange(currentPassword, newPassword))
        check(response.code == 0 && response.data?.reloginRequired == true) { response.msg }
        if (tokenStore.userId == owner && session == "Bearer ${tokenStore.token}") tokenStore.clear()
    }

    private val budgetLock = Mutex()

    fun cachedBudget(month: String): Double? = tokenStore.cachedBudget(owner, month)

    suspend fun budget(month: String, update: BudgetUpdate? = null): Double? = budgetLock.withLock {
        val result = if (update == null) api.budget(auth(), month) else api.setBudget(auth(), month, update)
        val budget = result.data
        check(result.code == 0 && budget != null && budget.month == month) { "无法确认预算" }
        tokenStore.saveBudget(owner, month, budget.amount)
        budget.amount
    }

    // ---------- 账户（本地优先） ----------
    fun observeAccounts(): Flow<List<AccountEntity>> = accountDao.observeAll()

    suspend fun addAccount(name: String, type: String, initialBalance: Double) = db.withTransaction {
        val ts = nowIso()
        accountDao.insert(
            AccountEntity(
                id = temporaryId { accountDao.getById(it) != null },
                name = name.trim(), type = type, initialBalance = initialBalance,
                createdAt = ts, updatedAt = ts, syncId = newSyncId("local-acct"), pendingSync = 1,
            )
        )
    }

    suspend fun deleteAccount(id: Int) {
        accountDao.softDelete(id, nowIso())
    }

    suspend fun renameAccount(id: Int, name: String): Boolean = db.withTransaction {
        val account = accountDao.getById(id) ?: return@withTransaction false
        val trimmed = name.trim()
        if (account.pendingSync != 1 || account.isDeleted != 0 || trimmed.isBlank() ||
            accountDao.getAll().any { it.name == trimmed }) return@withTransaction false
        accountDao.upsertAll(listOf(account.copy(name = trimmed, updatedAt = nextUpdate(account.updatedAt))))
        true
    }

    // ---------- 分类 ----------
    fun observeCategories(): Flow<List<CategoryEntity>> = categoryDao.observeAll()

    suspend fun renameCategory(id: Int, name: String): Boolean = db.withTransaction {
        val category = categoryDao.getById(id) ?: return@withTransaction false
        val trimmed = name.trim()
        if (category.pendingSync != 1 || category.isDeleted != 0 || trimmed.isBlank() ||
            categoryDao.getAll().any { it.type == category.type && it.name == trimmed }) return@withTransaction false
        categoryDao.upsertAll(listOf(category.copy(name = trimmed, updatedAt = nextUpdate(category.updatedAt))))
        true
    }

    suspend fun addCategory(name: String, type: String, color: String): Boolean {
        return try {
            db.withTransaction {
                val ts = nowIso()
                categoryDao.insert(
                    CategoryEntity(
                        id = temporaryId { categoryDao.getById(it) != null },
                        name = name.trim(), type = type, color = color,
                        createdAt = ts, updatedAt = ts, syncId = newSyncId("local-cat"), pendingSync = 1,
                    )
                )
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            false
        }
    }

    internal val billImports = BillImportStore(db, tokenStore, owner)

    // ---------- 交易（核心：离线记账） ----------
    fun observeTransactions(
        start: String?, end: String?, accountId: Int, categoryId: Int, type: String?,
    ): Flow<List<TxWithInfo>> = txDao.query(start, end, accountId, categoryId, type)

    fun observeDeleted() = txDao.observeDeleted()

    suspend fun restore(entry: DeletedEntry): Boolean = db.withTransaction {
        if (entry.kind == "bill") {
            val row = txDao.getByLocalId(entry.localId) ?: return@withTransaction false
            if (row.syncId != entry.syncId || row.updatedAt != entry.updatedAt || row.isDeleted != 1 ||
                accountDao.getById(row.accountId)?.isDeleted != 0 ||
                categoryDao.getById(row.categoryId)?.let { it.isDeleted == 0 && it.type == row.type } != true
            ) return@withTransaction false
            txDao.upsertAll(listOf(row.copy(isDeleted = 0, pendingSync = 1, updatedAt = nextUpdate(row.updatedAt))))
        } else if (entry.kind == "item") {
            val row = itemDao.getByLocalId(entry.localId) ?: return@withTransaction false
            if (row.syncId != entry.syncId || row.updatedAt != entry.updatedAt || row.isDeleted != 1 ||
                itemCategoryDao.getById(row.categoryId)?.isDeleted != 0
            ) return@withTransaction false
            itemDao.upsertAll(listOf(row.copy(isDeleted = 0, pendingSync = 1, updatedAt = nextUpdate(row.updatedAt))))
        } else return@withTransaction false
        true
    }

    suspend fun addTransaction(
        accountId: Int, categoryId: Int, type: String,
        amount: Double, description: String, date: String,
        syncId: String = newSyncId(),
    ): Boolean {
        val ts = nowIso()
        return txDao.insertIfNew(
            TransactionEntity(
                syncId = syncId, accountId = accountId, categoryId = categoryId,
                type = type, amount = Math.round(amount * 100.0) / 100.0,
                description = description, date = date,
                createdAt = ts, updatedAt = ts, pendingSync = 1,
            )
        ) != -1L
    }

    suspend fun updateTransaction(localId: Long, accountId: Int, categoryId: Int, type: String, amount: Double, description: String, date: String) = db.withTransaction {
        val tx = txDao.getByLocalId(localId) ?: return@withTransaction
        if (tx.isDeleted != 0) return@withTransaction
        txDao.upsertAll(listOf(
            tx.copy(
                accountId = accountId, categoryId = categoryId, type = type,
                amount = Math.round(amount * 100.0) / 100.0,
                description = description, date = date,
                updatedAt = nextUpdate(tx.updatedAt), pendingSync = 1,
            )
        ))
    }

    suspend fun deleteTransaction(localId: Long) = db.withTransaction {
        val row = txDao.getByLocalId(localId) ?: return@withTransaction
        if (row.isDeleted == 0) txDao.softDelete(localId, nextUpdate(row.updatedAt))
    }

    // ---------- 统计（本地计算） ----------
    fun monthSummary(start: String, end: String) = txDao.monthSummary(start, end)

    fun byCategory(type: String, start: String, end: String) =
        txDao.byCategory(type, start, end)

    // ---------- 库存（离线优先） ----------
    fun observeItemCategories(): Flow<List<ItemCategoryEntity>> = itemCategoryDao.observeAll()

    suspend fun renameItemCategory(id: Int, name: String): Boolean = db.withTransaction {
        val category = itemCategoryDao.getById(id) ?: return@withTransaction false
        val trimmed = name.trim()
        if (category.pendingSync != 1 || category.isDeleted != 0 || trimmed.isBlank() ||
            itemCategoryDao.getAll().any { it.name == trimmed }) return@withTransaction false
        itemCategoryDao.upsertAll(listOf(category.copy(name = trimmed, updatedAt = nextUpdate(category.updatedAt))))
        true
    }

    fun observeItems(): Flow<List<ItemWithInfo>> = itemDao.observeAll()

    suspend fun addItemCategory(name: String, icon: String, color: String): Boolean {
        return try {
            db.withTransaction {
                val ts = nowIso()
                itemCategoryDao.insert(
                    ItemCategoryEntity(
                        id = temporaryId { itemCategoryDao.getById(it) != null },
                        name = name.trim(), icon = icon, color = color,
                        createdAt = ts, updatedAt = ts, syncId = newSyncId("local-icat"), pendingSync = 1,
                    )
                )
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            false
        }
    }

    suspend fun addItem(
        categoryId: Int, name: String, quantity: Double, unit: String,
        location: String, expireDate: String?, threshold: Double, note: String,
    ) {
        val ts = nowIso()
        itemDao.insert(
            ItemEntity(
                syncId = newSyncId(), categoryId = categoryId, name = name.trim(),
                quantity = quantity, unit = unit.ifBlank { "个" },
                location = location, expireDate = expireDate, threshold = threshold, note = note,
                createdAt = ts, updatedAt = ts, pendingSync = 1,
            )
        )
    }

    suspend fun updateItem(
        localId: Long, categoryId: Int, name: String, quantity: Double, unit: String,
        location: String, expireDate: String?, threshold: Double, note: String,
    ) = db.withTransaction {
        val item = itemDao.getByLocalId(localId) ?: return@withTransaction
        if (item.isDeleted != 0) return@withTransaction
        itemDao.upsertAll(listOf(
            item.copy(
                categoryId = categoryId, name = name.trim(), quantity = quantity,
                unit = unit.ifBlank { "个" }, location = location, expireDate = expireDate,
                threshold = threshold, note = note, updatedAt = nextUpdate(item.updatedAt), pendingSync = 1,
            )
        ))
    }

    suspend fun deleteItem(localId: Long) = db.withTransaction {
        val row = itemDao.getByLocalId(localId) ?: return@withTransaction
        if (row.isDeleted == 0) itemDao.softDelete(localId, nextUpdate(row.updatedAt))
    }

    /** 盘点：更新物品当前数量 + 写入盘点记录 */
    suspend fun checkItem(localId: Long, quantity: Double, date: String) = db.withTransaction {
        val item = itemDao.getByLocalId(localId) ?: return@withTransaction
        if (item.isDeleted != 0) return@withTransaction
        val ts = nextUpdate(item.updatedAt)
        itemDao.insert(item.copy(quantity = quantity, updatedAt = ts, pendingSync = 1))
        itemCheckDao.insert(
            ItemCheckEntity(
                syncId = newSyncId("chk"), itemId = if (item.id > 0) item.id else -localId.toInt(), date = date, quantity = quantity,
                createdAt = ts, pendingSync = 1,
            )
        )
    }

    suspend fun itemCheckHistory(itemId: Int): List<ItemCheckEntity> = itemCheckDao.getByItem(itemId)

    /** 库存提醒：临期(30天)/过期/低库存（本地计算，offline 可用） */
    suspend fun inventoryAlerts(): InventoryAlerts {
        val items = itemDao.allActive()
        val today = LocalDate.now()
        val expired = mutableListOf<ItemEntity>()
        val expiring = mutableListOf<ItemEntity>()
        val lowStock = mutableListOf<ItemEntity>()
        for (it in items) {
            it.expireDate?.let { dateStr ->
                try {
                    val d = LocalDate.parse(dateStr)
                    val diffDays = java.time.temporal.ChronoUnit.DAYS.between(today, d)
                    if (diffDays < 0) expired.add(it)
                    else if (diffDays <= 30) expiring.add(it)
                } catch (e: Exception) { /* 非法日期忽略 */ }
            }
            if (it.threshold > 0 && it.quantity <= it.threshold) lowStock.add(it)
        }
        return InventoryAlerts(items.size, expired, expiring, lowStock)
    }

    data class InventoryAlerts(
        val total: Int,
        val expired: List<ItemEntity>,
        val expiring: List<ItemEntity>,
        val lowStock: List<ItemEntity>,
    )

    // ---------- 同步 ----------
    private val syncEngine = SyncEngine(api, db, tokenStore, owner)
    suspend fun fullSync(): SyncEngine.SyncResult = checkRetry(syncEngine.fullSync())
    suspend fun incrementalSync(): SyncEngine.SyncResult = checkRetry(syncEngine.incrementalSync())

    private suspend fun checkRetry(result: SyncEngine.SyncResult): SyncEngine.SyncResult {
        if (result is SyncEngine.SyncResult.Failure && result.retryable && owner == tokenStore.userId && pendingCount() > 0) {
            retryWhenConnected(owner)
        }
        return result
    }

    /** 本地待同步（离线队列）数量 */
    fun observePendingCount() = txDao.observePendingCount()
    suspend fun pendingCount(): Int = observePendingCount().first()
}
