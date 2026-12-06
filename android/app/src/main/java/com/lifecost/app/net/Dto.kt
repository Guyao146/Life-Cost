package com.lifecost.app.net

import kotlinx.serialization.Serializable

// ---------- 通用响应 ----------
@Serializable
data class ApiEnvelope<T>(
    val code: Int = 0,
    val msg: String = "success",
    val data: T? = null,
)

// ---------- 认证 ----------
@Serializable
data class AuthRequest(val email: String, val password: String)

@Serializable
data class AuthData(val token: String = "", val userId: Long = 0)

// ---------- 实体（与后端 JSON 一致，字段可空以容错） ----------
@Serializable
data class AccountDto(
    val id: Int = 0,
    val name: String = "",
    val type: String = "cash",
    val balance: Double? = null,
    val initial_balance: Double? = null,
    val is_deleted: Int = 0,
    val created_at: String = "",
    val updated_at: String = "",
)

@Serializable
data class CategoryDto(
    val id: Int = 0,
    val name: String = "",
    val type: String = "expense",
    val color: String = "#64748b",
    val is_deleted: Int = 0,
    val created_at: String = "",
    val updated_at: String = "",
)

@Serializable
data class TransactionDto(
    val id: Int = 0,
    val sync_id: String = "",
    val account_id: Int = 0,
    val category_id: Int = 0,
    val type: String = "expense",
    val amount: Double = 0.0,
    val description: String? = null,
    val date: String = "",
    val is_deleted: Int = 0,
    val created_at: String = "",
    val updated_at: String = "",
    val account_name: String? = null,
    val category_name: String? = null,
    val category_color: String? = null,
)

// ---------- 同步 ----------
@Serializable
data class SyncData(
    val server_time: String = "",
    val accounts: List<AccountDto> = emptyList(),
    val categories: List<CategoryDto> = emptyList(),
    val transactions: List<TransactionDto> = emptyList(),
    val itemCategories: List<ItemCategoryDto> = emptyList(),
    val items: List<ItemDto> = emptyList(),
    val itemChecks: List<ItemCheckDto> = emptyList(),
)

@Serializable
data class PullRequest(val last_sync_time: String)

@Serializable
data class PushRequest(
    val transactions: List<TransactionDto> = emptyList(),
    val accounts: List<AccountDto> = emptyList(),
    val categories: List<CategoryDto> = emptyList(),
    val itemCategories: List<ItemCategoryDto> = emptyList(),
    val items: List<ItemDto> = emptyList(),
    val itemChecks: List<ItemCheckDto> = emptyList(),
)

@Serializable
data class PushResult(
    val server_time: String = "",
    val accepted: Int = 0,
    val conflicts: Int = 0,
    val errors: List<PushError> = emptyList(),
)

@Serializable
data class PushError(val sync_id: String? = null, val error: String? = null)

// ---------- 交易写入 ----------
@Serializable
data class TxUpsert(
    val sync_id: String,
    val account_id: Int,
    val category_id: Int,
    val type: String,
    val amount: Double,
    val description: String = "",
    val date: String,
)

// ---------- 物品 ----------
@Serializable
data class ItemCategoryDto(
    val id: Int = 0,
    val name: String = "",
    val icon: String = "📦",
    val color: String = "#64748b",
    val is_deleted: Int = 0,
    val created_at: String = "",
    val updated_at: String = "",
)

@Serializable
data class ItemDto(
    val id: Int = 0,
    val sync_id: String = "",
    val category_id: Int = 0,
    val name: String = "",
    val quantity: Double = 0.0,
    val unit: String = "个",
    val location: String = "",
    val expire_date: String? = null,
    val threshold: Double = 0.0,
    val note: String = "",
    val is_deleted: Int = 0,
    val created_at: String = "",
    val updated_at: String = "",
    val category_name: String? = null,
    val category_icon: String? = null,
    val category_color: String? = null,
)

@Serializable
data class ItemCheckDto(
    val id: Int = 0,
    val sync_id: String = "",
    val item_id: Int = 0,
    val date: String = "",
    val quantity: Double = 0.0,
    val note: String = "",
    val created_at: String = "",
)

// ---------- 服务器地址校验 ----------
@Serializable
data class PingData(val code: Int = 0)
