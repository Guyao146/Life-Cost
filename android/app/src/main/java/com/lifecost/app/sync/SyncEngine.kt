package com.lifecost.app.sync

import androidx.room.withTransaction
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.SyncSession
import com.lifecost.app.net.SyncApi
import com.lifecost.app.net.PullRequest
import com.lifecost.app.net.PushRequest
import com.lifecost.app.net.PushResult
import com.lifecost.app.net.SyncData
import com.lifecost.app.sync.Mappers.toDto
import com.lifecost.app.sync.Mappers.toEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

class SyncEngine(
    private val api: SyncApi,
    private val db: AppDatabase,
    private val tokenStore: SyncSession,
    private val owner: Long,
) {
    private val transactions = db.transactionDao()
    private val items = db.itemDao()
    private val checks = db.itemCheckDao()
    private val metadata = MetadataSync(db)
    private var legacyChecked = false

    companion object {
        private val lock = Mutex()
        private const val EPOCH = "1970-01-01T00:00:00.000Z"
    }

    sealed class SyncResult {
        data class Success(val pulled: Int, val pushed: Int) : SyncResult()
        data class Failure(val message: String, val retryable: Boolean = false) : SyncResult()
    }

    suspend fun fullSync() = sync(true)
    suspend fun incrementalSync() = sync(false)

    private suspend fun pull(auth: String, since: String): SyncData {
        val response = api.pull(auth, PullRequest(since))
        check(response.code == 0)
        return checkNotNull(response.data).also { check(it.server_time.isNotBlank()) }
    }

    private suspend fun snapshot(history: SyncData?): Pair<PushRequest, Boolean> = db.withTransaction {
        val movedPositiveId = metadata.prepare(history)
        if (!legacyChecked) {
            transactions.recoverUnsent()
            items.recoverUnsent()
            checks.recoverUnsent()
        }
        val accounts = db.accountDao().getPending().map { it.toDto() }
        val categories = db.categoryDao().getPending().map { it.toDto() }
        val itemCategories = db.itemCategoryDao().getPending().map { it.toDto() }
        val accountKeys = accounts.associate { it.id to it.sync_id }
        val categoryKeys = categories.associate { it.id to it.sync_id }
        val itemCategoryKeys = itemCategories.associate { it.id to it.sync_id }
        PushRequest(
            accounts = accounts, categories = categories, itemCategories = itemCategories,
            transactions = transactions.getPending().map { tx ->
                tx.toDto().copy(account_sync_id = accountKeys[tx.accountId], category_sync_id = categoryKeys[tx.categoryId])
            },
            items = items.getPending().map { item ->
                item.toDto().copy(category_sync_id = itemCategoryKeys[item.categoryId])
            },
            itemChecks = checks.getPending().map { check ->
                if (check.itemId >= 0) check.toDto() else {
                    val parent = items.getByLocalId(-check.itemId.toLong())
                    check.toDto().copy(item_id = parent?.id ?: 0, item_sync_id = parent?.syncId)
                }
            },
        ) to movedPositiveId
    }

    private suspend fun sync(full: Boolean): SyncResult = lock.withLock {
        val token = tokenStore.token
        fun sameSession() = owner == tokenStore.userId && token == tokenStore.token
        if (token.isBlank() || owner <= 0 || !sameSession()) return@withLock SyncResult.Failure("请重新登录")
        val auth = "Bearer $token"
        try {
            val history = if (!legacyChecked && metadata.needsVerification()) pull(auth, EPOCH) else null
            check(sameSession())
            val (batch, movedPositiveId) = snapshot(history)
            val sent = batch.accounts.size + batch.categories.size + batch.itemCategories.size +
                batch.transactions.size + batch.items.size + batch.itemChecks.size
            check(sameSession())
            val result = if (sent > 0) {
                val response = api.push(auth, batch)
                check(response.code == 0)
                checkNotNull(response.data)
            } else PushResult()
            check(sameSession())
            val since = if (full || history != null || movedPositiveId || result.conflicts > 0 || (sent > 0 && !result.receiptCursor)) {
                EPOCH
            } else tokenStore.lastSyncTime
            val data = if (history != null && sent == 0) history else pull(auth, since)
            val confirmed = db.withTransaction {
                check(sameSession())
                val count = merge(data, batch, result)
                check(sameSession())
                count
            }
            legacyChecked = true
            val missing = maxOf(result.errors.size, sent - confirmed)
            if (missing > 0) {
                SyncResult.Failure("$missing 条未同步，已保留在本机", retryable = result.errors.isEmpty())
            } else {
                if (sameSession()) tokenStore.lastSyncTime = data.server_time
                val pulled = data.accounts.size + data.categories.size + data.itemCategories.size +
                    data.transactions.size + data.items.size + data.itemChecks.size
                SyncResult.Success(pulled, result.accepted)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val retryable = error is java.io.IOException || error is HttpException && error.code() in 500..599
            SyncResult.Failure(when {
                error is HttpException && error.code() == 401 -> "登录已过期，请重新登录"
                error is java.io.IOException -> "离线，稍后重试"
                else -> "同步失败，已保留本地记录"
            }, retryable)
        }
    }

    private suspend fun merge(data: SyncData, batch: PushRequest, result: PushResult): Int {
        val ids = metadata.merge(data, batch, result)
        var confirmed = ids.count
        val rejectedKeys = result.errors.groupBy { it.kind }.mapValues { entry -> entry.value.map { it.sync_id }.toSet() }
        val receipts = result.receipts?.mapValues { it.value.toSet() }
        fun rejected(kind: String, key: String) = key in rejectedKeys[kind].orEmpty() || key in rejectedKeys[null].orEmpty()
        fun acknowledged(kind: String, key: String, matches: Boolean): Boolean {
            if (receipts == null) return matches && (result.accepted > 0 || result.conflicts > 0)
            return key in receipts[kind].orEmpty()
        }
        val sentTransactions = batch.transactions.associate { tx ->
            tx.sync_id to tx.copy(
                account_id = ids.accounts[tx.account_id] ?: tx.account_id,
                category_id = ids.categories[tx.category_id] ?: tx.category_id,
                account_sync_id = null, category_sync_id = null,
            )
        }
        val sentItems = batch.items.associate { item ->
            item.sync_id to item.copy(
                category_id = ids.itemCategories[item.category_id] ?: item.category_id,
                category_sync_id = null,
            )
        }
        val sentChecks = batch.itemChecks.associateBy { it.sync_id }
        val itemIds = mutableMapOf<String, Int>()
        for (remote in data.transactions) {
            if (remote.sync_id.isBlank() || remote.id <= 0 || rejected("transactions", remote.sync_id)) continue
            val local = transactions.getBySyncId(remote.sync_id)
            val incoming = remote.toEntity().copy(localId = local?.localId ?: 0)
            if (local != null) {
                if (local.updatedAt > incoming.updatedAt || (local.id != 0 && local.id != incoming.id)) continue
                if (local.pendingSync == 1) {
                    if (local.toDto() != sentTransactions[local.syncId] ||
                        local.accountId <= 0 || local.categoryId <= 0) continue
                    val matches = local.copy(id = incoming.id, pendingSync = 0) == incoming
                    if (!acknowledged("transactions", local.syncId, matches) ||
                        (!matches && local.updatedAt == incoming.updatedAt)) continue
                    confirmed++
                }
            }
            transactions.insert(incoming)
        }
        for (remote in data.items) {
            if (remote.sync_id.isBlank() || remote.id <= 0 || rejected("items", remote.sync_id)) continue
            val local = items.getBySyncId(remote.sync_id)
            val incoming = remote.toEntity().copy(localId = local?.localId ?: 0)
            if (local != null) {
                if (local.updatedAt > incoming.updatedAt || (local.id != 0 && local.id != incoming.id)) continue
                if (local.pendingSync == 1) {
                    if (local.toDto() != sentItems[local.syncId] || local.categoryId <= 0) continue
                    val matches = local.copy(id = incoming.id, pendingSync = 0) == incoming
                    if (!acknowledged("items", local.syncId, matches) ||
                        (!matches && local.updatedAt == incoming.updatedAt)) continue
                    confirmed++
                }
            }
            val localId = items.insert(incoming)
            itemIds[remote.sync_id] = remote.id
            checks.resolveParent(-localId.toInt(), remote.id)
        }
        for (remote in data.itemChecks) {
            if (remote.sync_id.isBlank() || remote.item_id <= 0 || rejected("itemChecks", remote.sync_id)) continue
            val local = checks.getBySyncId(remote.sync_id)
            val incoming = remote.toEntity().copy(localId = local?.localId ?: 0)
            if (local != null) {
                val sent = sentChecks[local.syncId] ?: continue
                val parentId = sent.item_sync_id?.let { itemIds[it] } ?: sent.item_id
                if (local.pendingSync != 1 || !acknowledged("itemChecks", local.syncId, true) ||
                    local.toDto() != sent.copy(item_id = parentId, item_sync_id = null) ||
                    local.copy(pendingSync = 0) != incoming) continue
                confirmed++
            }
            checks.insert(incoming)
        }
        return confirmed
    }
}
