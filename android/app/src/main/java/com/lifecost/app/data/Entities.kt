package com.lifecost.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 账户。与后端 accounts 表字段一致；balance 由后端实时计算下发。
 * 离线新增的账户 pendingSync = 1，同步时推送到服务器。
 */
@Entity(
    tableName = "accounts",
    indices = [Index(value = ["syncId"], unique = true)]
)
data class AccountEntity(
    @PrimaryKey val id: Int,          // 服务器 id；离线新建时用负数本地 id
    val name: String,
    val type: String = "cash",
    val balance: Double = 0.0,
    val initialBalance: Double = 0.0,
    val isDeleted: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val syncId: String,
    val pendingSync: Int = 0,         // 1 = 本地改动未推送到服务器
)

@Entity(
    tableName = "categories",
    indices = [Index(value = ["syncId"], unique = true)]
)
data class CategoryEntity(
    @PrimaryKey val id: Int,          // 服务器 id；离线新建时用负数本地 id
    val name: String,
    val type: String,                 // income | expense
    val color: String = "#64748b",
    val isDeleted: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val syncId: String,
    val pendingSync: Int = 0,
)

@Entity(
    tableName = "transactions",
    indices = [
        Index(value = ["syncId"], unique = true),
        Index(value = ["userId", "date"]),
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val userId: Long = 1,             // 单用户应用，恒为 1
    val id: Int = 0,                  // 服务器 id；离线新增为 0
    val syncId: String,
    val accountId: Int,
    val categoryId: Int,
    val type: String,                 // income | expense
    val amount: Double,
    val description: String = "",
    val date: String,                 // YYYY-MM-DD
    val isDeleted: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val pendingSync: Int = 0,         // 1 = 待推送
)
