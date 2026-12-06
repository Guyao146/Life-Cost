package com.lifecost.app.sync

import android.util.Log
import com.lifecost.app.data.AccountDao
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.CategoryDao
import com.lifecost.app.data.ItemCategoryDao
import com.lifecost.app.data.ItemCheckDao
import com.lifecost.app.data.ItemDao
import com.lifecost.app.data.TokenStore
import com.lifecost.app.data.TransactionDao
import com.lifecost.app.net.ApiService
import com.lifecost.app.net.PullRequest
import com.lifecost.app.net.PushRequest
import com.lifecost.app.sync.Mappers.toDto
import com.lifecost.app.sync.Mappers.toEntity

/**
 * 同步引擎（离线优先 + LWW 冲突策略）
 *
 * 拉取：从服务器取 lastSyncTime 之后的所有变更（含软删除），本地按 updated_at LWW 合并；
 * 推送：把 pendingSync = 1 的本地变更推给服务器（服务器端同样 LWW）。
 * 全量同步：首次登录后 / 手动刷新时使用 /api/sync。
 */
class SyncEngine(
    private val api: ApiService,
    private val db: AppDatabase,
    private val tokenStore: TokenStore,
) {
    private val txDao: TransactionDao = db.transactionDao()
    private val accountDao: AccountDao = db.accountDao()
    private val categoryDao: CategoryDao = db.categoryDao()
    private val itemCategoryDao: ItemCategoryDao = db.itemCategoryDao()
    private val itemDao: ItemDao = db.itemDao()
    private val itemCheckDao: ItemCheckDao = db.itemCheckDao()
    private val auth: String get() = "Bearer " + tokenStore.token

    sealed class SyncResult {
        data class Success(val pulled: Int, val pushed: Int) : SyncResult()
        data class Failure(val message: String) : SyncResult()
    }

    /** 登录后首次 / 手动"刷新"：全量对齐 + 推送本地待同步项 */
    suspend fun fullSync(): SyncResult {
        return try {
            pushPending()
            val resp = api.fullSync(auth)
            val data = resp.data ?: return SyncResult.Failure("服务器返回为空")
            mergeFromServer(
                data.accounts.map { it.toEntity() },
                data.categories.map { it.toEntity() },
                data.transactions.map { it.toEntity() },
                data.itemCategories.map { it.toEntity() },
                data.items.map { it.toEntity() },
                data.itemChecks.map { it.toEntity() },
            )
            tokenStore.lastSyncTime = data.server_time
            SyncResult.Success(pulled = data.transactions.size, pushed = 0)
        } catch (e: Exception) {
            Log.w("SyncEngine", "fullSync failed", e)
            SyncResult.Failure(friendlyMessage(e))
        }
    }

    /** 增量同步：pull 变更 -> push 待同步 -> 记录时间 */
    suspend fun incrementalSync(): SyncResult {
        return try {
            pushPending()

            val pullResp = api.pull(auth, PullRequest(tokenStore.lastSyncTime))
            val data = pullResp.data ?: return SyncResult.Failure("服务器返回为空")

            var pulled = 0
            if (data.accounts.isNotEmpty() || data.categories.isNotEmpty() || data.transactions.isNotEmpty()
                || data.itemCategories.isNotEmpty() || data.items.isNotEmpty() || data.itemChecks.isNotEmpty()) {
                mergeFromServer(
                    data.accounts.map { it.toEntity() },
                    data.categories.map { it.toEntity() },
                    data.transactions.map { it.toEntity() },
                    data.itemCategories.map { it.toEntity() },
                    data.items.map { it.toEntity() },
                    data.itemChecks.map { it.toEntity() },
                )
                pulled = data.transactions.size + data.items.size
            }

            // 拉取后可能有新的待推送项（LWW 输掉的部分已保留 pending），再推一次
            pushPending()
            tokenStore.lastSyncTime = data.server_time
            SyncResult.Success(pulled = pulled, pushed = 0)
        } catch (e: Exception) {
            Log.w("SyncEngine", "incrementalSync failed", e)
            SyncResult.Failure(friendlyMessage(e))
        }
    }

    /** 把本地 pendingSync=1 的数据推送到服务器 */
    private suspend fun pushPending() {
        val pendingTxs = txDao.getPending()
        val pendingAccounts = accountDao.getPending()
        val pendingCategories = categoryDao.getPending()
        val pendingItemCats = itemCategoryDao.getPending()
        val pendingItems = itemDao.getPending()
        val pendingChecks = itemCheckDao.getPending()
        if (pendingTxs.isEmpty() && pendingAccounts.isEmpty() && pendingCategories.isEmpty()
            && pendingItemCats.isEmpty() && pendingItems.isEmpty() && pendingChecks.isEmpty()) return

        val resp = api.push(
            auth,
            PushRequest(
                transactions = pendingTxs.map { it.toDto() },
                accounts = pendingAccounts.map { it.toDto() },
                categories = pendingCategories.map { it.toDto() },
                itemCategories = pendingItemCats.map { it.toDto() },
                items = pendingItems.map { it.toDto() },
                itemChecks = pendingChecks.map { it.toDto() },
            ),
        )
        resp.data ?: return
        txDao.clearPending()
        accountDao.clearPending()
        categoryDao.clearPending()
        itemCategoryDao.clearPending()
        itemDao.clearPending()
        itemCheckDao.clearPending()
    }

    /**
     * 服务器数据合并进本地（LWW：updated_at 新者胜）。
     * 服务器 id > 0 直接按 id upsert；本地负 id 的临时记录被服务器正式 id 替换。
     */
    private suspend fun mergeFromServer(
        accounts: List<com.lifecost.app.data.AccountEntity>,
        categories: List<com.lifecost.app.data.CategoryEntity>,
        transactions: List<com.lifecost.app.data.TransactionEntity>,
        itemCategories: List<com.lifecost.app.data.ItemCategoryEntity>,
        items: List<com.lifecost.app.data.ItemEntity>,
        itemChecks: List<com.lifecost.app.data.ItemCheckEntity>,
    ) {
        // ---- 账户 ----
        for (server in accounts) {
            val local = accountDao.getById(server.id)
            if (local == null || server.updatedAt > local.updatedAt) {
                accountDao.insert(server.copy(pendingSync = 0))
            }
        }
        // 本地离线新建的账户（负 id，pending）若服务器已有同名账户则对齐
        val serverActiveAccounts = accounts.filter { it.isDeleted == 0 }
        for (localPending in accountDao.getPending().filter { it.id < 0 }) {
            val match = serverActiveAccounts.find { it.name == localPending.name }
            if (match != null) accountDao.insert(match.copy(pendingSync = 0))
        }

        // ---- 分类 ----
        for (server in categories) {
            val local = categoryDao.getAll().find { it.id == server.id }
            if (local == null || server.updatedAt > local.updatedAt) {
                categoryDao.insert(server.copy(pendingSync = 0))
            }
        }
        val serverActiveCategories = categories.filter { it.isDeleted == 0 }
        for (localPending in categoryDao.getPending().filter { it.id < 0 }) {
            val match = serverActiveCategories.find { it.name == localPending.name && it.type == localPending.type }
            if (match != null) categoryDao.insert(match.copy(pendingSync = 0))
        }

        // ---- 物品分类 ----
        for (server in itemCategories) {
            val local = itemCategoryDao.getAll().find { it.id == server.id }
            if (local == null || server.updatedAt > local.updatedAt) {
                itemCategoryDao.insert(server.copy(pendingSync = 0))
            }
        }
        val serverActiveItemCats = itemCategories.filter { it.isDeleted == 0 }
        for (localPending in itemCategoryDao.getPending().filter { it.id < 0 }) {
            val match = serverActiveItemCats.find { it.name == localPending.name }
            if (match != null) itemCategoryDao.insert(match.copy(pendingSync = 0))
        }

        // ---- 交易 ----
        for (server in transactions) {
            val local = txDao.getBySyncId(server.syncId)
            if (local == null) {
                txDao.upsertAll(listOf(server.copy(localId = 0, pendingSync = 0)))
            } else if (server.updatedAt > local.updatedAt || (server.isDeleted == 1 && local.pendingSync == 0)) {
                // 服务器版本更新（或本地未改动的记录被别处删除）→ 采纳服务器
                txDao.upsertAll(listOf(server.copy(localId = local.localId, pendingSync = 0)))
            }
            // else: 本地版本更新或相同 → 保留本地（本地 pending 的会被推送）
        }

        // ---- 物品 ----
        for (server in items) {
            val local = itemDao.getBySyncId(server.syncId)
            if (local == null) {
                itemDao.upsertAll(listOf(server.copy(localId = 0, pendingSync = 0)))
            } else if (server.updatedAt > local.updatedAt || (server.isDeleted == 1 && local.pendingSync == 0)) {
                itemDao.upsertAll(listOf(server.copy(localId = local.localId, pendingSync = 0)))
            }
        }

        // ---- 盘点记录（insert-only：仅按 syncId 去重，无 LWW） ----
        for (server in itemChecks) {
            val exists = itemCheckDao.getByItem(server.itemId).any { it.syncId == server.syncId }
            if (!exists) {
                itemCheckDao.insert(server.copy(localId = 0, pendingSync = 0))
            }
        }
    }

    private fun friendlyMessage(e: Exception): String = when {
        e.message?.contains("Failed to connect", true) == true ||
            e.message?.contains("ECONNREFUSED", true) == true ||
            e.message?.contains("timeout", true) == true ||
            e.message?.contains("Unable to resolve", true) == true ->
            "无法连接服务器，请检查网络和服务器地址"
        e.message?.contains("401", true) == true -> "登录已过期，请重新登录"
        else -> "同步失败：${e.message ?: "未知错误"}"
    }
}
