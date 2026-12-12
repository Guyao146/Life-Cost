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

@Serializable
data class AuthStatus(val registrationOpen: Boolean = false)

@Serializable
data class PasswordChange(val currentPassword: String, val newPassword: String)

@Serializable
data class PasswordResult(val reloginRequired: Boolean)

@Serializable
data class MonthlyBudget(val month: String, val amount: Double?)

@Serializable
data class BudgetUpdate(val amount: Double?)

// ---------- 网页扫码授权 ----------
@Serializable
data class QrLoginRequest(val id: String)

@Serializable
data class QrLoginDecision(val id: String, val approve: Boolean)

@Serializable
data class QrLoginInfo(
    val status: String,
    val expiresAt: String,
    val verificationCode: String,
    val origin: String = "https://cost.mcylyr.cn",
    val browser: String = "网页浏览器",
)

// ---------- 实体（与后端 JSON 一致，字段可空以容错） ----------
interface MetadataDto {
    val id: Int
    val sync_id: String?
    val created_at: String
    val updated_at: String
    val is_deleted: Int
}

@Serializable
data class AccountDto(
    override val id: Int = 0,
    val name: String = "",
    val type: String = "cash",
    val balance: Double? = null,
    val initial_balance: Double? = null,
    override val is_deleted: Int = 0,
    override val created_at: String = "",
    override val updated_at: String = "",
    override val sync_id: String? = null,
) : MetadataDto

@Serializable
data class CategoryDto(
    override val id: Int = 0,
    val name: String = "",
    val type: String = "expense",
    val color: String = "#64748b",
    override val is_deleted: Int = 0,
    override val created_at: String = "",
    override val updated_at: String = "",
    override val sync_id: String? = null,
) : MetadataDto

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
    val account_sync_id: String? = null,
    val category_sync_id: String? = null,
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
    val receiptCursor: Boolean = false,
    val accepted: Int = 0,
    val conflicts: Int = 0,
    val errors: List<PushError> = emptyList(),
    val mappings: List<MetadataMapping> = emptyList(),
    val receipts: Map<String, List<String>>? = null,
)

@Serializable
data class MetadataMapping(val kind: String, val sync_id: String, val id: Int)

@Serializable
data class PushError(val sync_id: String? = null, val error: String? = null, val kind: String? = null)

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
    override val id: Int = 0,
    val name: String = "",
    val icon: String = "📦",
    val color: String = "#64748b",
    override val is_deleted: Int = 0,
    override val created_at: String = "",
    override val updated_at: String = "",
    override val sync_id: String? = null,
) : MetadataDto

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
    val category_sync_id: String? = null,
)

@Serializable
data class ItemCheckDto(
    val id: Int = 0,
    val sync_id: String = "",
    val item_id: Int = 0,
    val item_sync_id: String? = null,
    val date: String = "",
    val quantity: Double = 0.0,
    val note: String = "",
    val created_at: String = "",
)

// ---------- 服务器地址校验 ----------
@Serializable
data class PingData(val code: Int = 0)
