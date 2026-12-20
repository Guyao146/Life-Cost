package com.lifecost.app.sync

import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.PushRequest
import com.lifecost.app.net.TransactionDto
import kotlinx.serialization.encodeToString

internal val PushRequest.recordCount: Int
    get() = accounts.size + categories.size + itemCategories.size + transactions.size + items.size + itemChecks.size

// 只有同一请求中的元数据才能按 sync_id 引用。后续批次只能使用拉取、校验后落库的映射。
internal fun TransactionDto.resolveReferences(ids: RemappedIds): TransactionDto? {
    if (account_sync_id == null && category_sync_id == null) return this
    val account = if (account_sync_id == null) account_id else ids.accounts[account_id] ?: return null
    val category = if (category_sync_id == null) category_id else ids.categories[category_id] ?: return null
    return copy(account_id = account, category_id = category, account_sync_id = null, category_sync_id = null)
}

private const val MAX_PUSH_BYTES = 1024 * 1024 // Fastify 默认请求体上限

private inline fun <reified T> T.jsonBytes() = ApiFactory.json.encodeToString(this).encodeToByteArray().size

/** 从一次快照顺序取交易，账户、分类、物品和盘点仍作为整体随首批提交。 */
internal class PushBatches(private val snapshot: PushRequest) {
    private var offset = 0
    var hasOversizedRow = false
        private set

    fun next(firstBatchIds: RemappedIds?): PushRequest? {
        if (firstBatchIds != null && offset == snapshot.transactions.size) return null
        val base = if (firstBatchIds == null) snapshot.copy(transactions = emptyList()) else PushRequest()
        // Retrofit 使用相同的紧凑 JSON，空数组的 [] 已计入，只需再算每行 UTF-8 字节和逗号。
        var remaining = MAX_PUSH_BYTES - base.jsonBytes()
        check(remaining >= 0)
        val rows = mutableListOf<TransactionDto>()
        while (offset < snapshot.transactions.size) {
            val original = snapshot.transactions[offset]
            val row = if (firstBatchIds == null) original else original.resolveReferences(firstBatchIds)
            if (row != null) {
                val bytes = row.jsonBytes() + if (rows.isEmpty()) 0 else 1
                if (bytes > remaining) {
                    if (rows.isNotEmpty() || base.recordCount > 0) break
                    // 单行装不进空请求，保留在本机，避免阻塞其余交易。
                    hasOversizedRow = true
                } else {
                    rows.add(row)
                    remaining -= bytes
                }
            }
            offset++
        }
        // 即使没有待推送的记录，首轮也要正常拉取。
        if (rows.isEmpty() && firstBatchIds != null) return null
        return base.copy(transactions = rows)
    }
}
