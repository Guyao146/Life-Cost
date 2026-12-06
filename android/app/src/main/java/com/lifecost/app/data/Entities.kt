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

/** 家庭物品分类 */
@Entity(
    tableName = "item_categories",
    indices = [Index(value = ["syncId"], unique = true)]
)
data class ItemCategoryEntity(
    @PrimaryKey val id: Int,          // 服务器 id；离线新建时用负数本地 id
    val name: String,
    val icon: String = "📦",
    val color: String = "#64748b",
    val isDeleted: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val syncId: String,
    val pendingSync: Int = 0,
)

/** 家庭物品 */
@Entity(
    tableName = "items",
    indices = [
        Index(value = ["syncId"], unique = true),
        Index(value = ["userId"]),
    ]
)
data class ItemEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val userId: Long = 1,
    val id: Int = 0,                  // 服务器 id；离线新增为 0
    val syncId: String,
    val categoryId: Int,
    val name: String,
    val quantity: Double,
    val unit: String = "个",
    val location: String = "",
    val expireDate: String? = null,   // YYYY-MM-DD
    val threshold: Double = 0.0,      // 低库存预警阈值
    val note: String = "",
    val isDeleted: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val pendingSync: Int = 0,
)

/** 盘点记录：insert-only，按 syncId 幂等去重 */
@Entity(
    tableName = "item_checks",
    indices = [
        Index(value = ["syncId"], unique = true),
        Index(value = ["itemId"]),
    ]
)
data class ItemCheckEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val userId: Long = 1,
    val syncId: String,
    val itemId: Int,
    val date: String,                 // 盘点日期
    val quantity: Double,             // 实际盘点数量
    val note: String = "",
    val createdAt: String,
    val pendingSync: Int = 0,
)
