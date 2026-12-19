package com.lifecost.app.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

interface SyncApi {
    @POST("api/sync/pull")
    suspend fun pull(@Header("Authorization") auth: String, @Body body: PullRequest): ApiEnvelope<SyncData>

    @POST("api/sync/push")
    suspend fun push(@Header("Authorization") auth: String, @Body body: PushRequest): ApiEnvelope<PushResult>
}

interface ApiService : SyncApi {
    @GET("api/auth/status")
    suspend fun status(): ApiEnvelope<AuthStatus>

    // 认证（无需 token）
    @POST("api/auth/register")
    suspend fun register(@Body body: AuthRequest): ApiEnvelope<AuthData>

    @POST("api/auth/login")
    suspend fun login(@Body body: AuthRequest): ApiEnvelope<AuthData>

    @POST("api/auth/logout")
    suspend fun logout(@Header("Authorization") auth: String): retrofit2.Response<Void>

    @POST("api/auth/password")
    suspend fun changePassword(@Header("Authorization") auth: String, @Body body: PasswordChange): ApiEnvelope<PasswordResult>

    @GET("api/budgets/{month}")
    suspend fun budget(@Header("Authorization") auth: String, @Path("month") month: String): ApiEnvelope<MonthlyBudget>

    @PUT("api/budgets/{month}")
    suspend fun setBudget(
        @Header("Authorization") auth: String, @Path("month") month: String, @Body body: BudgetUpdate,
    ): ApiEnvelope<MonthlyBudget>

    @POST("api/auth/qr/inspect")
    suspend fun inspectQrLogin(@Header("Authorization") auth: String, @Body body: QrLoginRequest): ApiEnvelope<QrLoginInfo>

    @POST("api/auth/qr/decide")
    suspend fun decideQrLogin(@Header("Authorization") auth: String, @Body body: QrLoginDecision): ApiEnvelope<QrLoginInfo>

    // 同步
    @POST("api/sync")
    suspend fun fullSync(@Header("Authorization") auth: String): ApiEnvelope<SyncData>

    // 账户/分类（在线模式直连服务器操作）
    @GET("api/accounts")
    suspend fun accounts(@Header("Authorization") auth: String): ApiEnvelope<List<AccountDto>>

    @GET("api/categories")
    suspend fun categories(@Header("Authorization") auth: String): ApiEnvelope<List<CategoryDto>>

    @POST("api/accounts")
    suspend fun createAccount(@Header("Authorization") auth: String, @Body body: AccountDto): ApiEnvelope<IdData>

    @POST("api/categories")
    suspend fun createCategory(@Header("Authorization") auth: String, @Body body: CategoryDto): ApiEnvelope<IdData>

    // 交易（在线模式直连服务器操作）
    @GET("api/transactions")
    suspend fun transactions(
        @Header("Authorization") auth: String,
        @Query("start") start: String? = null,
        @Query("end") end: String? = null,
        @Query("account_id") accountId: Int = 0,
        @Query("type") type: String? = null,
    ): ApiEnvelope<TxListData>

    @POST("api/transactions")
    suspend fun createTransaction(@Header("Authorization") auth: String, @Body body: TxUpsert): ApiEnvelope<IdData>

    @DELETE("api/transactions/{id}")
    suspend fun deleteTransaction(@Header("Authorization") auth: String, @Path("id") id: Int): ApiEnvelope<Unit>

    // 统计（在线模式直连）
    @GET("api/stats/summary")
    suspend fun statsSummary(
        @Header("Authorization") auth: String,
        @Query("start") start: String,
        @Query("end") end: String,
    ): ApiEnvelope<SummaryData>

    @GET("api/stats/by-category")
    suspend fun statsByCategory(
        @Header("Authorization") auth: String,
        @Query("start") start: String,
        @Query("end") end: String,
        @Query("type") type: String = "expense",
    ): ApiEnvelope<List<CategoryStatDto>>

    // 物品分类（本地优先，分类列表以本地为准；新分类提交走离线队列）
    @GET("api/item-categories")
    suspend fun itemCategories(@Header("Authorization") auth: String): ApiEnvelope<List<ItemCategoryDto>>

    // 物品（在线模式直连服务器操作，离线模式走本地库）
    @GET("api/items")
    suspend fun items(
        @Header("Authorization") auth: String,
        @Query("category_id") categoryId: Int = 0,
    ): ApiEnvelope<List<ItemDto>>

    @POST("api/items")
    suspend fun createItem(@Header("Authorization") auth: String, @Body body: ItemDto): ApiEnvelope<IdData>

    @DELETE("api/items/{id}")
    suspend fun deleteItem(@Header("Authorization") auth: String, @Path("id") id: Int): ApiEnvelope<Unit>

    @POST("api/items/{id}/check")
    suspend fun checkItem(
        @Header("Authorization") auth: String,
        @Path("id") id: Int,
        @Body body: ItemCheckDto,
    ): ApiEnvelope<IdData>

    @GET("api/inventory/summary")
    suspend fun inventorySummary(@Header("Authorization") auth: String): ApiEnvelope<InventorySummaryDto>
}

@Serializable
data class InventorySummaryDto(
    val total: Int = 0,
    val expired: List<ItemDto> = emptyList(),
    val expiring: List<ItemDto> = emptyList(),
    val lowStock: List<ItemDto> = emptyList(),
)

@Serializable
data class IdData(val id: Int = 0, val duplicated: Boolean = false)

@Serializable
data class TxListData(val list: List<TransactionDto> = emptyList(), val total: Int = 0)

@Serializable
data class SummaryData(val income: Double = 0.0, val expense: Double = 0.0, val net: Double = 0.0, val count: Int = 0)

@Serializable
data class CategoryStatDto(
    val id: Int = 0,
    val name: String = "",
    val color: String = "#64748b",
    val total: Double = 0.0,
    val count: Int = 0,
)

object ApiFactory {
    const val BASE_URL = "https://cost.mcylyr.cn/"
    internal val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
    }

    val service: ApiService by lazy { create(OkHttpClient.Builder()) }

    // 登录、同步和扫码共用固定的 HTTPS 站点，禁止跟随重定向切换目标。
    internal fun create(builder: OkHttpClient.Builder): ApiService {
        val client = builder.followRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        return Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java)
    }
}
