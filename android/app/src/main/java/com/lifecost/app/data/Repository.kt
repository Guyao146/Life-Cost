package com.lifecost.app.data

import com.lifecost.app.net.ApiService
import com.lifecost.app.net.AuthRequest
import com.lifecost.app.sync.Mappers.newSyncId
import com.lifecost.app.sync.Mappers.nowIso
import com.lifecost.app.sync.SyncEngine
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

/**
 * 统一仓储：UI 层只调这里。所有写操作先落本地库（离线可用），
 * 标记 pendingSync = 1，之后由 SyncEngine 推送。
 * 账户余额展示 = 本地流水实时汇总 + 初始余额（不依赖服务器下发）。
 */
class Repository(
    private val api: ApiService,
    private val db: AppDatabase,
    private val tokenStore: TokenStore,
) {
    private val txDao = db.transactionDao()
    private val accountDao = db.accountDao()
    private val categoryDao = db.categoryDao()
    private val itemCategoryDao = db.itemCategoryDao()
    private val itemDao = db.itemDao()
    private val itemCheckDao = db.itemCheckDao()

    // ---------- 登录 ----------
    suspend fun login(serverUrl: String, email: String, password: String): Result<Unit> = runCatching {
        tokenStore.serverUrl = serverUrl
        val resp = api.login(AuthRequest(email, password))
        val data = resp.data ?: throw IllegalStateException(resp.msg)
        tokenStore.token = data.token
    }

    suspend fun register(serverUrl: String, email: String, password: String): Result<Unit> = runCatching {
        tokenStore.serverUrl = serverUrl
        val resp = api.register(AuthRequest(email, password))
        val data = resp.data ?: throw IllegalStateException(resp.msg)
        tokenStore.token = data.token
    }

    fun logout() = tokenStore.clear()

    // ---------- 账户（本地优先） ----------
    fun observeAccounts(): Flow<List<AccountEntity>> = accountDao.observeAll()

    suspend fun addAccount(name: String, type: String, initialBalance: Double) {
        val ts = nowIso()
        accountDao.insert(
            AccountEntity(
                id = -System.currentTimeMillis().toInt(), // 离线临时负 id
                name = name, type = type, initialBalance = initialBalance,
                createdAt = ts, updatedAt = ts, syncId = newSyncId("acct"), pendingSync = 1,
            )
        )
    }

    suspend fun deleteAccount(id: Int) {
        accountDao.softDelete(id, nowIso())
    }

    /**
     * 账户余额（本地计算）：初始余额 + 该账户全部有效流水净额。
     * 返回 Pair(账户列表, 是否有待同步项) 由 UI 组装。
     */
    suspend fun accountsWithLocalBalance(): List<AccountEntity> {
        val accounts = accountDao.getAll().filter { it.isDeleted == 0 }
        val allTx = txDao.getAllActive()
        return accounts.map { acct ->
            val delta = allTx.filter { it.accountId == acct.id }
                .sumOf { if (it.type == "income") it.amount else -it.amount }
            acct.copy(balance = Math.round((acct.initialBalance + delta) * 100.0) / 100.0)
        }
    }

    // ---------- 分类 ----------
    fun observeCategories(): Flow<List<CategoryEntity>> = categoryDao.observeAll()

    suspend fun addCategory(name: String, type: String, color: String): Boolean {
        return try {
            val ts = nowIso()
            categoryDao.insert(
                CategoryEntity(
                    id = -System.currentTimeMillis().toInt(),
                    name = name, type = type, color = color,
                    createdAt = ts, updatedAt = ts, syncId = newSyncId("cat"), pendingSync = 1,
                )
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---------- 交易（核心：离线记账） ----------
    fun observeTransactions(
        start: String?, end: String?, accountId: Int, categoryId: Int, type: String?,
    ): Flow<List<TxWithInfo>> = txDao.query(start, end, accountId, categoryId, type)

    suspend fun addTransaction(
        accountId: Int, categoryId: Int, type: String,
        amount: Double, description: String, date: String,
    ) {
        val ts = nowIso()
        txDao.insert(
            TransactionEntity(
                syncId = newSyncId(), accountId = accountId, categoryId = categoryId,
                type = type, amount = Math.round(amount * 100.0) / 100.0,
                description = description, date = date,
                createdAt = ts, updatedAt = ts, pendingSync = 1,
            )
        )
    }

    suspend fun updateTransaction(localId: Long, accountId: Int, categoryId: Int, type: String, amount: Double, description: String, date: String) {
        val tx = txDao.getByLocalId(localId) ?: return
        txDao.insert(
            tx.copy(
                accountId = accountId, categoryId = categoryId, type = type,
                amount = Math.round(amount * 100.0) / 100.0,
                description = description, date = date,
                updatedAt = nowIso(), pendingSync = 1,
            )
        )
    }

    suspend fun deleteTransaction(localId: Long) {
        txDao.softDelete(localId, nowIso())
    }

    // ---------- 统计（本地计算） ----------
    suspend fun monthSummary(start: String, end: String): SummaryRow = txDao.monthSummary(start, end)

    suspend fun byCategory(type: String, start: String, end: String): List<CategoryStatRow> =
        txDao.byCategory(type, start, end)

    // ---------- 库存（离线优先） ----------
    fun observeItemCategories(): Flow<List<ItemCategoryEntity>> = itemCategoryDao.observeAll()

    fun observeItems(): Flow<List<ItemWithInfo>> = itemDao.observeAll()

    suspend fun addItemCategory(name: String, icon: String, color: String): Boolean {
        return try {
            val ts = nowIso()
            itemCategoryDao.insert(
                ItemCategoryEntity(
                    id = -System.currentTimeMillis().toInt(),
                    name = name, icon = icon, color = color,
                    createdAt = ts, updatedAt = ts, syncId = newSyncId("icat"), pendingSync = 1,
                )
            )
            true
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

    suspend fun deleteItem(localId: Long) {
        itemDao.softDelete(localId, nowIso())
    }

    /** 盘点：更新物品当前数量 + 写入盘点记录 */
    suspend fun checkItem(localId: Long, quantity: Double, date: String) {
        val item = itemDao.getByLocalId(localId) ?: return
        val ts = nowIso()
        itemDao.insert(item.copy(quantity = quantity, updatedAt = ts, pendingSync = 1))
        itemCheckDao.insert(
            ItemCheckEntity(
                syncId = newSyncId("chk"), itemId = item.id, date = date, quantity = quantity,
                createdAt = ts, pendingSync = 1,
            )
        )
    }

    suspend fun itemCheckHistory(itemId: Int): List<ItemCheckEntity> = itemCheckDao.getByItem(itemId)

    /** 库存提醒：临期(30天)/过期/低库存（本地计算，offline 可用） */
    suspend fun inventoryAlerts(): InventoryAlerts {
        val items = itemDao.allActive()
        val today = LocalDate.now()
        val now = java.time.Instant.now().toEpochMilli()
        val expired = mutableListOf<ItemEntity>()
        val expiring = mutableListOf<ItemEntity>()
        val lowStock = mutableListOf<ItemEntity>()
        for (it in items) {
            it.expireDate?.let { dateStr ->
                try {
                    val d = LocalDate.parse(dateStr)
                    val diffDays = java.time.Duration.between(today, d).toDays()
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
    suspend fun fullSync(): SyncEngine.SyncResult = SyncEngine(api, db, tokenStore).fullSync()
    suspend fun incrementalSync(): SyncEngine.SyncResult = SyncEngine(api, db, tokenStore).incrementalSync()

    /** 本地待同步（离线队列）数量 */
    suspend fun pendingCount(): Int = txDao.getPending().size + accountDao.getPending().size + categoryDao.getPending().size + itemCategoryDao.getPending().size + itemDao.getPending().size + itemCheckDao.getPending().size
}
