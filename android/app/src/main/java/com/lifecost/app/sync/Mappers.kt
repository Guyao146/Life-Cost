package com.lifecost.app.sync

import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.TransactionEntity
import com.lifecost.app.net.AccountDto
import com.lifecost.app.net.CategoryDto
import com.lifecost.app.net.TransactionDto
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** 实体 <-> DTO 转换 + 公共工具 */
object Mappers {
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }

    fun nowIso(): String = isoFormat.format(Date())

    fun newSyncId(prefix: String = "android"): String =
        "$prefix-${UUID.randomUUID()}"

    // ---- Transaction ----
    fun TransactionEntity.toDto() = TransactionDto(
        id = id, sync_id = syncId, account_id = accountId, category_id = categoryId,
        type = type, amount = amount, description = description, date = date,
        is_deleted = isDeleted, created_at = createdAt, updated_at = updatedAt,
    )

    fun TransactionDto.toEntity(pending: Int = 0) = TransactionEntity(
        id = id, syncId = sync_id, accountId = account_id, categoryId = category_id,
        type = type, amount = amount, description = description ?: "", date = date,
        isDeleted = is_deleted, createdAt = created_at, updatedAt = updated_at,
        pendingSync = pending,
    )

    // ---- Account ----
    fun AccountEntity.toDto() = AccountDto(
        id = id, name = name, type = type, balance = balance,
        initial_balance = initialBalance, is_deleted = isDeleted,
        created_at = createdAt, updated_at = updatedAt,
    )

    fun AccountDto.toEntity(pending: Int = 0) = AccountEntity(
        id = id, name = name, type = type, balance = balance ?: 0.0,
        initialBalance = initial_balance ?: 0.0, isDeleted = is_deleted,
        createdAt = created_at, updatedAt = updated_at,
        syncId = newSyncId("acct"), // 后端账户无 sync_id 字段，本地生成仅作主键辅助
        pendingSync = pending,
    )

    // ---- Category ----
    fun CategoryEntity.toDto() = CategoryDto(
        id = id, name = name, type = type, color = color, is_deleted = isDeleted,
        created_at = createdAt, updated_at = updatedAt,
    )

    fun CategoryDto.toEntity(pending: Int = 0) = CategoryEntity(
        id = id, name = name, type = type, color = color, isDeleted = is_deleted,
        createdAt = created_at, updatedAt = updated_at,
        syncId = newSyncId("cat"),
        pendingSync = pending,
    )
}
