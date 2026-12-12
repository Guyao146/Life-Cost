package com.lifecost.app.sync

import com.lifecost.app.data.AppDatabase
import com.lifecost.app.net.AccountDto
import com.lifecost.app.net.CategoryDto
import com.lifecost.app.net.ItemCategoryDto
import com.lifecost.app.net.MetadataDto
import com.lifecost.app.net.PushRequest
import com.lifecost.app.net.PushResult
import com.lifecost.app.net.SyncData
import com.lifecost.app.sync.Mappers.toDto
import com.lifecost.app.sync.Mappers.toEntity
import kotlin.random.Random

internal suspend fun temporaryId(inUse: suspend (Int) -> Boolean): Int {
    while (true) {
        val candidate = Random.nextInt(-Int.MAX_VALUE, 0)
        if (!inUse(candidate)) return candidate
    }
}

internal data class RemappedIds(
    val accounts: Map<Int, Int>,
    val categories: Map<Int, Int>,
    val itemCategories: Map<Int, Int>,
) {
    val count get() = accounts.size + categories.size + itemCategories.size
}

private data class LocalMetadata<out Record : MetadataDto>(val row: Record, val pending: Int)

private val legacyKey = Regex("(acct|cat|icat)-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

private fun LocalMetadata<*>.needsVerification() =
    row.id > 0 && pending == 0 && row.is_deleted == 0 && legacyKey.matches(row.sync_id.orEmpty())

private class MetadataTable<Record : MetadataDto>(
    private val kind: String,
    private val read: suspend () -> List<LocalMetadata<Record>>,
    private val move: suspend (Int, Int) -> Unit,
    private val save: suspend (List<Record>) -> Unit,
) {
    suspend fun needsVerification() = read().any { it.needsVerification() }

    suspend fun prepare(history: List<Record>?): Boolean {
        val existing = history?.associateBy { it.id }
        val rows = read()
        val used = rows.mapTo(mutableSetOf()) { it.row.id }
        var movedPositiveId = false
        for (local in rows) {
            val row = local.row
            if (row.id > 0) {
                if (row.is_deleted != 0) continue
                if (local.pending == 0) {
                    if (existing == null || !local.needsVerification()) continue
                    val remote = existing[row.id]
                    if (remote != null && (remote.sync_id == row.sync_id || remote.created_at == row.created_at)) continue
                }
            }
            if (row.id < 0 && local.pending == 1) continue
            val newId = if (row.id < 0) row.id else temporaryId { it in used }
            used.add(newId)
            move(row.id, newId)
            if (row.id > 0) movedPositiveId = true
        }
        return movedPositiveId
    }

    suspend fun merge(sent: List<Record>, pulled: List<Record>, result: PushResult): Map<Int, Int> {
        val rows = read()
        val byId = rows.associateBy { it.row.id }
        val byKey = rows.associateBy { it.row.sync_id }
        val submitted = sent.associateBy { it.sync_id }
        val rejected = result.errors.filter { it.kind == null || it.kind == kind }.map { it.sync_id }.toSet()
        val mappings = result.mappings.filter { it.kind == kind }
        val byServerId = mappings.groupBy { it.id }
        val bySyncId = mappings.groupBy { it.sync_id }
        val moves = mutableMapOf<Int, Int>()
        val updates = mutableListOf<Record>()
        for (remote in pulled) {
            check(remote.id > 0)
            val target = byId[remote.id]
            val key = remote.sync_id
            val receipt = byServerId[remote.id]
            if (receipt != null && (receipt.size != 1 || receipt.single().sync_id != key)) continue
            val source = byKey[key]
            if (source != null && source.pending == 1) {
                if (source.row.id >= 0 || target != null || source.row != submitted[key] ||
                    source.row.created_at != remote.created_at || key.isNullOrBlank() || key in rejected ||
                    bySyncId[key]?.singleOrNull()?.id != remote.id) continue
                move(source.row.id, remote.id)
                moves[source.row.id] = remote.id
            } else {
                if (source != null && source.row.id != remote.id) continue
                if (target != null && (target.pending == 1 || target.row.updated_at > remote.updated_at)) continue
                if (target != null && target.row.sync_id != key && !target.needsVerification() &&
                    !target.row.sync_id.orEmpty().startsWith("server:")) continue
            }
            updates.add(remote)
        }
        if (updates.isNotEmpty()) save(updates)
        return moves
    }
}

internal class MetadataSync(db: AppDatabase) {
    private val accounts = MetadataTable<AccountDto>(
        "accounts",
        { db.accountDao().getAll().map { LocalMetadata(it.toDto(), it.pendingSync) } },
        { oldId, newId ->
            db.accountDao().rekey(oldId, newId)
            db.transactionDao().remapAccount(oldId, newId)
        },
        { rows -> db.accountDao().upsertAll(rows.map { it.toEntity() }) },
    )
    private val categories = MetadataTable<CategoryDto>(
        "categories",
        { db.categoryDao().getAll().map { LocalMetadata(it.toDto(), it.pendingSync) } },
        { oldId, newId ->
            db.categoryDao().rekey(oldId, newId)
            db.transactionDao().remapCategory(oldId, newId)
        },
        { rows -> db.categoryDao().upsertAll(rows.map { it.toEntity() }) },
    )
    private val itemCategories = MetadataTable<ItemCategoryDto>(
        "itemCategories",
        { db.itemCategoryDao().getAll().map { LocalMetadata(it.toDto(), it.pendingSync) } },
        { oldId, newId ->
            db.itemCategoryDao().rekey(oldId, newId)
            db.itemDao().remapCategory(oldId, newId)
        },
        { rows -> db.itemCategoryDao().upsertAll(rows.map { it.toEntity() }) },
    )

    suspend fun needsVerification() =
        accounts.needsVerification() || categories.needsVerification() || itemCategories.needsVerification()

    suspend fun prepare(history: SyncData?): Boolean {
        val movedAccount = accounts.prepare(history?.accounts)
        val movedCategory = categories.prepare(history?.categories)
        val movedItemCategory = itemCategories.prepare(history?.itemCategories)
        return movedAccount || movedCategory || movedItemCategory
    }

    suspend fun merge(data: SyncData, batch: PushRequest, result: PushResult) = RemappedIds(
        accounts.merge(batch.accounts, data.accounts, result),
        categories.merge(batch.categories, data.categories, result),
        itemCategories.merge(batch.itemCategories, data.itemCategories, result),
    )
}
